package com.dsh.vbz.plugin.douyin

import com.dsh.vbz.plugin.DouyinInput
import java.net.URI

/**
 * 抖音 WebView 抓取的访问边界。
 *
 * 只允许官方 `douyin.com` / `iesdouyin.com` 域名的 https 页面留在 WebView；
 * 拒绝明文 http、带 UserInfo 的 URL 与其他域名。原生侧不读取、不导出 WebView Cookie。
 */
object DouyinWebPolicy {
    private const val CANONICAL_PROFILE_BASE = "https://www.douyin.com"

    /** 用户手动登录入口：抖音精选页在桌面 UA 的官方 WebView 中可正常触发登录。 */
    const val LOGIN_URL = "https://www.douyin.com/jingxuan"

    /**
     * 使用桌面 Chrome UA，避免官方站点把 WebView 重定向到只读移动分享页
     * （`m.douyin.com/share/user/...`），从而能展示登录入口和主页作品列表。
     */
    const val WEBVIEW_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private val secUidRegex = Regex("MS4w[A-Za-z0-9_-]+")
    private val userPathRegex = Regex("/(?:share/)?user/(MS4w[^/?#]+)")
    private val schemeRegex = Regex("([A-Za-z][A-Za-z0-9+.-]*)://")
    private val officialDomains = listOf("douyin.com", "iesdouyin.com")

    fun isAllowedHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase()?.trimEnd('.') ?: return false
        if (normalized.isEmpty()) return false
        return officialDomains.any { domain ->
            normalized == domain || normalized.endsWith(".$domain")
        }
    }

    fun isAllowedWebNavigationUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.userInfo.isNullOrEmpty()) return false
        val port = uri.port
        if (port != -1 && port != 443) return false
        return isAllowedHost(uri.host)
    }

    /**
     * 把用户输入（分享文案、短链、主页链接或 sec_uid）转成可在官方 WebView 打开的主页入口。
     * 短链会原样返回 https 地址，由 WebView 跟随官方跳转；无法识别时返回 null。
     */
    fun profileUrlForInput(raw: String): String? {
        val explicitScheme = schemeRegex.find(raw)?.groupValues?.getOrNull(1)?.lowercase()
        if (explicitScheme != null && explicitScheme != "http" && explicitScheme != "https") {
            return null
        }
        val normalized = DouyinInput.normalize(raw)
        if (normalized.isBlank()) return null
        if (secUidRegex.matches(normalized)) {
            return "$CANONICAL_PROFILE_BASE/user/$normalized"
        }
        val candidate = if (normalized.startsWith("http://", ignoreCase = true)) {
            "https://" + normalized.removePrefix("http://")
        } else {
            normalized
        }
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (!uri.userInfo.isNullOrEmpty()) return null
        if (!isAllowedHost(uri.host)) return null
        val secUid = extractSecUid(uri)
        if (secUid != null) return "$CANONICAL_PROFILE_BASE/user/$secUid"
        return uri.toString()
    }

    fun extractSecUid(uri: URI): String? {
        val query = uri.rawQuery.orEmpty()
        if (query.isNotBlank()) {
            for (pair in query.split('&')) {
                val key = pair.substringBefore('=', "")
                if (key == "sec_uid") {
                    val value = pair.substringAfter('=', "")
                    if (secUidRegex.matches(value)) return value
                }
            }
        }
        val path = uri.path.orEmpty()
        return userPathRegex.find(path)?.groupValues?.getOrNull(1)
    }

    fun secUidFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
        return extractSecUid(uri)
    }

    fun isProfilePageUrl(url: String?): Boolean {
        if (!isAllowedWebNavigationUrl(url)) return false
        val uri = runCatching { URI(url!!.trim()) }.getOrNull() ?: return false
        val host = uri.host?.lowercase() ?: return false
        val path = uri.path.orEmpty()
        return (host == "douyin.com" || host.endsWith(".douyin.com")) &&
            userPathRegex.containsMatchIn(path)
    }
}
