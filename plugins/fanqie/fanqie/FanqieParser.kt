package com.dsh.vbz.plugin.fanqie

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/** 搜索结果接口的解析结果；站点的业务错误码留给客户端映射为可读错误。 */
data class FanqieSearchParse(
    val code: Int,
    val message: String,
    val results: List<FanqieSearchResult>,
    val total: Int = 0
)

/**
 * 番茄官方匿名 H5 接口与公开章节页的最小解析器。
 *
 * 只读取书目字段、目录/锁定标记、正文段落与官方插图地址。
 * 正文中仍带站点字体混淆私用区字符时只标记 [FanqieReaderPage.obfuscated]，
 * 不猜测、不还原、不伪造正文。
 */
object FanqieParser {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val imagePlaceholder = "{{image_domain}}"
    private val imageTag = Regex("(?is)<img\\b[^>]*>")
    private val brTag = Regex("(?i)<br\\s*/?>")
    private val blockTag = Regex(
        "(?i)</?(?:p|div|h[1-6]|li|section|article|blockquote)\\b[^>]*>"
    )
    private val anyTag = Regex("(?i)<[^>]+>")
    private val numericEntity = Regex("&#(x?)([0-9A-Fa-f]+);")
    private val srcAttribute = Regex("(?is)src\\s*=\\s*[\"']([^\"']+)[\"']")
    private val whitespace = Regex("[\\u00A0\\u3000]+")
    private val statusDone = 0
    private val statusDoing = 1

    fun parseSearchResponse(body: String): FanqieSearchParse? {
        val root = parseObject(body) ?: return null
        val code = root.int("code") ?: -1
        val message = root.str("message")
        val data = root["data"] as? JsonObject
        val list = data?.get("search_book_data_list") as? JsonArray
        val results = list?.mapNotNull { element ->
            (element as? JsonObject)?.let(::parseSearchItem)
        }.orEmpty()
        val total = data?.int("total_count") ?: 0
        return FanqieSearchParse(code, message, results, total)
    }

    fun parseBookDetailResponse(body: String, requestedId: String): FanqieBookDetail? {
        val root = parseObject(body) ?: return null
        val code = root.int("code")
        if (code != null && code != 0) return null
        val data = root["data"] as? JsonObject ?: return null
        val id = data.str("bookId").ifBlank { requestedId }
        if (!FanqieUrls.isValidId(id)) return null
        val title = data.str("bookName").ifBlank { data.str("book_name") }
        if (title.isBlank()) return null

        val rawCategory = data.str("category")
        val tags = parseTags(data["categoryV2"]).ifEmpty { splitTags(rawCategory) }
        val creationStatus = data.int("creationStatus") ?: data.int("creation_status")
        val cover = data.str("thumbUrl")
            .ifBlank { data.str("thumbUri") }
            .let(FanqieUrls::normalizeImageUrl)
        val wordCount = data.long("wordNumber")
            .takeIf { it > 0 } ?: data.long("wordCount")
        return FanqieBookDetail(
            id = id,
            title = title,
            author = data.str("author").ifBlank { data.str("authorName") },
            coverUrl = cover,
            intro = data.str("abstract").ifBlank { data.str("description") },
            status = statusLabel(creationStatus),
            category = tags.joinToString(" / ").ifBlank { rawCategory },
            tags = tags,
            wordCount = wordCount,
            readCount = data.long("readCount"),
            lastChapterTitle = data.str("lastChapterTitle"),
            officialUrl = FanqieUrls.bookPageUrl(id)
        )
    }

    fun parseCatalogResponse(body: String): List<FanqieVolume>? {
        val root = parseObject(body) ?: return null
        val code = root.int("code")
        if (code != null && code != 0) return null
        val data = root["data"] as? JsonObject ?: return null
        val rawVolumes = data["chapterListWithVolume"] as? JsonArray ?: return null
        val volumeNames = (data["volumeNameList"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty) }
            .orEmpty()

        val volumes = mutableListOf<FanqieVolume>()
        val looksFlat = rawVolumes.any { element ->
            (element as? JsonObject)?.get("itemId") != null
        }
        if (looksFlat) {
            val chapters = mutableListOf<FanqieChapter>()
            for (element in rawVolumes) {
                val obj = element as? JsonObject ?: continue
                val chapter = parseChapter(obj, chapters.size + 1) ?: continue
                chapters += chapter
            }
            if (chapters.isNotEmpty()) {
                volumes += FanqieVolume(
                    title = volumeNames.firstOrNull() ?: "正文",
                    chapters = chapters
                )
            }
            return volumes
        }

        var volumeIndex = 0
        for (element in rawVolumes) {
            val chapterArray = element as? JsonArray ?: continue
            val chapters = mutableListOf<FanqieChapter>()
            var volumeNameFromChapter = ""
            for (chapterElement in chapterArray) {
                val obj = chapterElement as? JsonObject ?: continue
                val chapter = parseChapter(obj, chapters.size + 1) ?: continue
                if (volumeNameFromChapter.isBlank()) {
                    volumeNameFromChapter = obj.str("volume_name")
                }
                chapters += chapter
            }
            if (chapters.isNotEmpty()) {
                val title = volumeNames.getOrNull(volumeIndex)?.takeIf { it.isNotBlank() }
                    ?: volumeNameFromChapter.ifBlank { "第 ${volumeIndex + 1} 卷" }
                volumes += FanqieVolume(title = title, chapters = chapters)
                volumeIndex++
            }
        }
        return volumes
    }

    /**
     * 解析官方 `reader/{itemId}` 页面的 `window.__INITIAL_STATE__`。
     * 页面没有正文数据时返回 null；锁定/付费与字体混淆分别由标记字段表达，
     * 调用方据此降级到应用内官方网页。
     */
    fun parseReaderPage(html: String): FanqieReaderPage? {
        val root = extractInitialState(html) ?: return null
        val reader = root["reader"] as? JsonObject ?: return null
        val chapter = reader["chapterData"] as? JsonObject ?: return null
        if (chapter.isEmpty()) return null

        val content = chapter.str("content")
        val locked = chapter.bool("isChapterLock")
        val paid = chapter.long("needPay") > 0 ||
            chapter.bool("isPaidPublication") ||
            chapter.bool("isPaidStory")
        val obfuscated = content.any { it in '\uE000'..'\uF8FF' }
        val blocks = if (locked || paid || obfuscated) {
            emptyList()
        } else {
            parseContentBlocks(content)
        }
        return FanqieReaderPage(
            title = chapter.str("title"),
            bookName = chapter.str("bookName"),
            blocks = blocks,
            locked = locked,
            paid = paid,
            obfuscated = obfuscated,
            previousItemId = chapter.str("preItemId").takeIf { it.isNotBlank() },
            nextItemId = chapter.str("nextItemId").takeIf { it.isNotBlank() },
            contentStarted = content.isNotBlank()
        )
    }

    private fun parseObject(body: String): JsonObject? {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return null
        return runCatching { json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull()
    }

    private fun parseSearchItem(obj: JsonObject): FanqieSearchResult? {
        val id = obj.str("book_id").ifBlank { obj.str("bookId") }
        if (!FanqieUrls.isValidId(id)) return null
        val title = obj.str("book_name").ifBlank { obj.str("bookName") }
        if (title.isBlank()) return null
        val cover = obj.str("thumb_url")
            .ifBlank { obj.str("thumbUri") }
            .let(FanqieUrls::normalizeImageUrl)
        val status = statusLabel(
            obj.int("creation_status") ?: obj.int("creationStatus")
        )
        return FanqieSearchResult(
            id = id,
            title = title,
            author = obj.str("author"),
            coverUrl = cover,
            category = splitTags(obj.str("category")).joinToString(" / "),
            status = status,
            wordCount = obj.long("word_count").takeIf { it > 0 } ?: obj.long("wordCount"),
            readCount = obj.long("read_count").takeIf { it > 0 } ?: obj.long("readCount"),
            intro = obj.str("book_abstract").ifBlank { obj.str("abstract") },
            lastChapterTitle = obj.str("last_chapter_title")
        )
    }

    private fun parseChapter(obj: JsonObject, fallbackOrder: Int): FanqieChapter? {
        val id = obj.str("itemId").ifBlank { obj.str("item_id") }
        if (!FanqieUrls.isValidId(id)) return null
        val title = obj.str("title").ifBlank { obj.str("chapter_title") }
        if (title.isBlank()) return null
        return FanqieChapter(
            id = id,
            title = title,
            order = obj.int("realChapterOrder") ?: fallbackOrder,
            locked = obj.bool("isChapterLock"),
            paid = obj.long("needPay") > 0 ||
                obj.bool("isPaidPublication") ||
                obj.bool("isPaidStory")
        )
    }

    private fun parseTags(element: JsonElement?): List<String> {
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull { tag ->
            when (tag) {
                is JsonObject -> tag.str("Name").ifBlank { tag.str("name") }
                    .takeIf { it.isNotBlank() }
                is JsonPrimitive -> tag.contentOrNull?.trim()?.takeIf { it.isNotBlank() }
                else -> null
            }
        }.distinct()
    }

    private fun splitTags(raw: String): List<String> {
        if (raw.isBlank()) return emptyList()
        return raw.split('/', ',', '，', '、')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
    }

    private fun statusLabel(creationStatus: Int?): String = when (creationStatus) {
        statusDone -> "已完结"
        statusDoing -> "连载中"
        else -> ""
    }

    private fun parseContentBlocks(content: String): List<FanqieContentBlock> {
        val blocks = mutableListOf<FanqieContentBlock>()
        var lastIndex = 0
        for (match in imageTag.findAll(content)) {
            addTextBlocks(content.substring(lastIndex, match.range.first), blocks)
            parseImageUrl(match.value)?.let { url ->
                blocks += FanqieContentBlock.Image(url)
            }
            lastIndex = match.range.last + 1
        }
        addTextBlocks(content.substring(lastIndex), blocks)
        return blocks
    }

    private fun addTextBlocks(raw: String, target: MutableList<FanqieContentBlock>) {
        if (raw.isBlank()) return
        val normalized = raw
            .replace(brTag, "\n")
            .replace(blockTag, "\n")
            .replace(anyTag, "")
        val decoded = decodeEntities(normalized)
        decoded.split('\n').forEach { line ->
            val text = line.replace(whitespace, " ").trim()
            if (text.isNotEmpty()) target += FanqieContentBlock.Paragraph(text)
        }
    }

    private fun parseImageUrl(tag: String): String? {
        val markerIndex = tag.indexOf(imagePlaceholder)
        if (markerIndex >= 0) {
            val start = tag.indexOf('{', markerIndex + imagePlaceholder.length)
            if (start >= 0) {
                val payload = parseJsonObjectAt(tag, start)
                val webUri = payload?.str("web_uri")?.trim().orEmpty()
                if (webUri.isNotEmpty() &&
                    !webUri.startsWith("http://", ignoreCase = true) &&
                    !webUri.startsWith("https://", ignoreCase = true) &&
                    webUri.none { it.isWhitespace() || it == '"' || it == '<' || it == '>' } &&
                    !webUri.contains("..") &&
                    !webUri.contains('\\')
                ) {
                    val normalized = FanqieUrls.normalizeImageUrl(
                        "${FanqieUrls.IMAGE_ORIGIN}/large/${webUri.trimStart('/')}"
                    )
                    if (normalized != null) return normalized
                }
            }
        }
        val direct = srcAttribute.find(tag)?.groupValues?.get(1)?.trim().orEmpty()
        if (direct.startsWith("http://", ignoreCase = true) ||
            direct.startsWith("https://", ignoreCase = true) ||
            direct.startsWith("//")
        ) {
            return FanqieUrls.normalizeImageUrl(direct)
        }
        return null
    }

    private fun extractInitialState(html: String): JsonObject? {
        val markerIndex = html.indexOf("__INITIAL_STATE__")
        if (markerIndex < 0) return null
        val start = html.indexOf('{', markerIndex)
        if (start < 0) return null
        return parseJsonObjectAt(html, start)
    }

    private fun parseJsonObjectAt(text: String, start: Int): JsonObject? {
        if (start !in text.indices || text[start] != '{') return null
        var depth = 0
        var inString = false
        var escaped = false
        for (index in start until text.length) {
            val ch = text[index]
            if (inString) {
                when {
                    escaped -> escaped = false
                    ch == '\\' -> escaped = true
                    ch == '"' -> inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            val raw = text.substring(start, index + 1)
                            return runCatching {
                                json.parseToJsonElement(raw) as? JsonObject
                            }.getOrNull()
                        }
                    }
                }
            }
        }
        return null
    }

    private fun decodeEntities(text: String): String {
        var result = text
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
        result = numericEntity.replace(result) { match ->
            val isHex = match.groupValues[1].isNotEmpty()
            val code = match.groupValues[2].toIntOrNull(if (isHex) 16 else 10)
            if (code != null && code in 0..0x10FFFF) {
                String(Character.toChars(code))
            } else {
                match.value
            }
        }
        return result
    }

    private fun JsonObject.str(name: String): String =
        (this[name] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun JsonObject.int(name: String): Int? =
        (this[name] as? JsonPrimitive)?.contentOrNull?.trim()?.toIntOrNull()

    private fun JsonObject.long(name: String): Long =
        (this[name] as? JsonPrimitive)?.contentOrNull?.trim()?.toLongOrNull() ?: 0L

    private fun JsonObject.bool(name: String): Boolean {
        val primitive = this[name] as? JsonPrimitive ?: return false
        return primitive.booleanOrNull
            ?: primitive.contentOrNull?.trim()?.let { it == "1" || it.equals("true", ignoreCase = true) }
            ?: false
    }
}
