package com.dsh.vbz.plugin.shuqi

import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.SourceWebEntryPolicy
import java.net.URI
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Locale

/**
 * 书旗小说官方地址、公开 H5 接口参数与域名白名单。
 *
 * 这里只拼官方域名，不访问第三方镜像/聚合站，也不做任何登录态伪造：
 * - 原生接口来自书旗官方移动 H5（t.shuqi.com）自身使用的公开 JSON 端点；
 * - 网页兜底只允许 shuqi.com / shuqireader.com 及其子域；
 * - 匿名用户固定使用官方 H5 的游客 id 8000000（不读取、不生成、不保存 Cookie）。
 */
object ShuqiUrls {
    const val H5_ORIGIN = "https://t.shuqi.com"
    const val CONTENT_ORIGIN = "https://content.shuqireader.com"
    const val SEARCH_ORIGIN = "https://read.xiaoshuo1-sm.com"

    const val SEARCH_PATH = "/novel/i.php?do=is_search"
    const val BOOK_INFO_PATH = "/openapi/book/info"
    const val CHAPTER_LIST_PATH = "/openapi/book/chapterlist"

    /** 官方 H5 匿名游客 id；公开页面 `__INITIAL_STATE__` 中即为 8000000。 */
    const val ANONYMOUS_USER_ID = 8000000L

    /**
     * 书旗官方 H5 前端公开的请求签名常量（`__INITIAL_STATE__.apis.bscpubKey`）。
     * 仅用于公开书籍详情/目录接口的 `sign` 字段，不涉及账号、支付、设备池或私有 App 密钥。
     */
    const val PUBLIC_WEB_SIGN_KEY = "37e81a9d8f02596e1b895d07c171d5c9"

    /** 只允许在应用内 WebView 打开的书旗官方主域名（含其子域）。 */
    val WEB_ALLOWED_HOSTS: Set<String> = setOf("shuqi.com", "shuqireader.com")

    /** 原生只读请求允许访问的官方域名（含图片/正文 CDN 与官方搜索 API）。 */
    private val API_ALLOWED_HOSTS: Set<String> = setOf(
        "shuqi.com",
        "shuqireader.com",
        "11222.cn",
        "xiaoshuo1-sm.com"
    )

    private val CONTENT_ALLOWED_HOSTS: Set<String> = setOf("shuqireader.com", "11222.cn")

    private val IMAGE_ALLOWED_HOSTS: Set<String> = setOf("11222.cn", "shuqi.com", "shuqireader.com")

    fun homeUrl(): String = "$H5_ORIGIN/"

    fun searchPageUrl(query: String, page: Int = 1): String {
        val base = "$H5_ORIGIN/search?q=${encode(query.trim())}"
        return if (page > 1) "$base&page=$page" else base
    }

    fun coverPageUrl(id: Long): String = "$H5_ORIGIN/cover/$id"

    fun catalogPageUrl(id: Long): String = "$H5_ORIGIN/catalog/$id"

    /** 官方 H5 阅读页；锁定/付费/登录/验证码章节只在应用内 WebView 打开这里。 */
    fun readerPageUrl(bookId: Long, chapterId: Long? = null): String {
        val base = "$H5_ORIGIN/reader/$bookId"
        return if (chapterId != null && chapterId > 0) "$base?forceChapterId=$chapterId" else base
    }

    fun bookInfoUrl(): String = "$CONTENT_ORIGIN$BOOK_INFO_PATH"

    fun chapterListUrl(): String = "$CONTENT_ORIGIN$CHAPTER_LIST_PATH"

    /** 官方公开搜索接口（H5 原生页面使用同一端点）。 */
    fun searchApiUrl(
        query: String,
        timestamp: Long,
        page: Int = 1,
        size: Int = 20
    ): String {
        val params = listOf(
            "q" to query.trim(),
            "page" to page.coerceAtLeast(1).toString(),
            "size" to size.coerceIn(1, 30).toString(),
            "uid" to ANONYMOUS_USER_ID.toString(),
            "platform" to "3",
            "p" to "3",
            "filterMigu" to "1",
            "ver" to "",
            "timestamp" to timestamp.toString(),
            "sign" to md5(timestamp.toString())
        )
        return "$SEARCH_ORIGIN$SEARCH_PATH&${buildQuery(params)}"
    }

    /**
     * 官方目录接口。签名只覆盖 encryptKey 列出的 bookId、timestamp、user_id，
     * 顺序与官方 H5 的 _makeSignedParams 一致（键名排序后取值拼接，再拼公开 Web 常量）。
     */
    fun chapterListApiUrl(
        bookId: Long,
        timestamp: Long,
        userType: Int = 1
    ): String {
        val sign = md5(
            bookId.toString() +
                timestamp.toString() +
                ANONYMOUS_USER_ID.toString() +
                PUBLIC_WEB_SIGN_KEY
        )
        val params = listOf(
            "user_id" to ANONYMOUS_USER_ID.toString(),
            "bookId" to bookId.toString(),
            "bookType" to userType.toString(),
            "timestamp" to timestamp.toString(),
            "platform" to "0",
            "sign" to sign
        )
        return "$CONTENT_ORIGIN$CHAPTER_LIST_PATH?${buildQuery(params)}"
    }

    /** 作品详情接口的签名（同样只覆盖 bookId、timestamp、user_id）。 */
    fun bookInfoSign(bookId: Long, timestamp: Long): String {
        return md5(
            bookId.toString() +
                timestamp.toString() +
                ANONYMOUS_USER_ID.toString() +
                PUBLIC_WEB_SIGN_KEY
        )
    }

    /**
     * 把目录接口返回的 `freeContUrlPrefix + contUrlSuffix` 拼成正文地址，
     * 只接受官方 HTTPS 正文域；其它域名或非法地址返回 null。
     */
    fun contentUrl(freePrefix: String?, suffix: String?): String? {
        val prefix = freePrefix?.trim().orEmpty()
        val tail = suffix?.trim().orEmpty()
        if (prefix.isEmpty() || tail.isEmpty()) return null
        val combined = when {
            tail.startsWith("?") || tail.startsWith("&") -> prefix + tail
            tail.startsWith("/") -> prefix.trimEnd('/') + tail
            prefix.endsWith("/") -> prefix + tail
            else -> "$prefix/$tail"
        }
        return combined.takeIf { isOfficialContentUrl(it) }
    }

    fun isOfficialApiUrl(url: String?): Boolean {
        val uri = parseHttpUri(url) ?: return false
        if (uri.scheme?.lowercase(Locale.ROOT) != "https") return false
        return isAllowedHost(uri.host, API_ALLOWED_HOSTS)
    }

    fun isOfficialContentUrl(url: String?): Boolean {
        val uri = parseHttpUri(url) ?: return false
        if (uri.scheme?.lowercase(Locale.ROOT) != "https") return false
        return isAllowedHost(uri.host, CONTENT_ALLOWED_HOSTS)
    }

    fun isOfficialWebUrl(url: String?): Boolean = webEntry(url) != null

    /**
     * 构造应用内 WebView 的官方入口。白名单只含 shuqi.com / shuqireader.com 及其子域；
     * http、userinfo、非官方域名、javascript/data/mailto 等协议都会被拒绝。
     */
    fun webEntry(url: String?): SourceWebEntry? {
        val value = url?.trim().orEmpty()
        if (value.isEmpty()) return null
        val entry = SourceWebEntry(
            url = value,
            allowedHosts = WEB_ALLOWED_HOSTS,
            label = "书旗小说官方页面"
        )
        return if (SourceWebEntryPolicy.validate(entry)) entry else null
    }

    /** 封面/图片只接受官方图片域，http 升级为 https；其它域名返回 null。 */
    fun normalizeCoverUrl(rawUrl: String?): String? {
        val raw = rawUrl?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val absolute = when {
            raw.startsWith("https://", ignoreCase = true) ||
                raw.startsWith("http://", ignoreCase = true) -> raw
            raw.startsWith("//") -> "https:$raw"
            else -> return null
        }
        val uri = parseHttpUri(absolute) ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        if (!isAllowedHost(uri.host, IMAGE_ALLOWED_HOSTS)) return null
        return if (scheme == "http") {
            "https://" + absolute.substring("http://".length)
        } else {
            absolute
        }
    }

    fun hostOf(url: String?): String? {
        val value = url?.trim().orEmpty()
        if (value.isEmpty()) return null
        return runCatching { URI(value).host }.getOrNull()
            ?: runCatching {
                Regex("^[A-Za-z][A-Za-z0-9+.-]*://([^/?#]+)").find(value)
                    ?.groupValues?.get(1)
                    ?.substringBefore('@')
                    ?.substringBefore(':')
            }.getOrNull()
    }

    fun resolveUrl(baseUrl: String, location: String): String? {
        return runCatching { URI(baseUrl).resolve(location.trim()).toString() }.getOrNull()
    }

    private fun parseHttpUri(url: String?): URI? {
        val value = url?.trim().orEmpty()
        if (value.isEmpty()) return null
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        if (!uri.rawUserInfo.isNullOrEmpty() || uri.rawAuthority?.contains('@') == true) return null
        if (uri.host.isNullOrBlank()) return null
        return uri
    }

    private fun isAllowedHost(host: String?, allowed: Set<String>): Boolean {
        val value = host?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
        if (value.isEmpty()) return false
        return allowed.any { value == it || value.endsWith(".$it") }
    }

    private fun buildQuery(params: List<Pair<String, String>>): String {
        return params.joinToString("&") { (key, value) ->
            "$key=${encode(value)}"
        }
    }

    private fun encode(value: String): String {
        return runCatching { URLEncoder.encode(value, Charsets.UTF_8.name()) }.getOrDefault(value)
    }

    private fun md5(value: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
