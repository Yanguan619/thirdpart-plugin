package com.dsh.vbz.plugin.wasm

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class InstalledWasmPlugin(
    val manifest: WasmPluginManifest,
    val packageFile: File,
    val enabled: Boolean
)

data class WasmInstallResult(
    val manifest: WasmPluginManifest? = null,
    val error: String? = null
)

/**
 * 用户主动导入的 WASM ZIP 插件存储。
 *
 * 只写入应用私有 `filesDir/wasm_plugins/<id>/`，不写入备份格式；安装前必须通过
 * [WasmPluginPackageValidator]（ZIP 结构、manifest、sha256、域名白名单字段等）。
 * 插件运行时只从已校验的 ZIP 重新读取条目，不执行未校验文件。
 */
object WasmPlugins {
    private val json = Json { ignoreUnknownKeys = true }
    private var rootDir: File? = null
    private val enabledState = ConcurrentHashMap<String, Boolean>()
    private val storageByPlugin = ConcurrentHashMap<String, ConcurrentHashMap<String, String>>()

    @Synchronized
    fun init(context: Context) {
        val dir = File(context.filesDir, "wasm_plugins").apply { mkdirs() }
        rootDir = dir
        enabledState.clear()
        val index = File(dir, "index.json")
        val map = runCatching {
            json.parseToJsonElement(index.readText(Charsets.UTF_8)).jsonObject
        }.getOrNull().orEmpty()
        map.forEach { (id, value) ->
            val enabled = (value as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: true
            enabledState[id] = enabled
        }
    }

    @Synchronized
    fun all(): List<InstalledWasmPlugin> {
        val root = rootDir ?: return emptyList()
        if (!root.exists()) return emptyList()
        return root.listFiles()
            ?.filter { it.isDirectory }
            ?.mapNotNull { dir ->
                val manifestFile = File(dir, "manifest.json")
                val packageFile = File(dir, "plugin.zip")
                if (!manifestFile.exists() || !packageFile.exists()) return@mapNotNull null
                val manifest = runCatching {
                    when (val parsed = WasmPluginManifestParser.parse(manifestFile.readBytes())) {
                        is WasmPluginInspectResult.Success -> parsed.manifest
                        is WasmPluginInspectResult.Failure -> null
                    }
                }.getOrNull() ?: return@mapNotNull null
                InstalledWasmPlugin(
                    manifest = manifest,
                    packageFile = packageFile,
                    enabled = enabledState[manifest.id] ?: true
                )
            }
            ?.sortedBy { it.manifest.id }
            .orEmpty()
    }

    @Synchronized
    fun install(zipFile: File): WasmInstallResult {
        val inspected = WasmPluginPackageValidator.inspect(zipFile)
        return when (inspected) {
            is WasmPluginInspectResult.Failure -> WasmInstallResult(
                error = "${inspected.error}: ${inspected.message}"
            )
            is WasmPluginInspectResult.Success -> {
                val root = rootDir
                if (root == null) {
                    return WasmInstallResult(error = "插件存储尚未初始化")
                }
                val dir = File(root, inspected.manifest.id)
                runCatching {
                    dir.mkdirs()
                    zipFile.copyTo(File(dir, "plugin.zip"), overwrite = true)
                    File(dir, "manifest.json").writeBytes(inspected.manifestBytes)
                }.getOrElse { e ->
                    return WasmInstallResult(error = "安装失败：${e.message}")
                }
                enabledState.putIfAbsent(inspected.manifest.id, true)
                saveIndex()
                WasmInstallResult(manifest = inspected.manifest)
            }
        }
    }

    @Synchronized
    fun setEnabled(id: String, enabled: Boolean) {
        enabledState[id] = enabled
        saveIndex()
    }

    @Synchronized
    fun delete(id: String) {
        val root = rootDir ?: return
        runCatching { File(root, id).deleteRecursively() }
        enabledState.remove(id)
        storageByPlugin.remove(id)
        saveIndex()
    }

    fun storage(id: String): MutableMap<String, String> =
        storageByPlugin.computeIfAbsent(id) { ConcurrentHashMap() }

    /** 用已安装插件执行一次操作；校验失败/未安装时抛出明确异常。 */
    fun invoke(
        id: String,
        op: String,
        requestJson: String = "{}",
        httpFetcher: WasmHttpFetcher = WasmHttpFetcher { _, _, _, _ ->
            """{"status":0,"body":"","headers":{},"error":"HTTP_DISABLED"}"""
        }
    ): WasmInvokeResult {
        val plugin = all().firstOrNull { it.manifest.id == id }
            ?: throw WasmPluginException("未找到 WASM 插件：$id")
        if (!plugin.enabled) throw WasmPluginException("WASM 插件已停用：$id")
        val inspected = WasmPluginPackageValidator.inspect(plugin.packageFile)
        val success = inspected as? WasmPluginInspectResult.Success
            ?: throw WasmPluginException(
                "插件校验失败：" + (inspected as WasmPluginInspectResult.Failure).message
            )
        val runtime = WasmPluginRuntime(
            manifest = success.manifest,
            entryBytes = success.entryBytes,
            httpFetcher = httpFetcher,
            storage = storage(id)
        )
        return runtime.invoke(op, requestJson)
    }

    private fun saveIndex() {
        val root = rootDir ?: return
        runCatching {
            val obj = JsonObject(enabledState.mapValues { JsonPrimitive(it.value) })
            File(root, "index.json").writeText(
                json.encodeToString(JsonObject.serializer(), obj),
                Charsets.UTF_8
            )
        }
    }

    /** 仅测试使用：清理内存状态。 */
    internal fun resetForTest() {
        rootDir = null
        enabledState.clear()
        storageByPlugin.clear()
    }
}

/** 生产 HTTP 代理：无 Cookie、无缓存、不自动跟随重定向；域名白名单由运行时校验。 */
class OkHttpWasmHttpFetcher(
    private val client: OkHttpClient = defaultClient()
) : WasmHttpFetcher {
    override fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?
    ): String {
        return try {
            val builder = Request.Builder().url(url)
            headers.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) builder.header(k, v)
            }
            if (method == "POST") {
                builder.post((body.orEmpty()).toRequestBody("application/json".toMediaType()))
            }
            client.newCall(builder.build()).execute().use { response ->
                val text = response.body?.string().orEmpty().take(MAX_RESPONSE_CHARS)
                val escapedText = jsonEscape(text)
                val headersJson = response.headers.names().joinToString(",") { name ->
                    "\"${jsonEscape(name)}\":\"${jsonEscape(response.header(name).orEmpty())}\""
                }
                """{"status":${response.code},"body":"$escapedText","headers":{$headersJson},"error":null}"""
            }
        } catch (e: Exception) {
            """{"status":0,"body":"","headers":{},"error":"${jsonEscape(e.message ?: "HTTP_ERROR")}"}"""
        }
    }

    private fun jsonEscape(value: String): String = buildString {
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) append("\\u%04x".format(ch.code)) else append(ch)
            }
        }
    }

    private companion object {
        const val MAX_RESPONSE_CHARS = 512 * 1024
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .build()
    }
}
