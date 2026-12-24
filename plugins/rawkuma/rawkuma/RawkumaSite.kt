package com.dsh.vbz.plugin.rawkuma

import com.dsh.vbz.source.api.SourceWebEntry
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

object RawkumaSite {
    const val SOURCE_ID = "rawkuma"
    const val SOURCE_NAME = "Rawkuma"
    const val BASE_URL = "https://rawkuma.net"
    const val IMAGE_CDN = "https://cdn.rawkuma.com"
    const val HOME_URL = "$BASE_URL/"
    const val LIBRARY_URL = "$BASE_URL/library/"
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
    const val SEARCH_NONCE_PATH = "/wp-admin/admin-ajax.php?type=search_form&action=get_nonce"
    const val ADVANCED_SEARCH_PATH = "/wp-admin/admin-ajax.php?action=advanced_search"
    const val MAX_QUERY_LENGTH = 80
    const val DETAIL_LOAD_TIMEOUT_MILLIS = 5_000L
    val COVER_HEADERS = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to "$BASE_URL/"
    )

    private val METADATA_HOSTS = setOf("rawkuma.net", "www.rawkuma.net")
    private val IMAGE_HOSTS = setOf("cdn.rawkuma.com")
    private val SLUG_PATTERN = Regex("^[a-z0-9]+(?:-[a-z0-9]+)*$")
    private val CHAPTER_ID_PATTERN = Regex("^chapter-[A-Za-z0-9]+(?:[._-][A-Za-z0-9]+)*$")

    fun detailUrl(slug: String): String = "$BASE_URL/manga/$slug/"

    fun chapterUrl(slug: String, chapterId: String): String =
        "$BASE_URL/manga/$slug/$chapterId/"

    fun librarySearchUrl(keyword: String): String =
        "$LIBRARY_URL?search_term=${encodeQuery(keyword)}"

    fun nonceUrl(): String = "$BASE_URL$SEARCH_NONCE_PATH"

    fun advancedSearchUrl(): String = "$BASE_URL$ADVANCED_SEARCH_PATH"

    fun normalizeQuery(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ").take(MAX_QUERY_LENGTH)

    fun normalizeSlug(raw: String?): String? {
        val value = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (value.isEmpty() || value.length > 160 || !SLUG_PATTERN.matches(value)) return null
        return value
    }

    fun normalizeChapterId(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.length > 160 || value.contains("..")) return null
        if (!CHAPTER_ID_PATTERN.matches(value)) return null
        return value
    }

    fun isAllowedMetadataUrl(raw: String?): Boolean {
        val uri = parseHttpsUrl(raw) ?: return false
        return uri.host?.lowercase(Locale.ROOT) in METADATA_HOSTS
    }

    fun isAllowedImageUrl(raw: String?): Boolean {
        val uri = parseHttpsUrl(raw) ?: return false
        return uri.host?.lowercase(Locale.ROOT) in IMAGE_HOSTS
    }

    fun isAllowedCoverUrl(raw: String?): Boolean =
        normalizeCoverUrl(raw) != null

    fun normalizeImageUrl(raw: String?): String? =
        normalizeAllowedUrl(raw, ::isAllowedImageUrl)

    fun normalizeCoverUrl(raw: String?): String? =
        normalizeAllowedUrl(raw, ::isAllowedMetadataUrl)

    fun webEntry(url: String): SourceWebEntry? {
        val entry = SourceWebEntry(
            url = url,
            allowedHosts = setOf("rawkuma.net"),
            label = "Rawkuma 官方页面"
        )
        return entry.takeIf {
            com.dsh.vbz.source.api.SourceWebEntryPolicy.isAllowedUrl(entry, url)
        }
    }

    private fun normalizeAllowedUrl(
        raw: String?,
        allowed: (String?) -> Boolean
    ): String? = raw?.trim()?.takeIf { it.isNotEmpty() && allowed(it) }

    private fun encodeQuery(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private fun parseHttpsUrl(raw: String?): URI? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.any { it.isWhitespace() }) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.isOpaque || uri.userInfo != null || uri.rawAuthority?.contains('@') == true) {
            return null
        }
        if (uri.port != -1 && uri.port != 443) return null
        if (uri.host.isNullOrBlank()) return null
        return uri
    }
}
