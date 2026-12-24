package com.dsh.vbz.plugin.legado

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * Legado（开源阅读）JSON 书源的最小只读模型。
 *
 * 只保留搜索/详情/目录/正文与探索需要的字段；不保存登录态、Cookie 或用户设备信息。
 * 规则字段保持原始字符串，由后续规则引擎解释。
 */
data class LegadoBookSource(
    val bookSourceUrl: String,
    val bookSourceName: String,
    val bookSourceGroup: String = "",
    val bookSourceType: Int = 0,
    val bookSourceComment: String = "",
    val enabled: Boolean = true,
    val searchUrl: String = "",
    val exploreUrl: String = "",
    val ruleSearch: LegadoSearchRule = LegadoSearchRule(),
    val ruleBookInfo: LegadoBookInfoRule = LegadoBookInfoRule(),
    val ruleToc: LegadoTocRule = LegadoTocRule(),
    val ruleContent: LegadoContentRule = LegadoContentRule(),
    val headers: Map<String, String> = emptyMap(),
    val customOrder: Int = 0
) {
    /** 稳定来源键：由 bookSourceUrl 派生，避免把任意 URL 直接当 id。 */
    val sourceKey: String
        get() = "legado:" + sha256Hex(bookSourceUrl.trim()).take(12)

    val sourceId: String
        get() = "legado:" + sha256Hex(bookSourceUrl.trim()).take(20)

    val typeLabel: String
        get() = when (bookSourceType) {
            1 -> "音频"
            2 -> "图片"
            3 -> "视频"
            else -> "文本"
        }
}

data class LegadoSearchRule(
    val bookList: String = "",
    val name: String = "title",
    val author: String = "author",
    val intro: String = "intro",
    val kind: String = "kind",
    val lastChapter: String = "lastChapter",
    val coverUrl: String = "coverUrl",
    val bookUrl: String = "bookUrl"
)

data class LegadoBookInfoRule(
    val name: String = "",
    val author: String = "",
    val intro: String = "",
    val kind: String = "",
    val lastChapter: String = "",
    val coverUrl: String = "",
    val tocUrl: String = ""
)

data class LegadoTocRule(
    val chapterList: String = "",
    val chapterName: String = "",
    val chapterUrl: String = ""
)

data class LegadoContentRule(
    val content: String = ""
)

enum class LegadoImportError {
    EMPTY,
    INVALID_JSON,
    MISSING_URL,
    MISSING_NAME,
    INVALID_URL,
    EMPTY_LIST
}

sealed interface LegadoImportResult {
    data class Success(val sources: List<LegadoBookSource>) : LegadoImportResult
    data class Failure(
        val error: LegadoImportError,
        val message: String,
        val index: Int? = null
    ) : LegadoImportResult
}

/**
 * 解析 Legado JSON 书源文件（单个对象或对象数组）。
 * 只接受 http/https 的 bookSourceUrl；拒绝空白/非字符串字段并给出明确错误。
 */
object LegadoBookSourceParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(sourceJson: String): LegadoImportResult {
        val trimmed = sourceJson.trim()
        if (trimmed.isEmpty()) {
            return LegadoImportResult.Failure(LegadoImportError.EMPTY, "书源文件为空。")
        }
        val root = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
            ?: return LegadoImportResult.Failure(
                LegadoImportError.INVALID_JSON,
                "不是有效的 Legado JSON 书源。"
            )
        val array = when (root) {
            is JsonArray -> root
            is JsonObject -> JsonArray(listOf(root))
            else -> return LegadoImportResult.Failure(
                LegadoImportError.INVALID_JSON,
                "书源 JSON 必须是对象或对象数组。"
            )
        }
        if (array.isEmpty()) {
            return LegadoImportResult.Failure(
                LegadoImportError.EMPTY_LIST,
                "书源列表为空。"
            )
        }
        val parsed = mutableListOf<LegadoBookSource>()
        array.forEachIndexed { index, element ->
            val obj = element as? JsonObject ?: return LegadoImportResult.Failure(
                LegadoImportError.INVALID_JSON,
                "第 ${index + 1} 条书源不是 JSON 对象。",
                index
            )
            when (val result = parseOne(obj, index)) {
                is LegadoImportResult.Failure -> return result
                is LegadoImportResult.Success -> parsed += result.sources
            }
        }
        return LegadoImportResult.Success(parsed)
    }

    private fun parseOne(obj: JsonObject, index: Int): LegadoImportResult {
        val url = obj.str("bookSourceUrl")
        if (url.isBlank()) {
            return LegadoImportResult.Failure(
                LegadoImportError.MISSING_URL,
                "第 ${index + 1} 条书源缺少 bookSourceUrl。",
                index
            )
        }
        if (!isAllowedSourceUrl(url)) {
            return LegadoImportResult.Failure(
                LegadoImportError.INVALID_URL,
                "第 ${index + 1} 条书源的 bookSourceUrl 只允许 http/https 地址。",
                index
            )
        }
        val name = obj.str("bookSourceName")
        if (name.isBlank()) {
            return LegadoImportResult.Failure(
                LegadoImportError.MISSING_NAME,
                "第 ${index + 1} 条书源缺少 bookSourceName。",
                index
            )
        }
        val empty = JsonObject(emptyMap())
        val search = obj.obj("ruleSearch") ?: empty
        val info = obj.obj("ruleBookInfo") ?: empty
        val toc = obj.obj("ruleToc") ?: empty
        val content = obj.obj("ruleContent") ?: empty
        return LegadoImportResult.Success(
            listOf(
                LegadoBookSource(
                    bookSourceUrl = url.trim(),
                    bookSourceName = name.trim(),
                    bookSourceGroup = obj.str("bookSourceGroup"),
                    bookSourceType = obj.int("bookSourceType") ?: 0,
                    bookSourceComment = obj.str("bookSourceComment"),
                    enabled = obj.bool("enabled") ?: true,
                    searchUrl = obj.str("searchUrl"),
                    exploreUrl = obj.str("exploreUrl"),
                    ruleSearch = LegadoSearchRule(
                        bookList = search.str("bookList"),
                        name = search.str("name").ifBlank { "title" },
                        author = search.str("author").ifBlank { "author" },
                        intro = search.str("intro").ifBlank { "intro" },
                        kind = search.str("kind").ifBlank { "kind" },
                        lastChapter = search.str("lastChapter").ifBlank { "lastChapter" },
                        coverUrl = search.str("coverUrl").ifBlank { "coverUrl" },
                        bookUrl = search.str("bookUrl").ifBlank { "bookUrl" }
                    ),
                    ruleBookInfo = LegadoBookInfoRule(
                        name = info.str("name"),
                        author = info.str("author"),
                        intro = info.str("intro"),
                        kind = info.str("kind"),
                        lastChapter = info.str("lastChapter"),
                        coverUrl = info.str("coverUrl"),
                        tocUrl = info.str("tocUrl")
                    ),
                    ruleToc = LegadoTocRule(
                        chapterList = toc.str("chapterList"),
                        chapterName = toc.str("chapterName"),
                        chapterUrl = toc.str("chapterUrl")
                    ),
                    ruleContent = LegadoContentRule(content = content.str("content")),
                    headers = parseHeaders(obj.obj("header")),
                    customOrder = obj.int("customOrder") ?: 0
                )
            )
        )
    }

    /** Legado 书源源站只接受 http/https；其他 scheme（file/content/javascript）直接拒绝。 */
    fun isAllowedSourceUrl(value: String): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return false
        val lower = trimmed.lowercase()
        return (lower.startsWith("https://") || lower.startsWith("http://")) &&
            trimmed.substringAfter("://").substringBefore('/').isNotBlank()
    }

    private fun parseHeaders(obj: JsonObject?): Map<String, String> {
        if (obj == null) return emptyMap()
        val result = LinkedHashMap<String, String>()
        obj.forEach { (key, value) ->
            val text = (value as? JsonPrimitive)?.contentOrNull
            if (key.isNotBlank() && !text.isNullOrBlank()) {
                result[key.trim()] = text.trim()
            }
        }
        return result
    }

    private fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}

internal fun sha256Hex(text: String): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8))
    return digest.joinToString("") { "%02x".format(it) }
}
