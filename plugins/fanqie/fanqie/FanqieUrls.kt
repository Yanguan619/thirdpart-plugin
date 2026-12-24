package com.dsh.vbz.plugin.fanqie

import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * 番茄小说官方站点地址与 URL 白名单。
 *
 * 只拼 `fanqienovel.com` 官方页面与匿名 H5 接口；不访问第三方镜像/聚合/代理，
 * 不携带 Cookie、登录态、设备标识或任何私有签名。图片只接受官方图片 CDN。
 */
object FanqieUrls {
    const val ORIGIN = "https://fanqienovel.com"
    const val OFFICIAL_HOST = "fanqienovel.com"
    const val IMAGE_ORIGIN = "https://p6-novel.byteimg.com"

    private val idPattern = Regex("^[0-9]{1,32}$")
    private val officialImageSuffixes = listOf(
        "byteimg.com",
        "fqnovelpic.com"
    )

    /** 站点作品/章节 ID 只接受纯数字，避免把任意字符串拼进请求地址。 */
    fun isValidId(raw: String?): Boolean = raw?.trim()?.matches(idPattern) == true

    fun homeUrl(): String = "$ORIGIN/"

    fun searchPageUrl(rawQuery: String): String {
        val query = rawQuery.trim()
        if (query.isEmpty()) return homeUrl()
        return "$ORIGIN/search/${encodePathSegment(query)}"
    }

    fun bookPageUrl(bookId: String): String = "$ORIGIN/page/${bookId.trim()}"

    fun readerUrl(itemId: String): String = "$ORIGIN/reader/${itemId.trim()}"

    /** 官方网页搜索页实际调用的匿名检索 H5 接口（带站点默认筛选值）。 */
    fun searchApiUrl(keyword: String, pageIndex: Int = 0, pageCount: Int = 10): String {
        return "$ORIGIN/api/author/search/search_book/v1" +
            "?filter=127%2C127%2C127%2C127" +
            "&page_count=$pageCount" +
            "&page_index=$pageIndex" +
            "&query_type=0" +
            "&query_word=${encodeQuery(keyword.trim())}"
    }

    fun bookInfoApiUrl(bookId: String): String =
        "$ORIGIN/api/book/info?bookId=${encodeQuery(bookId.trim())}"

    fun directoryApiUrl(bookId: String): String =
        "$ORIGIN/api/reader/directory/detail?bookId=${encodeQuery(bookId.trim())}"

    fun isOfficialHost(host: String?): Boolean {
        val value = host?.trim()?.lowercase(Locale.ROOT) ?: return false
        return value == "fanqienovel.com" || value.endsWith(".fanqienovel.com")
    }

    fun isOfficialImageHost(host: String?): Boolean {
        val value = host?.trim()?.lowercase(Locale.ROOT) ?: return false
        return officialImageSuffixes.any { suffix ->
            value == suffix || value.endsWith(".$suffix")
        }
    }

    /** WebView 导航/匿名请求只有官方 https 页面。 */
    fun isOfficialPageUrl(url: String?): Boolean {
        val value = url?.trim().orEmpty()
        if (value.isEmpty()) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.userInfo != null) return false
        val port = uri.port
        if (port != -1 && port != 443) return false
        return isOfficialHost(uri.host)
    }

    /** 封面/插图地址只接受官方图片 CDN，统一升级为 https。 */
    fun isOfficialImageUrl(url: String?): Boolean {
        val value = url?.trim().orEmpty()
        if (value.isEmpty()) return false
        val uri = runCatching { URI(value) }.getOrNull() ?: return false
        if (!uri.scheme.equals("http", ignoreCase = true) &&
            !uri.scheme.equals("https", ignoreCase = true)
        ) {
            return false
        }
        if (uri.userInfo != null) return false
        val port = uri.port
        if (port != -1 && port != 80 && port != 443) return false
        return isOfficialImageHost(uri.host)
    }

    fun hostOf(url: String?): String? {
        val value = url?.trim().orEmpty()
        if (value.isEmpty()) return null
        return runCatching { URI(value).host }?.getOrNull()?.lowercase(Locale.ROOT)
            ?: runCatching {
                Regex("^[A-Za-z][A-Za-z0-9+.-]*://([^/?#]+)").find(value)
                    ?.groupValues?.get(1)
                    ?.substringBefore('@')
                    ?.substringBefore(':')
                    ?.lowercase(Locale.ROOT)
            }.getOrNull()
    }

    fun normalizeImageUrl(rawUrl: String?): String? {
        var value = rawUrl?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.startsWith("//")) value = "https:$value"
        if (!value.startsWith("http://", ignoreCase = true) &&
            !value.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        if (!isOfficialImageUrl(value)) return null
        if (value.startsWith("http://", ignoreCase = true)) {
            value = "https://" + value.substring("http://".length)
        }
        return value
    }

    /** 跟随官网页面自身重定向时，每一跳都重新检查官方域名；非官方目标返回 null。 */
    fun resolveOfficialRedirect(baseUrl: String, location: String?): String? {
        val href = location?.trim().orEmpty()
        if (href.isEmpty()) return null
        val resolved = runCatching {
            URI(baseUrl).resolve(href).toString()
        }.getOrNull() ?: return null
        return resolved.takeIf(::isOfficialPageUrl)
    }

    private fun encodeQuery(value: String): String {
        return runCatching {
            URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
        }.getOrDefault("")
    }

    private fun encodePathSegment(value: String): String = encodeQuery(value)
}
