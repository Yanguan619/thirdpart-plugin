package com.dsh.vbz.plugin.ddys

import com.dsh.vbz.plugins.DdysSite
import java.net.URI
import java.util.Locale

/**
 * 地址解析与安全过滤（纯逻辑，无 Android 依赖）。
 *
 * - 只接受 http/https；拒绝 javascript/file/intent/data/mailto 等协议与 userinfo；
 * - 官方页面必须是 `https://ddys.app`（含子域）；
 * - 直链只接受 http/https 且路径以 `.m3u8`/`.mp4` 结尾；iframe 只接受 http/https。
 */
object DdysUrls {
    private val MEDIA_SUFFIXES = listOf(".m3u8", ".mp4")

    fun isHttpOrHttps(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        if (!uri.rawUserInfo.isNullOrEmpty() || uri.userInfo != null) return false
        if (uri.rawAuthority?.contains('@') == true) return false
        return !uri.host.isNullOrBlank()
    }

    fun isOfficial(url: String?): Boolean = DdysSite.isOfficialUrl(url)

    fun isDirectMedia(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (!isHttpOrHttps(raw)) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        val path = uri.path?.lowercase(Locale.ROOT) ?: return false
        return MEDIA_SUFFIXES.any { path.endsWith(it) }
    }

    fun isAllowedIframe(url: String?): Boolean = isHttpOrHttps(url)

    /**
     * 将页面里的相对地址/协议相对地址解析为绝对地址；只保留 http/https。
     * 非网页协议（javascript/file/intent/data/mailto 等）返回 null。
     */
    fun resolve(baseUrl: String, rawHref: String): String? {
        val href = rawHref.trim()
        if (href.isEmpty() || href.startsWith("#")) return null
        val lower = href.lowercase(Locale.ROOT)
        val scheme = lower.substringBefore(':', missingDelimiterValue = "")
        if (scheme.isNotEmpty() && scheme != "http" && scheme != "https") return null
        val base = runCatching { URI(baseUrl.trim()) }.getOrNull() ?: return null
        val resolved = if (lower.startsWith("//")) {
            val baseScheme = base.scheme?.lowercase(Locale.ROOT)
                ?.takeIf { it == "http" || it == "https" } ?: "https"
            "$baseScheme:$href"
        } else {
            runCatching { base.resolve(href).toString() }.getOrNull() ?: return null
        }
        return resolved.takeIf { isHttpOrHttps(it) }
    }

    /** 从官方文章 URL 中尽量提取数字文章 id（`?p=123` 或路径末尾数字）。 */
    fun idFromUrl(url: String?): String? {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        uri.query.orEmpty().split('&').forEach { pair ->
            val key = pair.substringBefore('=')
            val value = pair.substringAfter('=', missingDelimiterValue = "")
            if (key == "p" && value.isNotEmpty() && value.all { it.isDigit() }) return value
        }
        val path = uri.path.orEmpty().trimEnd('/')
        val last = path.substringAfterLast('/')
        val numeric = last.removeSuffix(".html").trim()
        return numeric.takeIf { it.isNotEmpty() && it.all { it.isDigit() } }
    }
}
