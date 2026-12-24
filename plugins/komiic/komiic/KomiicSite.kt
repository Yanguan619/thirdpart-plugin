package com.dsh.vbz.plugin.komiic

import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.SourceWebEntryPolicy
import java.net.URI
import java.net.URLEncoder
import java.util.Locale

object KomiicSite {
    const val SOURCE_ID = "komiic"
    const val SOURCE_NAME = "Komiic"
    const val BASE_URL = "https://komiic.cc"
    const val QUERY_URL = "$BASE_URL/api/query"
    const val HOME_URL = "$BASE_URL/"
    const val MAX_QUERY_LENGTH = 80
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    val COVER_HEADERS = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to HOME_URL
    )

    private const val COVER_HOST = "public.komiic.com"
    private const val COVER_MIRROR_HOST = "public.komiic.cc"
    private val numericId = Regex("^[0-9]{1,12}$")
    private val uuid = Regex(
        "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
        RegexOption.IGNORE_CASE
    )

    fun normalizeQuery(raw: String): String =
        raw.trim()
            .replace(Regex("\\s+"), " ")
            .take(MAX_QUERY_LENGTH)

    fun normalizeWorkId(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && numericId.matches(it) }

    fun normalizeChapterId(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && numericId.matches(it) }

    fun isAllowedMetadataUrl(raw: String?): Boolean {
        val uri = parseHttpsUrl(raw) ?: return false
        return uri.host.equals("komiic.cc", ignoreCase = true)
    }

    fun isAllowedCoverUrl(raw: String?): Boolean {
        val uri = parseHttpsUrl(raw) ?: return false
        return uri.host.equals(COVER_HOST, ignoreCase = true) ||
            uri.host.equals(COVER_MIRROR_HOST, ignoreCase = true)
    }

    fun normalizeCoverUrl(raw: String?): String? {
        val uri = parseHttpsUrl(raw) ?: return null
        val host = uri.host.lowercase(Locale.ROOT)
        if (host != COVER_HOST && host != COVER_MIRROR_HOST) return null
        return runCatching {
            URI(
                "https",
                null,
                COVER_MIRROR_HOST,
                -1,
                uri.path,
                uri.query,
                uri.fragment
            ).toString()
        }.getOrNull()
    }

    fun isAllowedImageUrl(raw: String?): Boolean {
        val uri = parseHttpsUrl(raw) ?: return false
        if (!uri.host.equals("komiic.cc", ignoreCase = true)) return false
        if (uri.rawQuery != null || uri.rawFragment != null) return false
        return imageKid(uri) != null
    }

    fun normalizeImageUrl(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() && isAllowedImageUrl(it) }

    fun imageKid(rawUrl: String?): String? {
        val uri = parseHttpsUrl(rawUrl) ?: return null
        return imageKid(uri)
    }

    private fun imageKid(uri: URI): String? {
        val path = uri.rawPath.orEmpty()
        val prefix = "/api/image/"
        if (!path.startsWith(prefix, ignoreCase = true)) return null
        val value = path.removePrefix(prefix)
        return value.takeIf(uuid::matches)?.lowercase(Locale.ROOT)
    }

    fun searchUrl(query: String): String {
        val keyword = normalizeQuery(query)
        if (keyword.isEmpty()) return HOME_URL
        return "$BASE_URL/search/${encodePathSegment(keyword)}"
    }

    fun workUrl(workId: String): String = "$BASE_URL/comic/$workId"

    fun chapterUrl(workId: String, chapterId: String): String =
        "$BASE_URL/comic/$workId/chapter/$chapterId/page/1"

    fun webEntry(url: String): SourceWebEntry? {
        val entry = SourceWebEntry(
            url = url,
            allowedHosts = setOf("komiic.cc"),
            label = "Komiic 官方页面"
        )
        return entry.takeIf { SourceWebEntryPolicy.isAllowedUrl(entry, url) }
    }

    private fun encodePathSegment(value: String): String =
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
