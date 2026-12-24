package com.dsh.vbz.plugin.tencentcomic

import java.util.Locale

/**
 * Parses the public, server-rendered PC pages of 腾讯动漫 (ac.qq.com).
 *
 * Only metadata and chapter titles are read here. Free public chapter pages
 * and their images are loaded by [TencentComicReaderSource] for native reading;
 * paid/VIP, login and captcha flows stay in the in-app official WebView.
 */
object TencentComicParser {
    private val DOT = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)

    private val META_TAG = Regex("""<meta\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val ANCHOR_TAG = Regex("""<a\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val IMG_TAG = Regex("""<img\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val ATTRIBUTE = Regex(
        """([a-zA-Z_:][-a-zA-Z0-9_:.]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))"""
    )

    private val TOTAL = Regex("""all_total_num[^>]*>\s*(\d+)""")
    private val SEARCH_LIST = Regex("""<ul[^>]*mod_all_works_list[^>]*>(.*?)</ul>""", DOT)
    private val LIST_ITEM = Regex("""<li\b[^>]*>(.*?)</li>""", DOT)
    private val H4_BLOCK = Regex("""<h4[^>]*>(.*?)</h4>""", DOT)
    private val UPDATE_BLOCK = Regex("""<h3[^>]*mod_book_update[^>]*>(.*?)</h3>""", DOT)
    private val TAG_BLOCK = Regex("""<sub[^>]*>(.*?)</sub>""", DOT)
    private val COMIC_ID_IN_HREF = Regex("""/Comic/comicInfo/id/(\d+)""", RegexOption.IGNORE_CASE)

    private val INTRO_BLOCK = Regex("""<p[^>]*works-intro-short[^>]*>(.*?)</p>""", DOT)
    private val TITLE_BLOCK = Regex(
        """<h1[^>]*works-intro-title[^>]*>\s*<strong>(.*?)</strong>""", DOT
    )
    private val STATUS_BLOCK = Regex("""<label[^>]*works-intro-status[^>]*>(.*?)</label>""", DOT)
    private val CHAPTER_LIST = Regex("""<ol[^>]*works-chapter-list[^>]*>(.*?)</ol>""", DOT)
    private val CHAPTER_SPAN = Regex("""<span[^>]*works-chapter-item[^>]*>(.*?)</span>""", DOT)
    private val CHAPTER_ANCHOR = Regex(
        """<a[^>]*href=["']/ComicView/index/id/(\d+)/cid/(\d+)["'][^>]*>(.*?)</a>""", DOT
    )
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
        "copy" to "©"
    )

    fun parseSearch(html: String): TencentComicSearchPage {
        val total = TOTAL.find(html)?.groupValues?.get(1)?.toIntOrNull()
        val list = SEARCH_LIST.find(html)?.groupValues?.get(1).orEmpty()
        val results = LinkedHashMap<String, TencentComicSummary>()

        for (item in LIST_ITEM.findAll(list)) {
            val block = item.groupValues[1]
            val h4 = H4_BLOCK.find(block)?.groupValues?.get(1) ?: continue
            val anchorTag = ANCHOR_TAG.find(h4)?.value ?: continue
            val anchor = parseAttributes(anchorTag)
            val id = anchor["href"]
                ?.let { COMIC_ID_IN_HREF.find(it)?.groupValues?.get(1) }
            if (id == null) continue
            val title = anchor["title"]?.let(::decode)
                ?.takeIf { it.isNotBlank() }
                ?: cleanText(h4)
            if (title.isBlank()) continue

            val img = IMG_TAG.find(block)?.value?.let(::parseAttributes)
            val cover = normalizeUrl(
                img?.get("data-original") ?: img?.get("data-src") ?: img?.get("src")
            )
            val latest = UPDATE_BLOCK.find(block)?.groupValues?.get(1).orEmpty().let(::cleanText)
            val tags = TAG_BLOCK.findAll(block)
                .map { cleanText(it.groupValues[1]) }
                .filter { it.isNotEmpty() }
                .distinct()
                .toList()

            results[id] = TencentComicSummary(
                id = id,
                title = title,
                coverUrl = cover,
                latestChapter = latest,
                tags = tags
            )
        }

        return TencentComicSearchPage(
            total = total ?: results.size,
            results = results.values.toList()
        )
    }

    fun parseDetail(html: String, fallbackId: String): TencentComicDetail {
        val title = metaContent(html, "og:novel:book_name")
            ?: TITLE_BLOCK.find(html)?.groupValues?.get(1)?.let(::cleanText)
            ?: ""
        val author = metaContent(html, "og:novel:author").orEmpty()
        val cover = normalizeUrl(metaContent(html, "og:image"))
        val description = INTRO_BLOCK.find(html)?.groupValues?.get(1)?.let(::cleanText)
            ?.takeIf { it.isNotBlank() }
            ?: metaContent(html, "og:description").orEmpty()
        val status = metaContent(html, "og:novel:status")
            ?: STATUS_BLOCK.find(html)?.groupValues?.get(1)?.let(::cleanText)
            ?: ""
        val category = metaContent(html, "og:novel:category").orEmpty()
        val latest = metaContent(html, "og:novel:latest_chapter_name").orEmpty()
        val updateTime = metaContent(html, "og:novel:update_time").orEmpty()

        val chapterList = CHAPTER_LIST.find(html)?.groupValues?.get(1).orEmpty()
        val chapters = CHAPTER_SPAN.findAll(chapterList).mapNotNull { match ->
            val body = match.groupValues[1]
            val anchorMatch = CHAPTER_ANCHOR.find(body) ?: return@mapNotNull null
            val chapterId = anchorMatch.groupValues[2]
            val visibleTitle = cleanText(anchorMatch.groupValues[3])
            val anchorTitle = ANCHOR_TAG.find(anchorMatch.value)
                ?.value
                ?.let(::parseAttributes)
                ?.get("title")
                ?.let(::decode)
                .orEmpty()
            val fallbackTitle = anchorTitle
                .substringBefore(" 更新时间")
                .substringAfterLast("：")
                .trim()
                .ifBlank { anchorTitle }
            val chapterTitle = visibleTitle.ifBlank { fallbackTitle }
            if (chapterTitle.isBlank()) return@mapNotNull null
            TencentComicChapter(
                id = chapterId,
                title = chapterTitle,
                isPaid = body.contains("ui-icon-pay"),
                isNew = body.contains("ui-icon-wnew")
            )
        }.toList()

        return TencentComicDetail(
            id = fallbackId,
            title = title,
            author = author,
            coverUrl = cover,
            description = description,
            status = status,
            category = category,
            latestChapter = latest,
            updateTime = updateTime,
            chapters = chapters
        )
    }

    private fun metaContent(html: String, property: String): String? {
        return META_TAG.findAll(html).firstNotNullOfOrNull { match ->
            val attrs = parseAttributes(match.value)
            val key = attrs["property"]?.takeIf { it.isNotBlank() } ?: attrs["name"]
            if (key.equals(property, ignoreCase = true)) attrs["content"] else null
        }?.let(::decode)
    }

    private fun parseAttributes(tag: String): Map<String, String> {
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

    private fun normalizeUrl(raw: String?): String? {
        val value = decode(raw.orEmpty()).trim()
        if (value.isEmpty()) return null
        if (value.endsWith("blank.gif") || value.contains("/images/blank.gif")) return null
        return when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://") -> "https://" + value.removePrefix("http://")
            value.startsWith("https://") -> value
            else -> null
        }
    }

    private fun cleanText(raw: String): String {
        val withoutBreaks = BR_TAG.replace(raw, " ")
        val withoutTags = ANY_TAG.replace(withoutBreaks, " ")
        return WHITESPACE.replace(decode(withoutTags), " ").trim()
    }

    private fun decode(raw: String): String {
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
