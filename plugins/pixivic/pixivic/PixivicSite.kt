package com.dsh.vbz.plugin.pixivic

import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.SourceWebEntryPolicy
import java.net.URI
import java.net.URLEncoder
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale

/**
 * 虾萌 ShareMoe（m.pixivic.com）站点常量与边界规则。
 *
 * 只放行站点生产前端 `window.__SHAREMOE_CONFIG__` 声明的官方接口域与图片前缀：
 * - 接口：`https://pix.ipv4.host`；
 * - 图片：`https://o.edcms.pw`（官方前端把 i.pximg.net / s.pximg.net / i.pixiv.re
 *   改写为 imagePrefix，本插件按其同一规则规范化）；
 * - 官方网页入口：`https://m.pixivic.com`。
 *
 * 所有匿名请求均不携带 Cookie、登录态或 token；搜索、单作品详情接口与受限内容
 * 需要登录，留在应用内官方 WebView。
 */
object PixivicSite {
    const val SOURCE_ID = "pixivic"
    const val SOURCE_NAME = "虾萌 ShareMoe"
    const val API_BASE = "https://pix.ipv4.host"
    const val IMAGE_PROXY_BASE = "https://o.edcms.pw"
    const val SITE_BASE = "https://m.pixivic.com"
    const val HOME_URL = "$SITE_BASE/"
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    const val MAX_QUERY_LENGTH = 80
    const val MAX_TITLE_LENGTH = 120
    const val MAX_CAPTION_LENGTH = 800
    const val MAX_TAG_LENGTH = 32
    const val MAX_TAGS = 10
    const val MAX_SANITY_LEVEL = 6
    const val PAGE_SIZE = 20
    const val MAX_PAGE = 200
    const val MAX_DAYS_BACK = 7
    const val MAX_SPOTLIGHTS = 8
    const val CHAPTER_ID = "pages"

    val COVER_HEADERS = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to HOME_URL,
        "Accept" to "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"
    )

    private const val API_HOST = "pix.ipv4.host"
    private const val IMAGE_PROXY_HOST = "o.edcms.pw"
    private const val SITE_HOST = "m.pixivic.com"
    private val PIXIV_IMAGE_HOSTS = setOf("i.pximg.net", "s.pximg.net", "i.pixiv.re")
    private val RANK_MODES = setOf("day", "week", "month", "male", "female")
    private val WALLPAPER_TYPES = setOf("desktop", "mobile")
    private val DATE_PATTERN = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val DIGITS_PATTERN = Regex("^[0-9]{1,20}$")
    private val PAGE_PATTERN = Regex("^[1-9][0-9]{0,2}$")
    private val RANK_CURSOR_PATTERN = Regex("^(\\d{4}-\\d{2}-\\d{2}):([1-9][0-9]{0,2})$")
    private val HTML_TAG_PATTERN = Regex("<[^>]*>")
    private val ENTITY_PATTERN = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);")

    val SHANGHAI_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

    fun normalizeIllustId(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || !DIGITS_PATTERN.matches(value)) return null
        if (value.toLongOrNull()?.let { it > 0L } != true) return null
        return value.trimStart('0').takeIf { it.isNotEmpty() }
    }

    fun normalizeSpotlightId(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (!DIGITS_PATTERN.matches(value)) return null
        if (value.toLongOrNull()?.let { it > 0L } != true) return null
        return value.trimStart('0').takeIf { it.isNotEmpty() }
    }

    fun normalizeRankMode(raw: String?): String? =
        raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it in RANK_MODES }

    fun normalizeWallpaperType(raw: String?): String? =
        raw?.trim()?.lowercase(Locale.ROOT)?.takeIf { it in WALLPAPER_TYPES }

    fun normalizeQuery(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ").take(MAX_QUERY_LENGTH)

    fun parseDate(raw: String?): LocalDate? {
        val value = raw?.trim().orEmpty()
        if (!DATE_PATTERN.matches(value)) return null
        val date = runCatching { LocalDate.parse(value) }.getOrNull() ?: return null
        if (date.year !in 2000..2100) return null
        return date
    }

    private fun parsePageNumber(raw: String?): Int? {
        val value = raw?.trim().orEmpty()
        if (!PAGE_PATTERN.matches(value)) return null
        val page = value.toIntOrNull() ?: return null
        return page.takeIf { it in 1..MAX_PAGE }
    }

    fun encodeRankRemoteId(
        mode: String,
        date: LocalDate,
        page: Int,
        illustId: String
    ): String = "r:$mode:$date:$page:$illustId"

    fun encodeWallpaperRemoteId(type: String, page: Int, illustId: String): String =
        "w:$type:$page:$illustId"

    fun encodeSpotlightRemoteId(spotlightId: String, illustId: String): String =
        "s:$spotlightId:$illustId"

    fun canonicalRemoteId(remote: PixivicRemote): String = remote.cacheKey()

    fun parseRemoteId(raw: String?): PixivicRemote? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.length > 80) return null
        val parts = value.split(':')
        return when (parts.firstOrNull()) {
            "r" -> {
                if (parts.size != 5) return null
                val mode = normalizeRankMode(parts[1]) ?: return null
                val date = parseDate(parts[2]) ?: return null
                val page = parsePageNumber(parts[3]) ?: return null
                val illustId = normalizeIllustId(parts[4]) ?: return null
                PixivicRemote.Rank(mode, date, page, illustId)
            }
            "w" -> {
                if (parts.size != 4) return null
                val type = normalizeWallpaperType(parts[1]) ?: return null
                val page = parsePageNumber(parts[2]) ?: return null
                val illustId = normalizeIllustId(parts[3]) ?: return null
                PixivicRemote.Wallpaper(type, page, illustId)
            }
            "s" -> {
                if (parts.size != 3) return null
                val spotlightId = normalizeSpotlightId(parts[1]) ?: return null
                val illustId = normalizeIllustId(parts[2]) ?: return null
                PixivicRemote.Spotlight(spotlightId, illustId)
            }
            else -> null
        }
    }

    fun encodeRankCursor(date: LocalDate, page: Int): String = "$date:$page"

    fun parseRankCursor(raw: String?): PixivicRankCursor? {
        val match = RANK_CURSOR_PATTERN.matchEntire(raw?.trim().orEmpty()) ?: return null
        val date = parseDate(match.groupValues[1]) ?: return null
        val page = parsePageNumber(match.groupValues[2]) ?: return null
        return PixivicRankCursor(date, page)
    }

    fun encodePageCursor(page: Int): String = page.toString()

    fun parsePageCursor(raw: String?): Int? = parsePageNumber(raw)

    fun ranksUrl(date: LocalDate, mode: String, page: Int, pageSize: Int): String =
        "$API_BASE/ranks?date=$date&mode=$mode&page=$page&pageSize=$pageSize"

    fun wallpapersUrl(type: String, page: Int, pageSize: Int): String =
        "$API_BASE/pixiv/wallpapers/$type/artworks?page=$page&pageSize=$pageSize&skipViewed=false"

    fun spotlightsUrl(page: Int, pageSize: Int): String =
        "$API_BASE/spotlights?page=$page&pageSize=$pageSize"

    fun spotlightIllustrationsUrl(spotlightId: String): String =
        "$API_BASE/spotlights/$spotlightId/illustrations"

    fun searchUrl(query: String): String {
        val keyword = normalizeQuery(query)
        if (keyword.isEmpty()) return HOME_URL
        return "$SITE_BASE/search?q=${encodePathSegment(keyword)}"
    }

    fun workUrl(illustId: String): String = "$SITE_BASE/illust/$illustId"

    fun webEntry(url: String): SourceWebEntry? {
        val entry = SourceWebEntry(
            url = url,
            allowedHosts = setOf(SITE_HOST),
            label = "虾萌 ShareMoe 官方页面"
        )
        return entry.takeIf { SourceWebEntryPolicy.isAllowedUrl(entry, url) }
    }

    fun isAllowedApiUrl(raw: String?): Boolean {
        val uri = parseHttpsUrl(raw) ?: return false
        return uri.host.equals(API_HOST, ignoreCase = true)
    }

    fun isAllowedImageUrl(raw: String?): Boolean {
        val uri = parseHttpsUrl(raw) ?: return false
        return uri.host.equals(IMAGE_PROXY_HOST, ignoreCase = true)
    }

    /**
     * 按官方前端同一规则把 Pixiv 图片域改写为站点声明的 imagePrefix（o.edcms.pw），
     * 只接受官方图片前缀或三个 Pixiv 图片域；拒绝其它主机、UserInfo、非 HTTPS。
     */
    fun toImageProxyUrl(raw: String?): String? {
        val uri = parseHttpsUrl(raw) ?: return null
        val host = uri.host.lowercase(Locale.ROOT)
        if (host != IMAGE_PROXY_HOST && host !in PIXIV_IMAGE_HOSTS) return null
        val path = uri.rawPath.orEmpty()
        if (!path.startsWith("/") || path.length <= 1) return null
        if (path.contains("..")) return null
        val query = uri.rawQuery
        return buildString {
            append("https://")
            append(IMAGE_PROXY_HOST)
            append(path)
            if (query != null) {
                append('?')
                append(query)
            }
        }
    }

    fun normalizeImageUrl(raw: String?): String? =
        toImageProxyUrl(raw)?.takeIf { isAllowedImageUrl(it) }

    fun isPubliclyVisible(illust: PixivicIllust): Boolean {
        if (!illust.isWorkType) return false
        if (illust.xrestrict != 0) return false
        if (illust.sanityLevel !in 0..MAX_SANITY_LEVEL) return false
        return pageUrls(illust).isNotEmpty()
    }

    fun coverUrl(illust: PixivicIllust): String? =
        illust.imageUrls.asSequence().mapNotNull { image ->
            listOf(image.medium, image.squareMedium, image.large, image.original)
                .firstNotNullOfOrNull(::toImageProxyUrl)
        }.firstOrNull()

    /** 原生阅读页地址：优先使用官方 large（600x1200 webp），回退 medium/original/squareMedium。 */
    fun pageUrls(illust: PixivicIllust): List<String> =
        illust.imageUrls.mapNotNull { image ->
            listOf(image.large, image.medium, image.original, image.squareMedium)
                .firstNotNullOfOrNull(::toImageProxyUrl)
        }

    fun displayTags(illust: PixivicIllust): List<String> =
        illust.tags.asSequence()
            .map { tag -> tag.translatedName?.takeIf { it.isNotBlank() } ?: tag.name }
            .map(::cleanTag)
            .filter { it.isNotBlank() }
            .distinct()
            .take(MAX_TAGS)
            .toList()

    fun typeLabel(type: String): String? = when (type) {
        "illust" -> "插画"
        "manga" -> "漫画"
        else -> null
    }

    fun cleanTitle(raw: String?): String =
        stripHtmlAndDecode(raw).replace(Regex("\\s+"), " ").trim().take(MAX_TITLE_LENGTH)

    fun cleanTag(raw: String?): String =
        stripHtmlAndDecode(raw).replace(Regex("\\s+"), " ").trim().take(MAX_TAG_LENGTH)

    fun cleanCaption(raw: String?): String {
        val withBreaks = raw.orEmpty()
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</p\\s*>"), "\n")
        val decoded = decodeEntities(withBreaks.replace(HTML_TAG_PATTERN, ""))
        return decoded
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace(Regex("[\\t\\u000B\\f ]+"), " ")
            .replace(Regex(" *\\n *"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
            .take(MAX_CAPTION_LENGTH)
            .trimEnd()
    }

    fun spotlightName(spotlight: PixivicSpotlight): String {
        val base = spotlight.pureTitle?.takeIf { it.isNotBlank() } ?: spotlight.title
        val name = cleanTitle(base).removeSuffix("-").trim().take(48)
        return name.ifBlank { "专题 ${spotlight.id}" }
    }

    private fun stripHtmlAndDecode(raw: String?): String =
        decodeEntities(raw.orEmpty().replace(HTML_TAG_PATTERN, ""))

    private fun decodeEntities(text: String): String =
        ENTITY_PATTERN.replace(text) { match ->
            val body = match.groupValues[1]
            when (body) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "nbsp" -> " "
                else -> when {
                    body.startsWith("#x", ignoreCase = true) ->
                        decodeCodePoint(body.substring(2).toIntOrNull(16), match.value)
                    body.startsWith("#") ->
                        decodeCodePoint(body.substring(1).toIntOrNull(), match.value)
                    else -> match.value
                }
            }
        }

    private fun decodeCodePoint(codePoint: Int?, fallback: String): String {
        if (codePoint == null || codePoint !in 0x20..0x10FFFF) return fallback
        if (codePoint in 0xD800..0xDFFF) return fallback
        return String(Character.toChars(codePoint))
    }

    private fun encodePathSegment(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun parseHttpsUrl(raw: String?): URI? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.any { it.isWhitespace() || it.code < 0x20 }) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.isOpaque || uri.userInfo != null || uri.rawAuthority?.contains('@') == true) {
            return null
        }
        if (uri.port != -1 && uri.port != 443) return null
        if (uri.host.isNullOrBlank()) return null
        if (uri.rawFragment != null) return null
        return uri
    }
}
