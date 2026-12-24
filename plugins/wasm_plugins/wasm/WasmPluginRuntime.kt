package com.dsh.vbz.plugin.wasm

import com.dylibso.chicory.runtime.ExecutionListener
import com.dylibso.chicory.runtime.HostFunction
import com.dylibso.chicory.runtime.ImportValues
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.types.MemoryLimits
import com.dylibso.chicory.wasm.types.ValueType
import co.touchlab.kermit.Logger
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** 宿主为插件提供的受控 HTTP 能力；实现方必须再次校验域名白名单。 */
fun interface WasmHttpFetcher {
    /**
     * @return 统一响应 JSON：{"status":200,"body":"...","headers":{},"error":null}
     */
    fun request(method: String, url: String, headers: Map<String, String>, body: String?): String
}

data class WasmError(
    val code: String,
    val message: String,
    val retryable: Boolean = false
)

data class WasmInvokeResult(
    val ok: Boolean,
    val raw: String,
    val data: JsonElement? = null,
    val error: WasmError? = null
)

class WasmPluginException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * 纯解释执行的 WASM 插件宿主，实现 novel-sound 的极简线性内存 + UTF-8 JSON ABI：
 *
 * - 导出：`memory`、`alloc(len)->i32`、`dealloc(ptr,len)`、`invoke(opPtr,opLen,reqPtr,reqLen)->i64`；
 * - `invoke` 返回值高 32 位为响应指针、低 32 位为长度；
 * - 宿主限制：最大线性内存页数、单次执行墙钟 + 指令上限、输入/响应字节上限；
 * - 宿主只提供 `fq_host.log/http_request/signed_http_request/storage_get/storage_set`；
 *   HTTP 必须命中 manifest `httpHosts` 白名单；`signed_http_request` 明确拒绝，不接触签名核心；
 * - 不暴露文件系统、进程、JVM 反射或账号凭证；不安装 APK。
 */
class WasmPluginRuntime(
    private val manifest: WasmPluginManifest,
    entryBytes: ByteArray,
    private val httpFetcher: WasmHttpFetcher = WasmHttpFetcher { _, _, _, _ ->
        """{"status":0,"body":"","headers":{},"error":"HTTP_DISABLED"}"""
    },
    private val storage: MutableMap<String, String> = ConcurrentHashMap(),
    private val timeoutMillis: Long = 2_500L,
    private val instructionLimit: Long = 2_000_000L
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val module = try {
        Parser.parse(entryBytes)
    } catch (e: Exception) {
        throw WasmPluginException("WASM 模块解析失败：${e.message}", e)
    }
    private val instance: Instance
    private var instructions = 0L
    private var deadlineNanos = Long.MAX_VALUE

    init {
        if (module.exportSection().exportCount() <= 0) {
            throw WasmPluginException("WASM 模块没有导出符号")
        }
        val declaredMemory = module.memorySection().orElse(null)
            ?.takeIf { it.memoryCount() > 0 }
            ?.getMemory(0)
            ?.limits()
        val initialPages = declaredMemory?.initialPages() ?: 1
        val declaredMax = declaredMemory?.maximumPages() ?: MAX_MEMORY_PAGES
        val maxPages = minOf(declaredMax, MAX_MEMORY_PAGES)
        if (initialPages > maxPages) {
            throw WasmPluginException("WASM 模块初始内存超过宿主限制（$maxPages 页）")
        }
        val imports = ImportValues.builder()
            .addFunction(
                HostFunction(
                    "fq_host", "log",
                    listOf(ValueType.I32, ValueType.I32, ValueType.I32),
                    emptyList()
                ) { inst, args ->
                    val msg = readGuestString(inst, args[1].toInt(), args[2].toInt(), 512)
                    if (msg.isNotBlank()) {
                        Logger.withTag("WasmPlugin:${manifest.id}").d { msg }
                    }
                    longArrayOf()
                },
                HostFunction(
                    "fq_host", "http_request",
                    listOf(ValueType.I32, ValueType.I32),
                    listOf(ValueType.I64)
                ) { inst, args ->
                    longArrayOf(handleHttp(inst, args[0].toInt(), args[1].toInt()))
                },
                HostFunction(
                    "fq_host", "signed_http_request",
                    listOf(ValueType.I32, ValueType.I32),
                    listOf(ValueType.I64)
                ) { inst, args ->
                    longArrayOf(0L)
                },
                HostFunction(
                    "fq_host", "storage_get",
                    listOf(ValueType.I32, ValueType.I32),
                    listOf(ValueType.I64)
                ) { inst, args ->
                    val key = readGuestString(inst, args[0].toInt(), args[1].toInt(), 256)
                    longArrayOf(writeGuestString(inst, storage[key].orEmpty()))
                },
                HostFunction(
                    "fq_host", "storage_set",
                    listOf(ValueType.I32, ValueType.I32, ValueType.I32, ValueType.I32),
                    listOf(ValueType.I32)
                ) { inst, args ->
                    if (manifest.permissions.storage) {
                        val key = readGuestString(inst, args[0].toInt(), args[1].toInt(), 256)
                        val value = readGuestString(inst, args[2].toInt(), args[3].toInt(), 64 * 1024)
                        if (key.isNotBlank()) {
                            storage[key] = value
                            longArrayOf(0)
                        } else {
                            longArrayOf(-1)
                        }
                    } else {
                        longArrayOf(-1)
                    }
                }
            )
            .build()

        val builder = Instance.builder(module)
            .withImportValues(imports)
            .withMemoryLimits(MemoryLimits(initialPages, maxPages))
            .withUnsafeExecutionListener(ExecutionListener { _, _ ->
                instructions++
                if (instructions > instructionLimit || System.nanoTime() > deadlineNanos) {
                    throw WasmPluginException("WASM 插件执行超出资源限制")
                }
            })
        instance = try {
            builder.build()
        } catch (e: Throwable) {
            throw WasmPluginException("WASM 模块实例化失败：${e.message}", e)
        }
    }

    fun invoke(
        op: String,
        requestJson: String = "{}",
        timeoutOverrideMillis: Long? = null
    ): WasmInvokeResult {
        val opBytes = op.toByteArray(Charsets.UTF_8)
        val reqBytes = requestJson.toByteArray(Charsets.UTF_8)
        if (opBytes.isEmpty() || opBytes.size > MAX_OP_BYTES) {
            throw WasmPluginException("WASM 操作名长度超出限制")
        }
        if (reqBytes.size > MAX_REQUEST_BYTES) {
            throw WasmPluginException("WASM 请求 JSON 超出限制")
        }
        val alloc = instance.export("alloc")
            ?: throw WasmPluginException("WASM 插件缺少 alloc 导出")
        val dealloc = instance.export("dealloc")
            ?: throw WasmPluginException("WASM 插件缺少 dealloc 导出")
        val invoke = instance.export("invoke")
            ?: throw WasmPluginException("WASM 插件缺少 invoke 导出")
        val memory = instance.memory()
            ?: throw WasmPluginException("WASM 插件缺少 memory 导出")

        instructions = 0L
        deadlineNanos = System.nanoTime() + (timeoutOverrideMillis ?: timeoutMillis) * 1_000_000L
        val opPtr = alloc.apply(opBytes.size.toLong()).firstOrNull()?.toInt() ?: 0
        checkPointer(memory, opPtr, opBytes.size, "alloc(op)")
        memory.write(opPtr, opBytes)
        val reqPtr = alloc.apply(reqBytes.size.toLong()).firstOrNull()?.toInt() ?: 0
        checkPointer(memory, reqPtr, reqBytes.size, "alloc(req)")
        memory.write(reqPtr, reqBytes)

        val result = try {
            invoke.apply(
                opPtr.toLong(),
                opBytes.size.toLong(),
                reqPtr.toLong(),
                reqBytes.size.toLong()
            )
        } catch (e: WasmPluginException) {
            throw e
        } catch (e: Throwable) {
            throw WasmPluginException("WASM 插件执行失败：${e.message}", e)
        } finally {
            runCatching { dealloc.apply(opPtr.toLong(), opBytes.size.toLong()) }
            runCatching { dealloc.apply(reqPtr.toLong(), reqBytes.size.toLong()) }
        }
        val packed = result.firstOrNull() ?: throw WasmPluginException("WASM invoke 没有返回值")
        val outPtr = (packed ushr 32).toInt()
        val outLen = (packed and 0xffff_ffffL).toInt()
        if (outLen < 0 || outLen > MAX_RESPONSE_BYTES) {
            throw WasmPluginException("WASM 响应超出大小限制")
        }
        val outBytes = if (outLen == 0) {
            ByteArray(0)
        } else {
            val mem = instance.memory()
                ?: throw WasmPluginException("WASM 插件缺少 memory 导出")
            checkPointer(mem, outPtr, outLen, "response")
            mem.readBytes(outPtr, outLen)
        }
        if (outLen > 0) {
            runCatching { dealloc.apply(outPtr.toLong(), outLen.toLong()) }
        }
        val raw = String(outBytes, Charsets.UTF_8)
        return parseEnvelope(raw)
    }

    private fun handleHttp(inst: Instance, ptr: Int, len: Int): Long {
        if (len <= 0 || len > 32 * 1024) return 0L
        val request = readGuestString(inst, ptr, len, 32 * 1024)
        val obj = runCatching { json.parseToJsonElement(request).jsonObject }.getOrNull() ?: return 0L
        val method = (obj["method"] as? JsonPrimitive)?.content?.uppercase(Locale.ROOT) ?: "GET"
        val url = (obj["url"] as? JsonPrimitive)?.content ?: return 0L
        if (method != "GET" && method != "POST") return 0L
        if (!isAllowedHttpUrl(url)) {
            return writeGuestString(
                inst,
                """{"status":0,"body":"","headers":{},"error":"HOST_NOT_ALLOWED"}"""
            )
        }
        val headers = (obj["headers"] as? JsonObject)?.mapNotNull { (k, v) ->
            val text = (v as? JsonPrimitive)?.content ?: return@mapNotNull null
            if (k.lowercase(Locale.ROOT) in FORBIDDEN_HEADERS) null else k to text
        }?.toMap().orEmpty()
        val body = (obj["body"] as? JsonPrimitive)?.content
        val response = runCatching { httpFetcher.request(method, url, headers, body) }
            .getOrElse { e ->
                """{"status":0,"body":"","headers":{},"error":${JsonPrimitive(e.message ?: "HTTP_ERROR")}}"""
            }
        return writeGuestString(inst, response)
    }

    private fun isAllowedHttpUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "https" && scheme != "http") return false
        if (uri.userInfo != null) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return manifest.permissions.httpHosts.any { pattern ->
            val p = pattern.lowercase(Locale.ROOT)
            if (p.startsWith("*.")) {
                val suffix = p.removePrefix("*")
                host.endsWith(suffix) && host.length > suffix.length
            } else {
                host == p
            }
        }
    }

    private fun readGuestString(inst: Instance, ptr: Int, len: Int, max: Int): String {
        val memory = inst.memory() ?: return ""
        if (len <= 0 || len > max) return ""
        if (ptr < 0 || ptr + len > memory.pages() * 65536) return ""
        return runCatching { String(memory.readBytes(ptr, len), Charsets.UTF_8) }.getOrDefault("")
    }

    private fun writeGuestString(inst: Instance, value: String): Long {
        val bytes = value.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size > MAX_RESPONSE_BYTES) return 0L
        return try {
            val alloc = inst.export("alloc") ?: return 0L
            val ptr = alloc.apply(bytes.size.toLong()).firstOrNull()?.toInt() ?: 0
            if (ptr == 0) return 0L
            val memory = inst.memory() ?: return 0L
            if (ptr + bytes.size > memory.pages() * 65536) return 0L
            memory.write(ptr, bytes)
            (ptr.toLong() shl 32) or (bytes.size.toLong() and 0xffff_ffffL)
        } catch (_: Throwable) {
            0L
        }
    }

    private fun checkPointer(memory: com.dylibso.chicory.runtime.Memory, ptr: Int, len: Int, label: String) {
        if (ptr <= 0 && len > 0) throw WasmPluginException("WASM $label 返回无效指针")
        if (ptr < 0 || len < 0 || ptr.toLong() + len > memory.pages().toLong() * 65536L) {
            throw WasmPluginException("WASM $label 指针越界")
        }
    }

    private fun parseEnvelope(raw: String): WasmInvokeResult {
        val obj = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull()
            ?: throw WasmPluginException("WASM 响应不是合法 JSON 信封")
        val ok = (obj["ok"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
        val data = obj["data"]?.takeUnless { it is JsonNull }
        val error = (obj["error"] as? JsonObject)?.let { err ->
            WasmError(
                code = (err["code"] as? JsonPrimitive)?.content ?: "INTERNAL_ERROR",
                message = (err["message"] as? JsonPrimitive)?.content ?: "",
                retryable = (err["retryable"] as? JsonPrimitive)?.content?.toBooleanStrictOrNull() ?: false
            )
        }
        if (ok && data == null) {
            throw WasmPluginException("WASM 成功响应缺少 data")
        }
        if (!ok && error == null) {
            throw WasmPluginException("WASM 失败响应缺少 error")
        }
        return WasmInvokeResult(ok = ok, raw = raw, data = data, error = error)
    }

    companion object {
        const val MAX_MEMORY_PAGES = 64 // 4 MiB
        const val MAX_OP_BYTES = 64
        const val MAX_REQUEST_BYTES = 512 * 1024
        const val MAX_RESPONSE_BYTES = 2 * 1024 * 1024
        private val FORBIDDEN_HEADERS = setOf(
            "cookie", "authorization", "proxy-authorization", "host"
        )
    }
}
