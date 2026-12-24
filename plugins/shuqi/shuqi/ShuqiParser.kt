package com.dsh.vbz.plugin.shuqi

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Base64
import java.util.Locale

/**
 * 书旗官方公开 H5 JSON 响应的最小解析器。
 *
 * - 只解析搜索、详情、目录与免费章节正文，不解析登录/付费/用户接口；
 * - 所有解析失败、错误响应、登录/付费/验证码提示都返回 null，由客户端给出可读错误；
 * - 锁定章节绝不保留可请求的正文地址；
 * - 正文解码是官方 H5 公开前端流程：rot13 → Base64 → 去掉 HTML 标签/实体，保留段落。
 */
object ShuqiParser {
    private val anyTag = Regex("(?is)<[^>]+>")
    private val lineBreak = Regex("(?i)<br\\s*/?>")
    private val paragraphEnd = Regex("(?i)</p\\s*>|</div\\s*>|</h[1-6]\\s*>")
    private val scriptBlock = Regex("(?is)<script\\b[^>]*>.*?</script>")
    private val styleBlock = Regex("(?is)<style\\b[^>]*>.*?</style>")
    private val noscriptBlock = Regex("(?is)<noscript\\b[^>]*>.*?</noscript>")
    private val htmlComment = Regex("(?s)<!--.*?-->")
    private val numericEntity = Regex("&#(x?)([0-9A-Fa-f]+);")

    private val contentErrorMarkers = listOf(
        "请先登录",
        "请登录后",
        "登录后阅读",
        "购买后阅读",
        "订阅后阅读",
        "开通会员",
        "验证码",
        "人机验证",
        "访问过于频繁",
        "操作过于频繁",
        "章节不存在",
        "内容不存在",
        "作品不存在",
        "已下架"
    )

    /**
     * 解析搜索接口。返回 null 表示响应不是可识别的 JSON（结构错误/改版/风控页）；
     * 返回空列表表示服务端正常但没有结果。听书/有声条目会被过滤，只保留小说。
     */
    fun parseSearch(body: String): List<ShuqiSearchResult>? {
        val root = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
            ?: return null
        val data = root["data"]
        val aladdin = root["aladdin"] as? JsonObject
        if (data != null && data !is JsonArray) return null
        val results = LinkedHashMap<Long, ShuqiSearchResult>()

        fun add(item: JsonObject?) {
            if (item == null) return
            if (isAudio(item)) return
            val id = item.long("bid") ?: item.long("bookId") ?: return
            val title = item.str("title").ifBlank { item.str("bookName") }
            if (title.isBlank()) return
            val words = item.int("words") ?: 0
            results.putIfAbsent(
                id,
                ShuqiSearchResult(
                    id = id,
                    title = title,
                    author = item.str("author").ifBlank { item.str("authorName") },
                    coverUrl = ShuqiUrls.normalizeCoverUrl(
                        item.strOrNull("cover") ?: item.strOrNull("imgUrl")
                    ),
                    category = item.str("second_category_name")
                        .ifBlank { item.str("first_category_name") }
                        .ifBlank { item.str("category") },
                    status = statusLabel(item.strOrNull("status")),
                    wordCount = formatWordCount(words),
                    description = item.str("desc")
                )
            )
        }

        add(aladdin)
        (data as? JsonArray)?.forEach { add(it as? JsonObject) }
        return results.values.toList()
    }

    /** 解析 `state=200` 的详情接口；state 非 200、字段缺失或 bookId 不一致返回 null。 */
    fun parseBookDetail(body: String, expectedId: Long = -1L): ShuqiBookDetail? {
        val root = parseSuccessRoot(body) ?: return null
        val data = root["data"] as? JsonObject ?: return null
        val id = data.long("bookId") ?: return null
        if (expectedId > 0 && id != expectedId) return null
        val title = data.str("bookName").ifBlank { data.str("title") }
        if (title.isBlank()) return null
        val tags = (data["tag"] as? JsonArray)
            ?.mapNotNull { (it as? JsonObject)?.str("tagName")?.takeIf(String::isNotBlank) }
            ?.distinct()
            .orEmpty()
        return ShuqiBookDetail(
            id = id,
            title = title,
            author = data.str("authorName"),
            coverUrl = ShuqiUrls.normalizeCoverUrl(data.strOrNull("imgUrl")),
            intro = data.str("desc").ifBlank { data.str("intro") },
            status = statusLabel(data.strOrNull("state")),
            category = data.str("className").ifBlank { data.str("category") },
            tags = tags,
            wordCount = data.str("wordCount"),
            chapterCount = data.int("chapterNum") ?: 0,
            freeStack = data.int("freeStack"),
            hidden = data.bool("hide", default = false),
            readable = data.bool("readIsOpen", default = true) &&
                data.bool("listIsOpen", default = true),
            officialUrl = ShuqiUrls.coverPageUrl(id),
            catalogUrl = ShuqiUrls.catalogPageUrl(id)
        )
    }

    /**
     * 解析目录接口。
     *
     * 章节按接口给出的卷顺序/章顺序原样保留，不排序、不补章。
     * 锁定规则与官方 H5 对匿名用户（platform 0）一致：
     * `locked = !isFreeRead || (freeStack == 2 && chapterPrice != 0)`；
     * 缺少 `isFreeRead` 视为锁定；未能构造合法官方免费正文 URL 的免费章也保守转为锁定。
     */
    fun parseCatalog(
        body: String,
        expectedBookId: Long = -1L,
        freeStack: Int? = null
    ): ShuqiCatalog? {
        val root = parseSuccessRoot(body) ?: return null
        val data = root["data"] as? JsonObject ?: return null
        val bookId = data.long("bookId") ?: expectedBookId.takeIf { it > 0 } ?: return null
        if (expectedBookId > 0 && bookId != expectedBookId) return null
        val volumeArray = data["chapterList"] as? JsonArray ?: return null
        val freePrefix = data.strOrNull("freeContUrlPrefix")
        val rawChapterCount = volumeArray.sumOf {
            ((it as? JsonObject)?.get("volumeList") as? JsonArray)?.size ?: 0
        }
        val volumes = mutableListOf<ShuqiVolume>()
        volumeArray.forEach { volumeElement ->
            val volume = volumeElement as? JsonObject ?: return@forEach
            val volumeTitle = volume.str("volumeName").ifBlank { "正文" }
            val chapterArray = volume["volumeList"] as? JsonArray ?: return@forEach
            val chapters = mutableListOf<ShuqiChapter>()
            chapterArray.forEach { chapterElement ->
                val chapter = chapterElement as? JsonObject ?: return@forEach
                val chapterId = chapter.long("chapterId") ?: return@forEach
                val chapterTitle = chapter.str("chapterName").ifBlank { chapter.str("title") }
                if (chapterTitle.isBlank()) return@forEach
                val isFreeRead = chapter.bool("isFreeRead", default = false)
                val priceZero = isZeroPrice(chapter.str("chapterPrice"))
                val lockedByPrice = freeStack == 2 && !priceZero
                var locked = !isFreeRead || lockedByPrice
                val candidateUrl = if (locked) {
                    null
                } else {
                    ShuqiUrls.contentUrl(freePrefix, chapter.strOrNull("contUrlSuffix"))
                }
                if (!locked && candidateUrl == null) locked = true
                chapters += ShuqiChapter(
                    id = chapterId,
                    title = chapterTitle,
                    locked = locked,
                    wordCount = chapter.str("wordCount"),
                    contentUrl = if (locked) null else candidateUrl
                )
            }
            if (chapters.isNotEmpty()) {
                volumes += ShuqiVolume(title = volumeTitle, chapters = chapters)
            }
        }
        if (rawChapterCount > 0 && volumes.isEmpty()) return null
        return ShuqiCatalog(bookId = bookId, volumes = volumes)
    }

    /**
     * 解析免费章节正文。
     *
     * 只接受 `state=200` 且 `ChapterContent` 非空的响应；缺失、错误页、登录/付费/验证码提示
     * 以及无法解码的内容都返回 null，不伪造正文。
     */
    fun parseChapterContent(
        body: String,
        title: String,
        sourceUrl: String = ""
    ): ShuqiChapterContent? {
        val root = parseSuccessRoot(body) ?: return null
        val raw = root.str("ChapterContent")
        if (raw.isBlank()) return null
        val decoded = decodeChapterContent(raw) ?: return null
        val paragraphs = htmlToParagraphs(decoded)
        if (paragraphs.isEmpty()) return null
        val joined = paragraphs.joinToString("\n")
        if (joined.length <= 300 && contentErrorMarkers.any { joined.contains(it) }) return null
        return ShuqiChapterContent(
            title = title,
            paragraphs = paragraphs,
            sourceUrl = sourceUrl
        )
    }

    /** 提取官方 JSON 错误提示（仅用于展示，不参与任何授权判断）。 */
    fun errorMessage(body: String): String? {
        val root = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
            ?: return null
        val top = root.strOrNull("message")?.trim()?.takeIf { it.isNotBlank() }
        if (top != null) return top
        val info = root["info"] as? JsonObject
        return info?.strOrNull("message")?.trim()?.takeIf { it.isNotBlank() }
    }

    /** 官方 H5 章节正文公开变换的可逆实现：rot13 → Base64 → UTF-8。 */
    fun decodeChapterContent(raw: String): String? {
        val rotated = rot13(raw.trim())
        val bytes = runCatching { Base64.getMimeDecoder().decode(rotated) }.getOrNull() ?: return null
        val text = String(bytes, Charsets.UTF_8)
        if (text.isBlank()) return null
        if (text.contains('\uFFFD')) return null
        if (text.none { it in '\u4e00'..'\u9fff' || it.isLetterOrDigit() || it == '<' || it == '&' }) {
            return null
        }
        return text
    }

    private fun parseSuccessRoot(body: String): JsonObject? {
        val root = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
            ?: return null
        val state = root.strOrNull("state")?.trim()
        if (state == null || !isSuccessState(state)) return null
        return root
    }

    private fun isSuccessState(state: String): Boolean {
        return state == "200" || state == "200.0"
    }

    private fun isAudio(item: JsonObject): Boolean {
        val topClass = item.strOrNull("top_class") ?: item.strOrNull("topClass")
        if (topClass == "777") return true
        val first = item.strOrNull("first_category_name").orEmpty()
        return first == "听书" || first == "有声读物"
    }

    private fun isZeroPrice(raw: String): Boolean {
        val value = raw.trim()
        if (value.isEmpty()) return false
        val number = value.toDoubleOrNull()
        return if (number != null) number == 0.0 else value == "0"
    }

    private fun statusLabel(raw: String?): String {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return ""
        return if (value == "0") "连载" else "完结"
    }

    private fun formatWordCount(words: Int): String {
        if (words <= 0) return ""
        return if (words >= 10000) {
            String.format(Locale.US, "%.1f万字", words / 10000.0)
        } else {
            "${words}字"
        }
    }

    private fun htmlToParagraphs(html: String): List<String> {
        var cleaned = htmlComment.replace(html, "")
        cleaned = scriptBlock.replace(cleaned, " ")
        cleaned = styleBlock.replace(cleaned, " ")
        cleaned = noscriptBlock.replace(cleaned, " ")
        cleaned = lineBreak.replace(cleaned, "\n")
        cleaned = paragraphEnd.replace(cleaned, "\n")
        cleaned = anyTag.replace(cleaned, " ")
        return cleaned
            .split('\n')
            .map { decodeEntities(it).trim(' ', '\t', '\r', '\n', '\u00a0') }
            .filter { it.isNotEmpty() }
    }

    private fun decodeEntities(value: String): String {
        var decoded = numericEntity.replace(value) { match ->
            val hex = match.groupValues[1].isNotEmpty()
            val code = match.groupValues[2].toIntOrNull(if (hex) 16 else 10)
            if (code != null && code in 1..0x10FFFF) String(Character.toChars(code)) else match.value
        }
        return decoded
            .replace("&nbsp;", " ")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&hellip;", "…")
            .replace("&ldquo;", "“")
            .replace("&rdquo;", "”")
            .replace("&lsquo;", "‘")
            .replace("&rsquo;", "’")
            .replace("&middot;", "·")
            .replace("&times;", "×")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&amp;", "&")
    }

    private fun rot13(value: String): String {
        if (value.isEmpty()) return value
        return buildString(value.length) {
            value.forEach { ch ->
                when (ch) {
                    in 'A'..'Z' -> append((((ch - 'A') + 13) % 26 + 'A'.code).toChar())
                    in 'a'..'z' -> append((((ch - 'a') + 13) % 26 + 'a'.code).toChar())
                    else -> append(ch)
                }
            }
        }
    }

    private fun JsonObject.str(key: String): String = strOrNull(key).orEmpty()

    private fun JsonObject.strOrNull(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.contentOrNull
    }

    private fun JsonObject.long(key: String): Long? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.longOrNull ?: primitive.contentOrNull?.toLongOrNull()
    }

    private fun JsonObject.int(key: String): Int? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.intOrNull ?: primitive.contentOrNull?.toIntOrNull()
    }

    private fun JsonObject.bool(key: String, default: Boolean): Boolean {
        val primitive = this[key] as? JsonPrimitive ?: return default
        return primitive.booleanOrNull ?: when (primitive.contentOrNull?.trim()?.lowercase(Locale.ROOT)) {
            "true", "1" -> true
            "false", "0" -> false
            else -> default
        }
    }
}
