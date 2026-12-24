package com.dsh.vbz.plugin.ddys

import com.dsh.vbz.plugins.DdysSite
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.URI
import java.util.Locale

/**
 * 低调影视（ddys.app）REST/HTML 解析器。
 *
 * 只解析官方页面/官方 REST 返回的公开字段：标题、封面、简介、选集链接、
 * `m3u8`/`mp4` 直链和 iframe 地址；不解析登录/付费门禁内容、不解 DRM、
 * 不执行页面 JS。所有 URL 输出前经过 [DdysUrls] 过滤。
 */
object DdysParser {
    private val DOTALL_IC = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    private val IC = setOf(RegexOption.IGNORE_CASE)
    private val JSON = Json { ignoreUnknownKeys = true; isLenient = true }

    private val META_REGEX = Regex("""<meta\b[^>]*>""", IC)
    private val ANCHOR_REGEX = Regex("""<a\b([^>]*)>(.*?)</a>""", DOTALL_IC)
    private val IFRAME_REGEX = Regex("""<iframe\b[^>]*>""", IC)
    private val TITLE_REGEX = Regex("""<title[^>]*>(.*?)</title>""", DOTALL_IC)
    private val H1_REGEX = Regex("""<h1[^>]*>(.*?)</h1>""", DOTALL_IC)
    private val ABSOLUTE_MEDIA_REGEX =
        Regex("""(?:https?:)?//[^\s"'<>\\]+""", IC)
    private val RELATIVE_MEDIA_REGEX =
        Regex("""["'(]([^"'\s<>]+\.(?:m3u8|mp4)(?:\?[^"'\s<>]*)?)""", IC)
    private val PASSWORD_INPUT_REGEX =
        Regex("""<input\b[^>]*\btype\s*=\s*["']password["']""", IC)
    private val EPISODE_HREF_REGEX = Regex("""/(?:ep(?:isode)?[-_/]?\d+|play(?:er)?[-_/]?\d+)""", IC)
    private val EPISODE_TEXT_REGEX =
        Regex("""(第\s*[0-9一二三四五六七八九十百]+\s*[集话期]|EP?\s*\d+|全集|正片)""", IC)
    private val LOCKED_ANCHOR_CLASS_REGEX =
        Regex("""\b(lock|locked|pay|paid|vip|member|premium|buy|purchase)\b""", IC)
    private val LOCKED_ANCHOR_TEXT = listOf(
        "VIP", "会员", "付费", "购买", "需登录", "登录后", "解锁", "金币", "点播券"
    )
    private val LOCKED_PAGE_TEXT = listOf(
        "VIP专享", "会员专享", "付费观看", "仅限会员", "登录后观看", "登录后播放",
        "购买后观看", "需要登录后", "需付费", "付费解锁", "DRM"
    )
    private val GATE_TEXT_MARKERS = listOf(
        "访客密码", "访问密码", "请输入密码", "人机验证", "完成验证", "验证后查看",
        "验证后可见", "会员登录后", "登录后可见", "验证访问"
    )
    private val NAV_TEXT = setOf(
        "首页", "登录", "注册", "更多", "上一页", "下一页", "搜索", "评论", "阅读全文",
        "继续阅读", "查看全部", "归档", "分类", "标签", "返回顶部"
    )
    private val EXCLUDED_LINK_PARTS = listOf(
        "/wp-json/", "/wp-login", "/wp-content/", "/wp-admin/", "/feed", "/robots.txt",
        "/category/", "/tag/", "/author/", "/page/", "/comments/"
    )
    private val NAMED_ENTITIES = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'",
        "nbsp" to " ", "hellip" to "…", "mdash" to "—", "ndash" to "–",
        "ldquo" to "“", "rdquo" to "”", "lsquo" to "‘", "rsquo" to "’", "middot" to "·"
    )

    fun parseRestSearch(json: String): List<DdysSearchResult> {
        val root = parseJson(json)
        val items = root as? JsonArray ?: throw DdysParseException("官方搜索返回不是列表")
        return items.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val id = obj["id"]?.primitiveText()?.trim()?.takeIf { it.isNotEmpty() }
            val title = (obj["title"]?.renderedText() ?: obj["title"]?.primitiveText())
                ?.let(::stripHtml)
                ?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val rawUrl = obj["url"]?.primitiveText()?.trim()?.let {
                DdysUrls.resolve(DdysSite.HOME_URL, it)
            }
            val url = if (rawUrl != null) {
                rawUrl.takeIf { DdysUrls.isOfficial(it) } ?: return@mapNotNull null
            } else {
                id?.let { DdysSite.postUrl(it) } ?: return@mapNotNull null
            }
            val subtitle = obj["subtype"]?.primitiveText()?.takeIf { it.isNotBlank() }
                ?: obj["type"]?.primitiveText()?.takeIf { it.isNotBlank() }
            DdysSearchResult(id = id, title = title, url = url, subtitle = subtitle)
        }.take(20)
    }

    fun parseRestPost(json: String, fallbackUrl: String? = null): DdysRestPost {
        val obj = parseJson(json) as? JsonObject
            ?: throw DdysParseException("官方详情返回格式不可识别")
        val title = (obj["title"]?.renderedText() ?: obj["title"]?.primitiveText())
            ?.let(::stripHtml)
            ?.takeIf { it.isNotBlank() }
            ?: throw DdysParseException("官方详情缺少标题")
        val contentHtml = obj["content"]?.renderedText().orEmpty()
        val excerpt = (obj["excerpt"]?.renderedText())
            ?.let { stripHtml(it) }
            ?.takeIf { it.isNotBlank() }
        val yoast = (obj["yoast_head_json"] as? JsonObject)
            ?.get("description")
            ?.primitiveText()
            ?.takeIf { it.isNotBlank() }
        val cover = featuredMediaUrl(obj)
        val link = obj["link"]?.primitiveText()?.trim()?.let {
            DdysUrls.resolve(DdysSite.HOME_URL, it)
        }?.takeIf { DdysUrls.isOfficial(it) } ?: fallbackUrl?.takeIf { DdysUrls.isOfficial(it) }
        return DdysRestPost(
            title = title,
            cover = cover,
            description = yoast ?: excerpt,
            contentHtml = contentHtml,
            link = link
        )
    }

    fun parseHtmlSearch(html: String, baseUrl: String): List<DdysSearchResult> {
        val results = LinkedHashMap<String, DdysSearchResult>()
        fun addCandidate(rawHref: String?, rawTitle: String) {
            val href = rawHref?.trim().orEmpty()
            if (href.isEmpty()) return
            val resolved = DdysUrls.resolve(baseUrl, href) ?: return
            if (!DdysUrls.isOfficial(resolved)) return
            if (isExcludedSearchLink(resolved)) return
            val title = stripHtml(rawTitle).takeIf { it.isNotBlank() } ?: return
            if (title in NAV_TEXT || title.length < 2 || title.length > 120) return
            if (results.containsKey(resolved)) return
            results[resolved] = DdysSearchResult(
                id = DdysUrls.idFromUrl(resolved),
                title = title,
                url = resolved
            )
        }

        val articleRegex = Regex("""<article\b[^>]*>.*?</article>""", DOTALL_IC)
        articleRegex.findAll(html).forEach { article ->
            val block = article.value
            val heading = Regex("""<h[1-6]\b[^>]*>.*?</h[1-6]>""", DOTALL_IC).find(block)
            val firstAnchor = ANCHOR_REGEX.find(heading?.value ?: block)
            if (firstAnchor != null) {
                val attrs = firstAnchor.groupValues[1]
                val title = anchorText(firstAnchor)
                if (title.isNotBlank()) addCandidate(parseAttr(attrs, "href"), title)
            }
        }
        Regex("""<h[1-6]\b[^>]*>.*?</h[1-6]>""", DOTALL_IC).findAll(html).forEach { heading ->
            val anchor = ANCHOR_REGEX.find(heading.value) ?: return@forEach
            val href = parseAttr(anchor.groupValues[1], "href")
            val title = anchorText(anchor)
            if (title.isNotBlank()) addCandidate(href, title)
        }
        if (results.size < 20) {
            ANCHOR_REGEX.findAll(html).forEach { anchor ->
                if (results.size >= 20) return@forEach
                val href = parseAttr(anchor.groupValues[1], "href")
                val title = anchorText(anchor)
                if (title.isNotBlank()) addCandidate(href, title)
            }
        }
        return results.values.take(20).toList()
    }

    fun parseHtmlDetail(html: String, baseUrl: String): DdysHtmlDetail {
        val title = metaContent(html, "og:title")
            ?: metaContent(html, "twitter:title")
            ?: H1_REGEX.find(html)?.groupValues?.get(1)?.let(::stripHtml)
            ?: TITLE_REGEX.find(html)?.groupValues?.get(1)?.let(::stripHtml)
            ?: ""
        val coverRaw = metaContent(html, "og:image")
            ?: metaContent(html, "twitter:image")
            ?: metaContent(html, "image")
        val cover = coverRaw?.let { DdysUrls.resolve(baseUrl, it) }
            ?.takeIf { DdysUrls.isHttpOrHttps(it) }
        val description = metaContent(html, "og:description")
            ?: metaContent(html, "description")
        val episodes = parseEpisodesFromHtml(html, baseUrl)
        return DdysHtmlDetail(
            title = title.trim(),
            cover = cover,
            description = description?.takeIf { it.isNotBlank() },
            episodes = episodes.episodes,
            mediaUrls = episodes.mediaUrls,
            iframes = episodes.iframes,
            locked = episodes.locked
        )
    }

    /**
     * 从页面/文章内容 HTML 提取选集链接、直链与 iframe。
     * 选集页链接只接受官方 `ddys.app` 页面；直链与 iframe 只接受 http/https。
     */
    fun parseEpisodesFromHtml(html: String, baseUrl: String): DdysHtmlEpisodes {
        val episodes = LinkedHashMap<String, DdysEpisode>()
        val pageLocked = LOCKED_PAGE_TEXT.any { stripHtml(html).contains(it, ignoreCase = true) }
        ANCHOR_REGEX.findAll(html).forEach { match ->
            val attrs = match.groupValues[1]
            val hrefRaw = parseAttr(attrs, "href") ?: return@forEach
            val resolved = DdysUrls.resolve(baseUrl, hrefRaw) ?: return@forEach
            val text = anchorText(match)
            val isMedia = DdysUrls.isDirectMedia(resolved)
            val looksLikeEpisode = looksLikeEpisodeHref(resolved) || EPISODE_TEXT_REGEX.containsMatchIn(text)
            if (!isMedia && !looksLikeEpisode) return@forEach
            if (!isMedia && !DdysUrls.isOfficial(resolved)) return@forEach
            val locked = isLockedAnchor(attrs, text) || pageLocked
            val title = text.takeIf { it.isNotBlank() } ?: defaultEpisodeTitle(resolved)
            val pageUrl = if (isMedia) baseUrl else resolved
            val mediaUrl = if (isMedia) resolved else null
            val key = mediaUrl ?: pageUrl ?: return@forEach
            episodes.putIfAbsent(
                key,
                DdysEpisode(
                    title = title,
                    pageUrl = pageUrl,
                    mediaUrl = mediaUrl,
                    locked = locked,
                    note = if (locked) LOCKED_NOTE else null
                )
            )
        }
        val mediaUrls = parseDirectMediaUrls(html, baseUrl)
        // 页面里直接出现的播放地址也归一成选集，确保原生播放器可以进入。
        mediaUrls.forEachIndexed { index, mediaUrl ->
            if (episodes.values.none { it.mediaUrl == mediaUrl }) {
                episodes.putIfAbsent(
                    mediaUrl,
                    DdysEpisode(
                        title = if (mediaUrls.size == 1) "播放" else "播放地址 ${index + 1}",
                        pageUrl = baseUrl,
                        mediaUrl = mediaUrl,
                        locked = pageLocked,
                        note = if (pageLocked) LOCKED_NOTE else null
                    )
                )
            }
        }
        return DdysHtmlEpisodes(
            episodes = episodes.values.toList(),
            mediaUrls = mediaUrls,
            iframes = parseIframes(html, baseUrl),
            locked = pageLocked
        )
    }

    /** 提取页面中 http/https 的 `m3u8`/`mp4` 直链（支持 JSON 转义 `\/` 和相对路径）。 */
    fun parseDirectMediaUrls(html: String, baseUrl: String): List<String> {
        val normalized = decodeEntities(
            html.replace("\\/", "/")
                .replace(Regex("""\\u0026""", RegexOption.IGNORE_CASE), "&")
        )
        val found = LinkedHashSet<String>()
        fun add(raw: String) {
            val cleaned = raw.trim().trimEnd(',', ';', ')', ']', '}', '"', '\'')
            val resolved = DdysUrls.resolve(baseUrl, cleaned) ?: return
            if (DdysUrls.isDirectMedia(resolved)) found.add(resolved)
        }
        ABSOLUTE_MEDIA_REGEX.findAll(normalized).forEach { add(it.value) }
        RELATIVE_MEDIA_REGEX.findAll(normalized).forEach { add(it.groupValues[1]) }
        return found.toList()
    }

    /** 提取 http/https 的 iframe 地址；javascript/file/intent/data 等一律忽略。 */
    fun parseIframes(html: String, baseUrl: String): List<String> {
        val found = LinkedHashSet<String>()
        IFRAME_REGEX.findAll(html).forEach { match ->
            val tag = match.value
            val src = parseAttr(tag, "src") ?: parseAttr(tag, "data-src")
                ?: parseAttr(tag, "data-lazy-src") ?: return@forEach
            val resolved = DdysUrls.resolve(baseUrl, src) ?: return@forEach
            if (DdysUrls.isAllowedIframe(resolved)) found.add(resolved)
        }
        return found.toList()
    }

    /**
     * 是否为访客密码 + 人机验证 + 登录门禁页（只做语义识别，不提交/不绕过验证）。
     */
    fun isGatePage(html: String): Boolean {
        val text = stripHtml(html)
        if (GATE_TEXT_MARKERS.any { text.contains(it, ignoreCase = true) }) return true
        val hasPasswordInput = PASSWORD_INPUT_REGEX.containsMatchIn(html)
        if (hasPasswordInput && text.contains("密码") &&
            (text.contains("验证") || text.contains("访问") || text.contains("登录"))
        ) {
            return true
        }
        val hasCapChallenge = Regex(
            """(@cap\.js|cap-widget|data-cap-|cdn\.jsdelivr\.net/npm/@cap|hcaptcha\.com|challenges\.cloudflare\.com)""",
            IC
        ).containsMatchIn(html)
        return hasCapChallenge &&
            (text.contains("验证") || text.contains("登录") || hasPasswordInput)
    }

    // ---- helpers ----

    private fun parseJson(json: String): JsonElement =
        runCatching { JSON.parseToJsonElement(json.trim()) }.getOrElse {
            throw DdysParseException("官方返回不是有效 JSON", it)
        }

    private fun JsonElement.primitiveText(): String? = (this as? JsonPrimitive)?.contentOrNull

    private fun JsonElement.renderedText(): String? = when (this) {
        is JsonPrimitive -> contentOrNull
        is JsonObject -> this["rendered"]?.primitiveText()
        else -> null
    }

    private fun featuredMediaUrl(obj: JsonObject): String? {
        val embedded = obj["_embedded"] as? JsonObject
        val media = (embedded?.get("wp:featuredmedia") as? JsonArray)
            ?.firstOrNull() as? JsonObject
        val detailSizes = media?.get("media_details") as? JsonObject
        val full = (detailSizes?.get("sizes") as? JsonObject)?.get("full") as? JsonObject
        val raw = media?.get("source_url")?.primitiveText()
            ?: full?.get("source_url")?.primitiveText()
            ?: obj["jetpack_featured_media_url"]?.primitiveText()
        return raw?.trim()?.let { DdysUrls.resolve(DdysSite.HOME_URL, it) }
            ?.takeIf { DdysUrls.isHttpOrHttps(it) }
    }

    private fun metaContent(html: String, key: String): String? {
        META_REGEX.findAll(html).forEach { match ->
            val tag = match.value
            val name = parseAttr(tag, "property") ?: parseAttr(tag, "name") ?: return@forEach
            if (name.equals(key, ignoreCase = true)) {
                return parseAttr(tag, "content")?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
        return null
    }

    private fun anchorText(match: MatchResult): String {
        val inner = match.groupValues[2]
        val text = stripHtml(inner)
        if (text.isNotBlank()) return text
        return Regex("""<img\b[^>]*>""", IC).find(inner)?.value
            ?.let { parseAttr(it, "alt") }
            ?.let(::stripHtml)
            .orEmpty()
    }

    private fun parseAttr(tag: String, name: String): String? {
        val regex = Regex(
            """\b${Regex.escape(name)}\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'=<>`]+))""",
            IC
        )
        val match = regex.find(tag) ?: return null
        val value = match.groups[1]?.value
            ?: match.groups[2]?.value
            ?: match.groups[3]?.value
            ?: return null
        return decodeEntities(value).trim()
    }

    private fun stripHtml(raw: String): String {
        val withoutBlocks = raw
            .replace(Regex("""<(script|style)\b[^>]*>.*?</\1>""", DOTALL_IC), " ")
            .replace(Regex("""<[^>]+>"""), " ")
        return decodeEntities(withoutBlocks)
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun decodeEntities(raw: String): String {
        return Regex("""&(#x[0-9a-fA-F]+|#\d+|[a-zA-Z][a-zA-Z0-9]+);""").replace(raw) { match ->
            val entity = match.groupValues[1]
            when {
                entity.startsWith("#x", ignoreCase = true) -> entity.drop(2).toIntOrNull(16)
                    ?.takeIf { Character.isValidCodePoint(it) }
                    ?.let { String(Character.toChars(it)) } ?: match.value
                entity.startsWith("#") -> entity.drop(1).toIntOrNull()
                    ?.takeIf { Character.isValidCodePoint(it) }
                    ?.let { String(Character.toChars(it)) } ?: match.value
                else -> NAMED_ENTITIES[entity.lowercase(Locale.ROOT)] ?: match.value
            }
        }
    }

    private fun isExcludedSearchLink(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        if (EXCLUDED_LINK_PARTS.any { lower.contains(it) }) return true
        val uri = runCatching { URI(url) }.getOrNull() ?: return true
        val query = uri.query.orEmpty()
        if (query.isEmpty()) return false
        return query.split('&').any { pair ->
            val key = pair.substringBefore('=').lowercase(Locale.ROOT)
            key == "s" || key == "paged"
        }
    }

    private fun looksLikeEpisodeHref(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val queryNames = uri.query.orEmpty().split('&')
            .map { it.substringBefore('=').lowercase(Locale.ROOT) }
        if ("ep" in queryNames || "episode" in queryNames) return true
        return EPISODE_HREF_REGEX.containsMatchIn(uri.path.orEmpty())
    }

    private fun isLockedAnchor(attrs: String, text: String): Boolean {
        val classes = parseAttr("a $attrs", "class").orEmpty()
        if (LOCKED_ANCHOR_CLASS_REGEX.containsMatchIn(classes)) return true
        return LOCKED_ANCHOR_TEXT.any { text.contains(it, ignoreCase = true) }
    }

    private fun defaultEpisodeTitle(url: String): String {
        val uri = runCatching { URI(url) }.getOrNull()
        val ep = uri?.query.orEmpty().split('&').firstOrNull {
            it.substringBefore('=').equals("ep", ignoreCase = true)
        }?.substringAfter('=', missingDelimiterValue = "")
        return ep?.takeIf { it.isNotBlank() }?.let { "第${it}集" } ?: "播放"
    }

    private const val LOCKED_NOTE = "该集可能需登录/会员，请在应用内官网查看。"
}
