package com.dsh.vbz.plugin.samanhua

import java.net.URI
import java.util.Locale

/**
 * 飒漫画官方地址、允许域名与输入规范化。
 *
 * 实名/协议边界：
 * - 元数据只请求 `http://www.samanhua.com`（https 当前握手失败，保持 http 不升级）；
 * - 章节图片只允许官方图源 `mhpic.isamanhua.com`、`mhpic.cnmanhua.com`（公开 H5 的
 *   `chapterImageList` 实际返回域，2026-12-20 实测匿名 200 image/webp）；
 * - 封面只允许官网公开海报域 `image.mhxk.com`（模板来自公开 H5 config）。
 */
object SaMangaSite {
    const val BASE_URL = "http://www.samanhua.com"
    const val HOME_URL = SaMangaWebPolicy.HOME_URL
    const val SEARCH_PATH = "/kuman-es/esSearch/webCartoonSearch"
    const val RECOMMEND_HOME_PATH = "/samh-recommend-api/top/v3/homepage"
    const val RECOMMEND_MORE_PATH = "/samh-recommend-api/top/v2/more"
    const val USER_AGENT = SaMangaWebPolicy.USER_AGENT

    /** 官网公开海报模板（来自 `/_nuxt/219c8ea.js` 的 `config.cartoon.poster.template.normal`）。 */
    const val COVER_TEMPLATE = "https://image.mhxk.com/mh/%s.jpg-300x400.jpg.webp"
    const val COVER_HOST = "image.mhxk.com"
    const val IMAGE_HOST_ISAMANHUA = "mhpic.isamanhua.com"
    const val IMAGE_HOST_CNMANHUA = "mhpic.cnmanhua.com"

    /** 元数据请求允许的官方主机（只接受这两个精确主机，避免相似后缀/userinfo）。 */
    val METADATA_HOSTS = setOf("www.samanhua.com", "samanhua.com")

    /** 公开图片 CDN（来自 chapterImageList.base 实测）。 */
    val IMAGE_HOSTS = setOf(IMAGE_HOST_ISAMANHUA, IMAGE_HOST_CNMANHUA)

    /** 封面 CDN。 */
    val COVER_HOSTS = setOf(COVER_HOST)

    /** 首页推荐接口中需要进一步展开的固定栏目 id（2026-12-20 实测）。 */
    val MORE_SECTION_IDS = listOf("1", "4", "30")

    const val MAX_COVER_ID_LENGTH = 12
    const val MAX_QUERY_LENGTH = 60

    fun detailUrl(comicId: String): String = "$BASE_URL/cartoon/$comicId"

    fun chapterUrl(comicId: String, chapterId: String): String = "$BASE_URL/cartoon/$comicId/$chapterId"

    fun searchUrl(keyword: String, pageSize: Int, pageNum: Int): String {
        val encoded = java.net.URLEncoder.encode(keyword, "UTF-8").replace("+", "%20")
        return "$BASE_URL$SEARCH_PATH?keyWord=$encoded&pageSize=$pageSize&pageNum=$pageNum"
    }

    fun recommendHomeUrl(udid: String): String =
        "$BASE_URL$RECOMMEND_HOME_PATH?uid=77948219&gender=0&udid=$udid&platform=android&platformname=android"

    fun recommendMoreUrl(sectionId: String, pageNum: Int, pageSize: Int, udid: String): String =
        "$BASE_URL$RECOMMEND_MORE_PATH?uid=77948219&gender=0&udid=$udid&platform=android" +
            "&platformname=android&section_id=$sectionId&page_num=$pageNum&page_size=$pageSize"

    fun coverUrl(comicId: String?): String? {
        val id = normalizeComicId(comicId) ?: return null
        return String.format(Locale.ROOT, COVER_TEMPLATE, id)
    }

    fun normalizeComicId(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.length !in 1..MAX_COVER_ID_LENGTH) return null
        if (value.any { it !in '0'..'9' }) return null
        return value
    }

    /**
     * 章节 urlid 允许数字、字母、`.`, `_`, `-`（实测如 `15`、`1.5qjt`、`zuizhonghua`、
     * `di172hua-1585290880014`）；拒绝空值、路径分隔符、`..` 与过长值。
     */
    fun normalizeChapterId(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || value.length > 80) return null
        if (value == "." || value == ".." || value.contains("..")) return null
        val first = value.first()
        if (!(first in 'a'..'z' || first in 'A'..'Z' || first in '0'..'9')) return null
        if (value.any { !(it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '.' || it == '_' || it == '-') }) {
            return null
        }
        return value
    }

    /** 是否允许作为元数据请求/重定向目标（精确官方主机、http/https、无 userinfo、默认端口）。 */
    fun isAllowedMetadataUrl(url: String?): Boolean {
        val uri = parseHttpUrl(url) ?: return false
        return uri.host?.lowercase(Locale.ROOT) in METADATA_HOSTS
    }

    /** 是否允许作为章节图片请求地址（官方图源、http/https、无 userinfo、默认端口）。 */
    fun isAllowedImageUrl(url: String?): Boolean {
        val uri = parseHttpUrl(url) ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return host in IMAGE_HOSTS
    }

    /** 是否允许作为封面地址（官方海报域、https/http、无 userinfo、默认端口）。 */
    fun isAllowedCoverUrl(url: String?): Boolean {
        val uri = parseHttpUrl(url) ?: return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return host in COVER_HOSTS
    }

    fun hostOf(url: String?): String? = parseHttpUrl(url)?.host?.lowercase(Locale.ROOT)

    /** 去掉首尾空白并校验图片地址；不合法返回 null。不改写协议/主机。 */
    fun normalizeImageUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty() || !isAllowedImageUrl(value)) return null
        return value
    }

    private fun parseHttpUrl(raw: String?): URI? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.any { it.isWhitespace() }) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (uri.isOpaque) return null
        if (uri.userInfo != null) return null
        if (uri.port != -1 && uri.port != 80 && uri.port != 443) return null
        if (uri.host.isNullOrBlank()) return null
        return uri
    }
}

/** 搜索框输入规范化：支持关键词、数字作品 ID、官网作品链接（含章节链接）。 */
object SaMangaInput {
    private val DIGITS = Regex("^\\d{1,12}$")
    private val SITE_URL_ID = Regex(
        "(?:https?://)?(?:www\\.|m\\.)?samanhua\\.com/cartoon/(\\d{1,12})(?:/[A-Za-z0-9._-]{1,80})?",
        RegexOption.IGNORE_CASE
    )
    private val RELATIVE_ID = Regex("^/cartoon/(\\d{1,12})(?:/[A-Za-z0-9._-]{1,80})?/?$")

    fun normalizeQuery(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ").take(SaMangaSite.MAX_QUERY_LENGTH)

    /** 从关键词/数字 ID/官网链接中提取作品 ID；不是链接或 ID 时返回 null。 */
    fun extractComicId(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (DIGITS.matches(text)) return text
        RELATIVE_ID.find(text)?.groupValues?.get(1)?.let { return it }
        SITE_URL_ID.find(text)?.groupValues?.get(1)?.let { return it }
        return null
    }
}
