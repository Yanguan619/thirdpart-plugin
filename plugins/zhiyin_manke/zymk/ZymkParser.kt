package com.dsh.vbz.plugin.zymk

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.util.Locale

/**
 * 解析知音漫客公开元数据：
 *
 * - 搜索：`/apinew/getsortlist/` 的 JSON（标题、ID、最新话、简介短句、评分）；
 * - 作品：`/{id}/` 的服务端 SSR HTML（og:novel:*、`.desc-con`、`#chapterList` 相对章节链接）。
 *
 * 只解析公开元数据与目录标题/链接。章节页、章节图片、正文都不会由这里请求或解析，
 * 阅读一律在应用内 WebView 打开官网页面完成。
 */
object ZymkParser {
    private val JSON = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }
    private val DOT = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)

    private val META_TAG = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val ATTRIBUTE = Regex(
        """([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))"""
    )
    private val H1_TAG = Regex("""<h1\b([^>]*)>(.*?)</h1>""", DOT)
    private val ANCHOR_TAG = Regex("""<a\b([^>]*)>(.*?)</a>""", DOT)
    private val AUTHOR_BLOCK = Regex(
        """<div\b[^>]*class=["'][^"']*\bauthor-info\b[^"']*["'][^>]*>.*?<p\b[^>]*class=["'][^"']*\bname\b[^"']*["'][^>]*>\s*<a\b[^>]*>(.*?)</a>""",
        DOT
    )
    private val DESC_BLOCK = Regex(
        """<div\b[^>]*class=["'][^"']*\bdesc-con\b[^"']*["'][^>]*>(.*?)</div>""",
        DOT
    )
    private val TAGS_BLOCK = Regex(
        """<div\b[^>]*id=["']randomColor["'][^>]*>(.*?)</div>""",
        DOT
    )
    private val UPDATE_NOTE = Regex(
        """<span\b[^>]*class=["'][^"']*\bupdate-time\b[^"']*["'][^>]*>(.*?)</span>""",
        DOT
    )
    private val UPDATE_BLOCK = Regex(
        """<p\b[^>]*class=["'][^"']*\bupdate\b[^"']*["'][^>]*>(.*?)</p>""",
        DOT
    )
    private val SCORE_BLOCK = Regex(
        """<div\b[^>]*class=["'][^"']*\bscore-num\b[^"']*["'][^>]*>(.*?)</div>""",
        DOT
    )
    private val RATED_BLOCK = Regex(
        """<div\b[^>]*class=["'][^"']*\brated\b[^"']*["'][^>]*>(.*?)</div>""",
        DOT
    )
    private val CHAPTER_LIST = Regex(
        """<ul\b[^>]*\bid=["']chapterList["'][^>]*>(.*?)</ul>""",
        DOT
    )
    private val CHAPTER_ITEM = Regex(
        """<li\b[^>]*\bdata-id=["'](\d+)["'][^>]*>(.*?)</li>""",
        DOT
    )
    private val CHAPTER_ID_IN_URL = Regex("""/(\d+)/(\d+)\.html""")
    private val CHAPTER_ID_TAIL = Regex("""/(\d+)\.html""")
    private val RATING_COUNT = Regex("""(\d[\d,]*)\s*人""")
    private val BR_TAG = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE)
    private val ANY_TAG = Regex("""<[^>]+>""")
    private val WHITESPACE = Regex("""\s+""")
    private val ENTITY = Regex("""&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z][a-zA-Z0-9]+);""")

    private val NAMED_ENTITIES = mapOf(
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "nbsp" to " ",
        "hellip" to "…",
        "mdash" to "—",
        "ndash" to "–",
        "ldquo" to "“",
        "rdquo" to "”",
        "lsquo" to "‘",
        "rsquo" to "’",
        "middot" to "·",
        "copy" to "©",
        "reg" to "®",
        "trade" to "™",
        "times" to "×",
        "laquo" to "«",
        "raquo" to "»",
        "emsp" to " ",
        "ensp" to " ",
        "bull" to "•",
        "deg" to "°",
        "yen" to "¥",
        "permil" to "‰"
    )

    fun parseSearch(json: String): ZymkSearchPage {
        val body = json.trim()
        if (body.isEmpty()) throw ZhiyinMankeParseException(ZymkErrors.searchFormat())
        val envelope = try {
            JSON.decodeFromString(ZymkSearchEnvelope.serializer(), body)
        } catch (e: SerializationException) {
            throw ZhiyinMankeParseException(ZymkErrors.searchFormat())
        } catch (e: IllegalArgumentException) {
            throw ZhiyinMankeParseException(ZymkErrors.searchFormat())
        }
        val status = envelope.status
            ?: throw ZhiyinMankeParseException(ZymkErrors.searchFormat())
        if (status != 0) {
            throw ZhiyinMankeException(ZymkErrors.apiCode("搜索", status, envelope.msg))
        }
        val page = envelope.data?.page
            ?: throw ZhiyinMankeParseException(ZymkErrors.searchMissingData())
        val results = page.comicList.mapNotNull { item ->
            val id = item.comicId.takeIf { it > 0 }?.toString()
                ?: return@mapNotNull null
            val title = cleanText(item.comicName)
            if (title.isBlank()) return@mapNotNull null
            ZymkSearchResult(
                id = id,
                title = title,
                coverUrl = ZymkSite.cover(id),
                latestChapter = cleanText(item.lastChapter?.name.orEmpty()),
                feature = cleanText(item.comicFeature),
                score = item.score?.let(::formatScore).orEmpty()
            )
        }.distinctBy { it.id }
        val total = maxOf(page.totalNum, results.size).coerceAtLeast(0)
        val current = page.currentPage.takeIf { it > 0 } ?: 1
        val totalPages = when {
            page.totalPage > 0 -> page.totalPage
            total > 0 -> 1
            else -> 0
        }
        return ZymkSearchPage(
            total = total,
            page = current,
            totalPages = totalPages,
            results = results
        )
    }

    fun parseDetail(html: String, fallbackId: String): ZymkDetail {
        if (html.isBlank()) throw ZhiyinMankeParseException(ZymkErrors.detailFormat())
        val h1 = h1Info(html)
        val title = cleanText(metaContent(html, "og:novel:book_name").orEmpty())
            .ifBlank { h1?.first.orEmpty() }
            .ifBlank { cleanText(metaContent(html, "og:title").orEmpty()) }
        if (title.isBlank()) {
            if (looksLikeHomePage(html)) {
                throw ZhiyinMankeUnavailableException(ZymkErrors.detailUnavailable())
            }
            throw ZhiyinMankeParseException(ZymkErrors.detailFormat())
        }

        val id = fallbackId.takeIf { ZymkSite.isValidId(it) }
            ?: h1?.second?.takeIf { ZymkSite.isValidId(it) }
            ?: extractIdFromUrl(metaContent(html, "og:url"))
            ?: fallbackId

        val author = cleanText(metaContent(html, "og:novel:author").orEmpty())
            .ifBlank {
                AUTHOR_BLOCK.find(html)?.groupValues?.get(1)?.let(::cleanText).orEmpty()
            }
        val cover = normalizeUrl(metaContent(html, "og:image"))
            ?: ZymkSite.cover(id)
        val description = cleanText(DESC_BLOCK.find(html)?.groupValues?.get(1).orEmpty())
            .ifBlank { cleanText(metaContent(html, "og:description").orEmpty()) }
        val status = cleanText(metaContent(html, "og:novel:status").orEmpty())
        val updateNote = cleanText(UPDATE_NOTE.find(html)?.groupValues?.get(1).orEmpty())
        val updateTime = cleanText(metaContent(html, "og:novel:update_time").orEmpty())
            .ifBlank {
                cleanText(UPDATE_BLOCK.find(html)?.groupValues?.get(1).orEmpty())
                    .replace(Regex("""^(?:最后更新|更新时间|更新)\s*[:：]\s*"""), "")
                    .trim()
            }
        val tags = parseTags(html)
        val score = SCORE_BLOCK.find(html)?.groupValues?.get(1)
            ?.let(::cleanText)
            ?.removeSuffix("分")
            ?.trim()
            .orEmpty()
        val ratingCount = RATED_BLOCK.find(html)?.groupValues?.get(1)
            ?.let(::cleanText)
            ?.let { text -> RATING_COUNT.find(text)?.groupValues?.get(1) ?: text }
            .orEmpty()

        val latestName = cleanText(metaContent(html, "og:novel:latest_chapter_name").orEmpty())
        val latestId = metaContent(html, "og:novel:latest_chapter_url")
            ?.let(::extractChapterId)
            ?.takeIf { ZymkSite.isValidId(it) }
        val latestChapter = if (latestName.isNotBlank() && latestId != null) {
            ZymkChapter(
                id = latestId,
                title = latestName,
                url = ZymkSite.chapter(id, latestId)
            )
        } else {
            null
        }

        val listBlock = CHAPTER_LIST.find(html)?.groupValues?.get(1).orEmpty()
        val chapters = CHAPTER_ITEM.findAll(listBlock).mapNotNull { match ->
            val dataId = match.groupValues[1]
            val body = match.groupValues[2]
            val anchor = ANCHOR_TAG.find(body) ?: return@mapNotNull null
            val attrs = parseAttributes(anchor.groupValues[1])
            val hrefId = attrs["href"]
                ?.let(::extractChapterId)
                ?: attrs["href"]
                    ?.trim()
                    ?.removeSuffix(".html")
                    ?.takeIf { ZymkSite.isValidId(it) }
            val chapterId = dataId.takeIf { ZymkSite.isValidId(it) } ?: hrefId
                ?: return@mapNotNull null
            val chapterTitle = cleanText(attrs["title"].orEmpty())
                .ifBlank { cleanText(anchor.groupValues[2]) }
            if (chapterTitle.isBlank()) return@mapNotNull null
            ZymkChapter(
                id = chapterId,
                title = chapterTitle,
                url = ZymkSite.chapter(id, chapterId)
            )
        }.distinctBy { it.id }.toList()

        return ZymkDetail(
            id = id,
            title = title,
            author = author,
            coverUrl = cover,
            description = description,
            status = status,
            updateNote = updateNote,
            updateTime = updateTime,
            tags = tags,
            score = score,
            ratingCount = ratingCount,
            latestChapter = latestChapter,
            chapters = chapters,
            officialUrl = ZymkSite.detail(id)
        )
    }

    private fun parseTags(html: String): List<String> {
        val block = TAGS_BLOCK.find(html)?.groupValues?.get(1).orEmpty()
        val fromAnchors = ANCHOR_TAG.findAll(block).mapNotNull { match ->
            val attrs = parseAttributes(match.groupValues[1])
            val text = cleanText(match.groupValues[2])
            val title = cleanText(attrs["title"].orEmpty())
            // 官网标签的 title 常带「漫画」后缀（如 title="热血漫画">热血</a>），优先显示可见文本。
            text.ifBlank { title }.takeIf { it.isNotBlank() }
        }.distinct().take(8).toList()
        if (fromAnchors.isNotEmpty()) return fromAnchors
        return cleanText(metaContent(html, "og:novel:category").orEmpty())
            .split(WHITESPACE)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(8)
    }

    private fun h1Info(html: String): Pair<String, String?>? {
        for (match in H1_TAG.findAll(html)) {
            val attrs = parseAttributes(match.groupValues[1])
            val cls = attrs["class"].orEmpty()
            val dataId = attrs["data-comic_id"]
            if (dataId == null && !cls.split(' ').contains("title")) continue
            val text = cleanText(match.groupValues[2])
            if (text.isNotBlank()) return text to dataId
        }
        return null
    }

    private fun metaContent(html: String, property: String): String? {
        return META_TAG.findAll(html).firstNotNullOfOrNull { match ->
            val attrs = parseAttributes(match.value)
            val key = attrs["property"]?.takeIf { it.isNotBlank() } ?: attrs["name"]
            if (key.equals(property, ignoreCase = true)) attrs["content"] else null
        }?.let(::decodeEntities)
    }

    internal fun parseAttributes(tag: String): Map<String, String> {
        val attrs = HashMap<String, String>()
        for (match in ATTRIBUTE.findAll(tag)) {
            val name = match.groupValues[1].lowercase(Locale.ROOT)
            val value = match.groups[2]?.value
                ?: match.groups[3]?.value
                ?: match.groups[4]?.value
                ?: ""
            attrs[name] = value
        }
        return attrs
    }

    private fun looksLikeHomePage(html: String): Boolean {
        return html.contains("PAGE_TYPE=\"index\"") ||
            html.contains("PAGE_TYPE='index'") ||
            (html.contains("漫画分类大全") && html.contains("知音漫客网"))
    }

    private fun extractChapterId(url: String): String? {
        return CHAPTER_ID_IN_URL.find(url)?.groupValues?.get(2)
            ?: CHAPTER_ID_TAIL.find(url)?.groupValues?.get(1)
    }

    private fun extractIdFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return CHAPTER_ID_IN_URL.find(url)?.groupValues?.get(1)
            ?: Regex("""/(\d+)/""").find(url)?.groupValues?.get(1)
    }

    private fun normalizeUrl(raw: String?): String? {
        val value = decodeEntities(raw.orEmpty()).trim()
        if (value.isEmpty()) return null
        if (value.endsWith("space.gif") || value.contains("/images/default/")) return null
        return when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://") -> "https://" + value.removePrefix("http://")
            value.startsWith("https://") -> value
            else -> null
        }
    }

    private fun formatScore(value: Double): String =
        String.format(Locale.US, "%.2f", value)

    internal fun cleanText(raw: String): String {
        if (raw.isBlank()) return ""
        val withoutBreaks = BR_TAG.replace(raw, " ")
        val withoutTags = ANY_TAG.replace(withoutBreaks, " ")
        return WHITESPACE.replace(decodeEntities(withoutTags), " ").trim()
    }

    internal fun decodeEntities(raw: String): String {
        if ('&' !in raw) return raw
        return ENTITY.replace(raw) { match ->
            val entity = match.groupValues[1]
            when {
                entity.startsWith("#x", ignoreCase = true) ->
                    entity.substring(2).toIntOrNull(16)?.let(::codePoint) ?: match.value
                entity.startsWith("#") ->
                    entity.substring(1).toIntOrNull()?.let(::codePoint) ?: match.value
                else -> NAMED_ENTITIES[entity.lowercase(Locale.ROOT)] ?: match.value
            }
        }
    }

    private fun codePoint(value: Int): String =
        if (Character.isValidCodePoint(value) && value > 0) {
            String(Character.toChars(value))
        } else {
            ""
        }
}
