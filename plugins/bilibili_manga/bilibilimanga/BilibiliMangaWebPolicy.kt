package com.dsh.vbz.plugin.bilibilimanga

import java.util.Locale

/**
 * 哔哩哔哩漫画 WebView 的导航边界。
 *
 * 只允许在应用内打开 bilibili.com 及其子域的 http/https 页面；
 * 非网页 scheme（bilibili://、intent://、market:// 等）和站外 http/https 全部拦截。
 * 判断基于解析后的 host，而不是字符串前后缀，避免 userinfo / 相似后缀绕过
 * （例如 https://manga.bilibili.com@evil.com 的 host 是 evil.com）。
 */
object BilibiliMangaWebPolicy {
    const val HOME = "https://manga.bilibili.com/"
    private const val OFFICIAL_DOMAIN = "bilibili.com"
    private const val SUBDOMAIN_SUFFIX = ".bilibili.com"

    fun isAllowedHost(host: String?): Boolean {
        val value = host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return false
        if (value.isEmpty()) return false
        if (value == OFFICIAL_DOMAIN) return true
        return value.length > SUBDOMAIN_SUFFIX.length && value.endsWith(SUBDOMAIN_SUFFIX)
    }

    fun isAllowedUrl(scheme: String?, host: String?): Boolean {
        val value = scheme?.trim()?.lowercase(Locale.ROOT) ?: return false
        if (value != "http" && value != "https") return false
        return isAllowedHost(host)
    }

    /** 允许返回 null；被拦截时返回可直接展示的提示。 */
    fun blockMessage(scheme: String?, host: String?): String? {
        if (isAllowedUrl(scheme, host)) return null
        val value = scheme?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (value == "http" || value == "https") {
            val target = host?.takeIf { it.isNotBlank() } ?: "未知站点"
            return "已拦截站外链接（$target），仅允许 bilibili.com 及其子域在应用内打开。"
        }
        val label = value.ifBlank { "未知协议" }
        return "已拦截非网页链接（$label），留在应用内，不跳转外部应用。"
    }
}
