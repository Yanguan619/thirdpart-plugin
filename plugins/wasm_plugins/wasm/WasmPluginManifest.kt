package com.dsh.vbz.plugin.wasm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

enum class WasmPluginTrust {
    OFFICIAL,
    SIGNED_THIRD_PARTY,
    UNSIGNED_THIRD_PARTY
}

data class WasmPluginPublisher(
    val id: String,
    val publicKey: String
)

data class WasmPluginPermissions(
    val httpHosts: List<String> = emptyList(),
    val signedRequestHosts: List<String> = emptyList(),
    val storage: Boolean = false
)

data class WasmPluginManifest(
    val manifestVersion: Int,
    val apiVersion: String,
    val id: String,
    val name: String,
    val version: String,
    val description: String,
    val author: String,
    val homepage: String?,
    val license: String?,
    val icon: String?,
    val entry: String,
    val sha256: String,
    val minHostVersion: String?,
    val capabilities: Set<String>,
    val permissions: WasmPluginPermissions,
    val publisher: WasmPluginPublisher?,
    val trust: WasmPluginTrust = WasmPluginTrust.UNSIGNED_THIRD_PARTY
)

enum class WasmPluginError {
    INVALID_MANIFEST,
    UNSUPPORTED_MANIFEST_VERSION,
    UNSUPPORTED_API_VERSION,
    INVALID_ID,
    INVALID_VERSION,
    INVALID_SHA256,
    INVALID_CAPABILITIES,
    INVALID_HOST,
    INVALID_ENTRY,
    ZIP_TOO_LARGE,
    TOO_MANY_ENTRIES,
    UNSAFE_PATH,
    SYMLINK,
    UNCOMPRESSED_TOO_LARGE,
    COMPRESSION_RATIO_TOO_HIGH,
    MISSING_MANIFEST,
    MISSING_ENTRY,
    ENTRY_TOO_LARGE,
    SHA256_MISMATCH,
    IO_ERROR
}

sealed interface WasmPluginInspectResult {
    data class Success(
        val manifest: WasmPluginManifest,
        val manifestBytes: ByteArray,
        val entryBytes: ByteArray
    ) : WasmPluginInspectResult

    data class Failure(
        val error: WasmPluginError,
        val message: String
    ) : WasmPluginInspectResult
}

/** novel-sound ZIP 书源插件清单（apiVersion 1.0 / manifestVersion 1）的离线校验器。 */
object WasmPluginManifestParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val idRegex = Regex("^[a-z0-9][a-z0-9._-]{2,63}$")
    private val semverRegex = Regex("""^\d+\.\d+\.\d+([+-][0-9A-Za-z.-]+)?$""")
    private val sha256Regex = Regex("^[0-9a-f]{64}$")
    private val allowedCapabilities = setOf(
        "home", "discover", "search", "categories", "rankings",
        "detail", "chapters", "content",
        "bookReviews", "chapterReviews", "commentReplies",
        "audio", "drama", "motion_comic", "comic"
    )
    private val hostRegex = Regex(
        "^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(\\.[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)+$"
    )
    private val ipv4Regex = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    fun parse(bytes: ByteArray): WasmPluginInspectResult {
        if (bytes.size > MAX_MANIFEST_BYTES) {
            return fail(WasmPluginError.INVALID_MANIFEST, "manifest.json 超过 64 KiB 限制。")
        }
        val root = runCatching {
            json.parseToJsonElement(bytes.toString(Charsets.UTF_8)) as? JsonObject
        }.getOrNull() ?: return fail(
            WasmPluginError.INVALID_MANIFEST,
            "manifest.json 不是有效 JSON 对象。"
        )

        val manifestVersion = root.int("manifestVersion")
        if (manifestVersion != 1) {
            return fail(
                WasmPluginError.UNSUPPORTED_MANIFEST_VERSION,
                "不支持的 manifestVersion：$manifestVersion"
            )
        }
        val apiVersion = root.str("apiVersion")
        if (apiVersion != "1.0") {
            return fail(
                WasmPluginError.UNSUPPORTED_API_VERSION,
                "不支持的 apiVersion：${apiVersion.ifBlank { "缺失" }}"
            )
        }
        val id = root.str("id")
        if (!idRegex.matches(id)) {
            return fail(WasmPluginError.INVALID_ID, "插件 id 格式无效：$id")
        }
        val name = root.str("name")
        if (name.isEmpty() || name.length > 32) {
            return fail(WasmPluginError.INVALID_MANIFEST, "插件名称必须为 1~32 字符。")
        }
        val version = root.str("version")
        if (!semverRegex.matches(version)) {
            return fail(WasmPluginError.INVALID_VERSION, "插件版本不是 SemVer：$version")
        }
        val description = root.str("description")
        if (description.length > 200) {
            return fail(WasmPluginError.INVALID_MANIFEST, "插件简介最多 200 字符。")
        }
        val author = root.str("author")
        if (author.isEmpty() || author.length > 64) {
            return fail(WasmPluginError.INVALID_MANIFEST, "插件作者必须为 1~64 字符。")
        }
        val homepage = root.str("homepage").takeIf { it.isNotEmpty() }
        if (homepage != null && !homepage.startsWith("https://", ignoreCase = true)) {
            return fail(WasmPluginError.INVALID_MANIFEST, "homepage 必须是 HTTPS 地址。")
        }
        val license = root.str("license").takeIf { it.isNotEmpty() }
        val icon = root.str("icon").takeIf { it.isNotEmpty() }
        if (icon != null && !isSafeRelativePath(icon)) {
            return fail(WasmPluginError.INVALID_ENTRY, "icon 路径非法。")
        }
        val entry = root.str("entry").ifEmpty { "plugin.wasm" }
        if (!isSafeRelativePath(entry)) {
            return fail(WasmPluginError.INVALID_ENTRY, "entry 路径非法：$entry")
        }
        val sha256 = root.str("sha256")
        if (!sha256Regex.matches(sha256)) {
            return fail(WasmPluginError.INVALID_SHA256, "sha256 必须是 64 位小写十六进制。")
        }
        val minHostVersion = root.str("minHostVersion").takeIf { it.isNotEmpty() }
        if (minHostVersion != null && !semverRegex.matches(minHostVersion)) {
            return fail(WasmPluginError.INVALID_VERSION, "minHostVersion 不是 SemVer。")
        }

        val capabilities = (root["capabilities"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        if (capabilities.isEmpty() || capabilities.any { it !in allowedCapabilities }) {
            return fail(WasmPluginError.INVALID_CAPABILITIES, "capabilities 缺失或包含未知能力。")
        }
        val requiredCore = setOf("search", "detail", "chapters", "content")
        if (capabilities.none { it == "discover" } && capabilities.none { it in requiredCore }) {
            return fail(WasmPluginError.INVALID_CAPABILITIES, "capabilities 必须包含 discover 或标准书源能力。")
        }

        val permissionsObj = root["permissions"] as? JsonObject
        val httpHosts = stringList(permissionsObj?.get("httpHosts"))
        if (httpHosts.any { !isValidHttpHost(it, allowWildcard = true) }) {
            return fail(WasmPluginError.INVALID_HOST, "httpHosts 包含非法或过宽的域名：$httpHosts")
        }
        val signedHosts = stringList(permissionsObj?.get("signedRequestHosts"))
        if (signedHosts.any { !isValidHttpHost(it, allowWildcard = false) }) {
            return fail(WasmPluginError.INVALID_HOST, "signedRequestHosts 只允许精确主机名：$signedHosts")
        }
        val storage = (permissionsObj?.get("storage") as? JsonPrimitive)?.booleanOrNull ?: false

        val publisherObj = root["publisher"] as? JsonObject
        val publisher = publisherObj?.let {
            val publisherId = it.str("id")
            val publicKey = it.str("publicKey")
            if (publisherId.isBlank() || publicKey.isBlank()) null
            else WasmPluginPublisher(publisherId, publicKey)
        }

        return WasmPluginInspectResult.Success(
            manifest = WasmPluginManifest(
                manifestVersion = manifestVersion,
                apiVersion = apiVersion,
                id = id,
                name = name,
                version = version,
                description = description,
                author = author,
                homepage = homepage,
                license = license,
                icon = icon,
                entry = entry,
                sha256 = sha256,
                minHostVersion = minHostVersion,
                capabilities = capabilities.toSet(),
                permissions = WasmPluginPermissions(
                    httpHosts = httpHosts,
                    signedRequestHosts = signedHosts,
                    storage = storage
                ),
                publisher = publisher,
                trust = WasmPluginTrust.UNSIGNED_THIRD_PARTY
            ),
            manifestBytes = bytes,
            entryBytes = ByteArray(0)
        )
    }

    fun isValidHttpHost(host: String, allowWildcard: Boolean): Boolean {
        val value = host.trim()
        if (value.isEmpty() || value.length > 253) return false
        if (value == "*") return false
        if (value.startsWith("*.")) {
            if (!allowWildcard) return false
            val rest = value.removePrefix("*.")
            if (rest.isEmpty() || rest.contains('*')) return false
            return hostRegex.matches(rest) && !isIpLike(rest)
        }
        if (value.contains('*')) return false
        if (!hostRegex.matches(value)) return false
        if (isIpLike(value)) return false
        val lower = value.lowercase()
        if (lower == "localhost" || lower.endsWith(".localhost") || lower.endsWith(".local")) {
            return false
        }
        return true
    }

    private fun isIpLike(host: String): Boolean {
        if (ipv4Regex.matches(host)) return true
        // 纯数字或十六进制结尾的 TLD 往往是 IP/内网字面量，保守拒绝。
        return host.substringAfterLast('.').all { it.isDigit() }
    }

    fun isSafeRelativePath(path: String): Boolean {
        if (path.isEmpty() || path.length > 120) return false
        if (path.startsWith("/") || path.startsWith("\\")) return false
        if (path.contains('\\')) return false
        if (path.contains("://")) return false
        val segments = path.split('/')
        return segments.none { it.isEmpty() || it == "." || it == ".." }
    }

    private fun stringList(element: kotlinx.serialization.json.JsonElement?): List<String> {
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim() }
            .filter { it.isNotEmpty() }
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun fail(error: WasmPluginError, message: String): WasmPluginInspectResult.Failure =
        WasmPluginInspectResult.Failure(error, message)

    internal const val MAX_MANIFEST_BYTES = 64 * 1024
}
