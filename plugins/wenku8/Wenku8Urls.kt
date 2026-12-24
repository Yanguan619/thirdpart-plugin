package com.dsh.vbz.plugin

import java.net.URI
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.Locale

/**
 * 轻小说文库官网地址与少量 URL 规整逻辑。
 *
 * 这里只拼官方站点地址，不访问第三方中继/镜像 API，也不做任何登录态伪造。
 */
object Wenku8Urls {
    const val ORIGIN = "https://www.wenku8.net"
    const val IMAGE_ORIGIN = "https://img.wenku8.com"

    fun homeUrl(): String = "$ORIGIN/"

    fun searchUrl(type: Wenku8SearchType, rawQuery: String): String {
        val encoded = encodeGbk(rawQuery.trim())
        return "$ORIGIN/modules/article/search.php" +
            "?searchtype=${type.queryValue}&searchkey=$encoded"
    }

    /**
     * 官网普通登录页。jumpUrl 是用户登录后要回到的官方页面；
     * 应用只负责打开它，不提交账号、密码、验证码或会话。
     */
    fun loginUrl(jumpUrl: String): String {
        return "$ORIGIN/login.php?jumpurl=${encodeUtf8(jumpUrl)}"
    }

    fun bookUrl(id: Int): String = "$ORIGIN/book/$id.htm"

    fun catalogUrl(groupId: Int, bookId: Int): String =
        "$ORIGIN/novel/$groupId/$bookId/index.htm"

    fun coverUrl(groupId: Int, bookId: Int): String =
        "$IMAGE_ORIGIN/image/$groupId/$bookId/${bookId}s.jpg"

    /** 把官网页面里的链接补全为绝对地址；忽略脚本/邮件等非页面链接。 */
    fun absoluteUrl(baseUrl: String, rawHref: String): String? {
        val href = rawHref.trim()
        if (href.isEmpty() || href.startsWith("#")) return null
        if (href.startsWith("javascript:", ignoreCase = true)) return null
        if (href.startsWith("mailto:", ignoreCase = true)) return null
        if (href.startsWith("data:", ignoreCase = true)) return null

        val combined = when {
            href.startsWith("//") -> "https:$href"
            href.startsWith("http://", ignoreCase = true) ||
                href.startsWith("https://", ignoreCase = true) -> href
            href.startsWith("/") -> "$ORIGIN$href"
            else -> baseUrl.substringBeforeLast('/') + "/" + href
        }
        return upgradeOfficialHostToHttps(combined)
    }

    /**
     * 封面地址可能是相对路径、协议相对地址，或站点的 http 地址。
     * `/image/...` 指向官网图片域名；统一升级为 https，避免明文图片被系统拦截。
     */
    fun normalizeAssetUrl(rawUrl: String, pageUrl: String): String? {
        val raw = rawUrl.trim()
        if (raw.isEmpty()) return null
        if (raw.startsWith("javascript:", ignoreCase = true) ||
            raw.startsWith("data:", ignoreCase = true)) {
            return null
        }
        val absolute = when {
            raw.startsWith("http://", ignoreCase = true) ||
                raw.startsWith("https://", ignoreCase = true) -> raw
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> "$IMAGE_ORIGIN$raw"
            raw.startsWith("image/") -> "$IMAGE_ORIGIN/$raw"
            else -> absoluteUrl(pageUrl, raw) ?: return null
        }
        return upgradeOfficialHostToHttps(absolute)
    }

    fun isOfficialHost(host: String?): Boolean {
        val value = host?.trim()?.lowercase(Locale.ROOT) ?: return false
        return value == "wenku8.net" ||
            value.endsWith(".wenku8.net") ||
            value == "wenku8.com" ||
            value.endsWith(".wenku8.com")
    }

    fun isDownloadHost(host: String?): Boolean {
        val value = host?.trim()?.lowercase(Locale.ROOT) ?: return false
        return value == "dl.wenku8.net" || value == "dl.wenku8.com"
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

    private fun upgradeOfficialHostToHttps(url: String): String {
        if (!url.startsWith("http://", ignoreCase = true)) return url
        val host = hostOf(url)
        return if (isOfficialHost(host)) "https://" + url.substring("http://".length) else url
    }

    private fun encodeGbk(value: String): String {
        return try {
            URLEncoder.encode(value, Charset.forName("GBK").name())
        } catch (_: Exception) {
            encodeUtf8(value)
        }
    }

    private fun encodeUtf8(value: String): String {
        return try {
            URLEncoder.encode(value, Charsets.UTF_8.name())
        } catch (_: Exception) {
            value
        }
    }
}
