package com.dsh.vbz.plugin

import java.util.Locale

/**
 * 轻小说文库（jieqi CMS）公开页面的最小 HTML 解析器。
 *
 * 解析书目、详情元数据、目录链接，以及用户主动打开的公开章节页正文。
 * 正文只作为内存中的段落返回，不写磁盘；页面改版、登录页、验证码页或
 * 错误提示页一律返回 null，由客户端给出可读错误。
 */
object Wenku8HtmlParser {
    private const val ERROR_TEXT_MAX_LENGTH = 200

    private val anyTag = Regex("(?is)<[^>]+>")
    private val whitespace = Regex("\\s+")
    private val lineBreak = Regex("(?i)<br\\s*/?>")
    private val paragraphEnd = Regex("(?i)</p\\s*>|</div\\s*>")
    private val numericEntity = Regex("&#(x?)([0-9A-Fa-f]+);")
    private val htmlComment = Regex("(?s)<!--.*?-->")
    private val scriptBlock = Regex("(?is)<script\\b[^>]*>.*?</script>")
    private val styleBlock = Regex("(?is)<style\\b[^>]*>.*?</style>")
    private val noscriptBlock = Regex("(?is)<noscript\\b[^>]*>.*?</noscript>")
    private val insBlock = Regex("(?is)<ins\\b[^>]*>.*?</ins>")
    private val iframeBlock = Regex("(?is)<iframe\\b[^>]*>.*?</iframe>")
    private val adBlock = Regex(
        "(?is)<div\\b[^>]*(?:id|class)\\s*=\\s*[\"'][^\"']*" +
            "(?:\\bad\\b|\\bads\\b|advert|content_ads|readad)[^\"']*[\"'][^>]*>.*?</div>"
    )
    private val contentDivStart = Regex(
        "(?is)<div\\b[^>]*\\bid\\s*=\\s*[\"']content[\"'][^>]*>"
    )
    private val divTag = Regex("(?is)</?div\\b[^>]*>")
    private val anchorTag = Regex("(?is)<a\\b[^>]*>(.*?)</a>")
    private val chapterHeadingTag = Regex("(?is)<h1[^>]*>(.*?)</h1>")
    private val chapterTitleDiv = Regex(
        "(?is)<div[^>]*\\bclass\\s*=\\s*[\"'][^\"']*\\btitle\\b[^\"']*[\"'][^>]*>(.*?)</div>"
    )
    private val navLine = Regex(
        "^(?:上一章|下一章|上一页|下一页|目录|返回目录|返回书页|加入书签|推荐本书|" +
            "章节报错|举报章节|返回顶部)(?:\\s*(?:上一章|下一章|上一页|下一页|目录|" +
            "返回目录|返回书页|加入书签|推荐本书|章节报错|举报章节|返回顶部))*$"
    )
    private val chapterErrorMarkers = listOf(
        "该章节不存在",
        "章节不存在",
        "本章尚未发布",
        "该章节尚未发布",
        "章节已删除",
        "章节已被删除",
        "内容已被删除",
        "内容已删除",
        "作品已被删除",
        "该作品不存在",
        "本章正文缺失",
        "正文缺失",
        "内容正在手打中",
        "正在手打中",
        "请先登录",
        "请登录后",
        "人机验证",
        "验证码",
        "访问过于频繁",
        "操作过于频繁"
    )

    private val titleTag = Regex("(?is)<title[^>]*>(.*?)</title>")
    private val contentTitleTag = Regex(
        "(?is)<div[^>]*\\bid\\s*=\\s*[\"']title[\"'][^>]*>(.*?)</div>"
    )

    private val searchBlock = Regex(
        "(?is)<caption[^>]*>.*?结果.*?</caption>\\s*<tr[^>]*>(.*?)</table>"
    )
    private val searchCover = Regex(
        "(?is)<img\\b[^>]*?\\bsrc\\s*=\\s*[\"']([^\"']*?image/\\d+/(\\d+)/\\d+s\\.jpg)[\"']"
    )
    private val bookLink = Regex(
        "(?is)<a\\b[^>]*?href\\s*=\\s*[\"']([^\"']*?book/(\\d+)\\.htm[^\"']*)[\"'][^>]*>(.*?)</a>"
    )
    private val linkTitleAttr = Regex("(?is)\\btitle\\s*=\\s*[\"']([^\"']*)[\"']")
    private val imageSrc = Regex("(?is)<img\\b[^>]*?\\bsrc\\s*=\\s*[\"']([^\"']+)[\"']")

    private val tableCell = Regex("(?is)<td[^>]*>(.*?)</td>")
    private val introBlock = Regex(
        "(?is)<span[^>]*>[^<]*内容简介[：:]?[^<]*</span>\\s*" +
            "(?:<br[^>]*>\\s*)?<span[^>]*>(.*?)</span>"
    )
    private val introDiv = Regex(
        "(?is)<div[^>]*(?:id|class)\\s*=\\s*[\"'][^\"']*intro[^\"']*[\"'][^>]*>(.*?)</div>"
    )
    private val coverImage = Regex(
        "(?is)<img\\b[^>]*?\\bsrc\\s*=\\s*[\"']([^\"']+s\\.jpg)[\"']"
    )
    private val groupIdInIndexLink = Regex(
        "(?is)href\\s*=\\s*[\"'][^\"']*?novel/(\\d+)/\\d+/index\\.htm[^\"']*[\"']"
    )
    private val groupIdInChapterLink = Regex(
        "(?is)novel/(\\d+)/\\d+/\\d+\\.htm"
    )

    private val catalogCell = Regex(
        "(?is)<td[^>]*class\\s*=\\s*[\"'][^\"']*\\b(vcss|ccss)\\b[^\"']*[\"'][^>]*>(.*?)</td>"
    )
    private val anchor = Regex(
        "(?is)<a\\b[^>]*?href\\s*=\\s*[\"']([^\"']+)[\"'][^>]*>(.*?)</a>"
    )
    private val chapterHref = Regex("(\\d+)\\.htm(?:[?#].*)?$", RegexOption.IGNORE_CASE)

    fun parseSearchResults(
        html: String,
        baseUrl: String = Wenku8Urls.homeUrl()
    ): List<Wenku8SearchResult> {
        val scope = searchBlock.find(html)?.groupValues?.get(1) ?: html

        val covers = mutableMapOf<Int, String>()
        searchCover.findAll(scope).forEach { match ->
            val id = match.groupValues[2].toIntOrNull() ?: return@forEach
            val url = Wenku8Urls.normalizeAssetUrl(match.groupValues[1], baseUrl) ?: return@forEach
            covers.putIfAbsent(id, url)
        }

        val results = LinkedHashMap<Int, Wenku8SearchResult>()
        bookLink.findAll(scope).forEach { match ->
            val id = match.groupValues[2].toIntOrNull() ?: return@forEach
            val wholeAnchor = match.value
            val titleFromAttr = linkTitleAttr.find(wholeAnchor)
                ?.groupValues?.get(1)
                ?.let(::clean)
                .orEmpty()
            val titleFromText = clean(stripTags(match.groupValues[3]))
            val title = titleFromAttr.ifBlank { titleFromText }
            if (title.isBlank() || title == "我要阅读") return@forEach

            val coverFromAnchor = imageSrc.find(wholeAnchor)
                ?.groupValues?.get(1)
                ?.takeIf { it.contains("image/") }
                ?.let { Wenku8Urls.normalizeAssetUrl(it, baseUrl) }
            val cover = coverFromAnchor ?: covers[id]
            results.putIfAbsent(
                id,
                Wenku8SearchResult(id = id, title = title, coverUrl = cover)
            )
        }
        return results.values.take(80)
    }

    fun parseBookDetail(
        html: String,
        id: Int,
        baseUrl: String = Wenku8Urls.ORIGIN + "/"
    ): Wenku8BookDetail? {
        val title = parseBookTitle(html)
        if (title.isBlank() || title == "轻小说文库" || title.contains("搜索结果")) {
            return null
        }

        var author = ""
        var category = ""
        var status = ""
        var lastUpdate = ""
        var wordCount = ""

        tableCell.findAll(html).forEach { match ->
            val cell = clean(stripTags(match.groupValues[1]))
            if (author.isEmpty()) afterLabel(cell, "小说作者")?.let { author = it }
            if (category.isEmpty()) afterLabel(cell, "文库分类")?.let { category = it }
            if (status.isEmpty()) afterLabel(cell, "文章状态")?.let { status = it }
            if (lastUpdate.isEmpty()) afterLabel(cell, "最后更新")?.let { lastUpdate = it }
            if (wordCount.isEmpty()) afterLabel(cell, "全文长度")?.let { wordCount = it }
        }

        val introHtml = introBlock.find(html)?.groupValues?.get(1)
            ?: introDiv.find(html)?.groupValues?.get(1)
            ?: ""
        val intro = textFromHtml(introHtml).take(4000)

        val groupId = groupIdInIndexLink.find(html)?.groupValues?.get(1)?.toIntOrNull()
            ?: groupIdInChapterLink.find(html)?.groupValues?.get(1)?.toIntOrNull()

        val cover = coverImage.find(html)
            ?.groupValues?.get(1)
            ?.let { Wenku8Urls.normalizeAssetUrl(it, baseUrl) }
            ?: groupId?.let { Wenku8Urls.coverUrl(it, id) }

        return Wenku8BookDetail(
            id = id,
            title = title,
            author = author,
            category = category,
            status = status,
            lastUpdate = lastUpdate,
            wordCount = wordCount,
            intro = intro,
            coverUrl = cover,
            groupId = groupId,
            officialUrl = Wenku8Urls.bookUrl(id),
            catalogUrl = groupId?.let { Wenku8Urls.catalogUrl(it, id) }
        )
    }

    fun parseCatalog(
        html: String,
        baseUrl: String
    ): List<Wenku8Volume> {
        val volumes = mutableListOf<Wenku8Volume>()
        var volumeTitle = "正文"
        var chapters = mutableListOf<Wenku8Chapter>()

        fun flush() {
            if (chapters.isNotEmpty()) {
                volumes.add(Wenku8Volume(volumeTitle, chapters.toList()))
                chapters = mutableListOf()
            }
        }

        catalogCell.findAll(html).forEach { match ->
            val kind = match.groupValues[1].lowercase(Locale.ROOT)
            val content = match.groupValues[2]
            if (kind == "vcss") {
                flush()
                volumeTitle = clean(stripTags(content)).ifBlank { "正文" }
            } else {
                anchor.find(content)?.let { link ->
                    parseChapter(link.groupValues[1], link.groupValues[2], baseUrl)?.let {
                        chapters.add(it)
                    }
                }
            }
        }
        flush()

        if (volumes.isNotEmpty()) return volumes

        // 页面结构变化时，退回到同一本书目录下的数字章节链接，仍不读取正文。
        val baseDir = baseUrl.substringBeforeLast('/') + "/"
        val fallback = mutableListOf<Wenku8Chapter>()
        anchor.findAll(html).forEach { link ->
            val chapter = parseChapter(link.groupValues[1], link.groupValues[2], baseUrl)
            if (chapter != null && chapter.url.startsWith(baseDir)) {
                fallback.add(chapter)
            }
        }
        return if (fallback.isEmpty()) {
            emptyList()
        } else {
            listOf(Wenku8Volume("目录", fallback.distinctBy { it.url }))
        }
    }

    /**
     * 解析公开章节页的正文。
     *
     * - 只读取 `id="content"` 的正文容器；
     * - 去掉脚本、样式、广告/noscript/iframe 与导航链接，保留 `<br>` 和段落换行；
     * - 解码 HTML 实体；
     * - 页面没有正文容器、正文为空或命中登录/验证码/章节不存在等错误提示时返回 null。
     */
    fun parseChapterContent(
        html: String,
        sourceUrl: String = ""
    ): Wenku8ChapterContent? {
        val sanitized = stripNonContentBlocks(html)
        val contentHtml = extractContentDiv(sanitized) ?: return null
        val paragraphs = readableLines(contentHtml)
        if (paragraphs.isEmpty()) return null
        val joined = paragraphs.joinToString("\n")
        // 只在短文本里识别错误提示，避免正文出现"验证码"等词时被误判成错误页。
        if (joined.length <= ERROR_TEXT_MAX_LENGTH &&
            chapterErrorMarkers.any { joined.contains(it) }
        ) {
            return null
        }
        return Wenku8ChapterContent(
            title = parseChapterTitle(sanitized),
            paragraphs = paragraphs,
            sourceUrl = sourceUrl
        )
    }

    private fun parseChapter(rawHref: String, rawTitle: String, baseUrl: String): Wenku8Chapter? {
        val href = decodeEntities(rawHref).trim()
        if (chapterHref.find(href) == null) return null
        val url = Wenku8Urls.absoluteUrl(baseUrl, href) ?: return null
        val title = clean(stripTags(rawTitle))
        if (title.isBlank()) return null
        return Wenku8Chapter(title = title, url = url)
    }

    private fun stripNonContentBlocks(html: String): String {
        var result = htmlComment.replace(html, "")
        result = scriptBlock.replace(result, "\n")
        result = styleBlock.replace(result, "\n")
        result = noscriptBlock.replace(result, "\n")
        result = insBlock.replace(result, "\n")
        result = iframeBlock.replace(result, "\n")
        result = adBlock.replace(result, "\n")
        result = anchorTag.replace(result) { match ->
            val label = clean(stripTags(match.groupValues[1]))
            if (label.isEmpty() || navLine.matches(label)) "" else match.value
        }
        return result
    }

    private fun extractContentDiv(html: String): String? {
        val open = contentDivStart.find(html) ?: return null
        val contentStart = open.range.last + 1
        var depth = 1
        var searchFrom = contentStart
        while (depth > 0) {
            val tag = divTag.find(html, searchFrom) ?: return null
            if (tag.value.startsWith("</")) {
                depth--
                if (depth == 0) return html.substring(contentStart, tag.range.first)
            } else {
                depth++
            }
            searchFrom = tag.range.last + 1
        }
        return null
    }

    private fun readableLines(html: String): List<String> {
        val withBreaks = html
            .replace(lineBreak, "\n")
            .replace(paragraphEnd, "\n")
        return stripTags(withBreaks)
            .split('\n')
            .map { clean(it) }
            .filter { it.isNotEmpty() && !navLine.matches(it) }
    }

    private fun parseChapterTitle(html: String): String {
        val heading = chapterHeadingTag.find(html)
            ?.groupValues?.get(1)
            ?.let { clean(stripTags(it)) }
            .orEmpty()
        if (heading.isNotBlank()) return heading
        val titleDiv = chapterTitleDiv.find(html)
            ?.groupValues?.get(1)
            ?.let { clean(stripTags(it)) }
            .orEmpty()
        if (titleDiv.isNotBlank()) return titleDiv
        val pageTitle = titleTag.find(html)
            ?.groupValues?.get(1)
            ?.let { clean(stripTags(it)) }
            .orEmpty()
        if (pageTitle.isBlank()) return ""
        var title = pageTitle
        listOf("_", " - ", " – ", " — ", " | ").forEach { separator ->
            title = title.substringBefore(separator)
        }
        title = title.removeSuffix(" 轻小说文库").trim()
        return title.takeUnless { it == "轻小说文库" }.orEmpty()
    }

    private fun parseBookTitle(html: String): String {
        val raw = titleTag.find(html)?.groupValues?.get(1)?.let(::clean) ?: ""
        if (raw.isNotBlank()) {
            var title = raw
            listOf(" - ", " – ", " — ", " | ").forEach { separator ->
                title = title.substringBefore(separator)
            }
            title = title.removeSuffix(" 轻小说文库").trim()
            if (title.isNotBlank() && title != "轻小说文库") return title
        }

        val content = contentTitleTag.find(html)?.groupValues?.get(1)?.let(::clean).orEmpty()
        return content.takeUnless { it.contains("轻小说文库") } ?: ""
    }

    private fun afterLabel(cell: String, label: String): String? {
        val value = cell.trim()
        if (!value.startsWith(label)) return null
        return value.substring(label.length)
            .trimStart('：', ':', ' ', '\u3000')
            .trim()
    }

    private fun textFromHtml(html: String): String {
        val withBreaks = html
            .replace(lineBreak, "\n")
            .replace(paragraphEnd, "\n")
        val plain = stripTags(withBreaks)
        return plain
            .split('\n')
            .map { clean(it) }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .trim()
    }

    private fun stripTags(value: String): String = anyTag.replace(value, " ")

    private fun clean(value: String): String {
        return decodeEntities(value).replace(whitespace, " ").trim()
    }

    private fun decodeEntities(value: String): String {
        var decoded = numericEntity.replace(value) { match ->
            val hex = match.groupValues[1].isNotEmpty()
            val code = match.groupValues[2].toIntOrNull(if (hex) 16 else 10)
            if (code != null && code in 1..0x10FFFF) {
                String(Character.toChars(code))
            } else {
                match.value
            }
        }
        decoded = decoded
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
        return decoded
    }
}
