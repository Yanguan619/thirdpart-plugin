package com.dsh.vbz.plugin.kuaikan

import java.net.URI
import java.util.Locale

/**
 * 快看漫画官方公开地址与导航策略。
 *
 * 元数据请求只访问 [SUGGEST_ENDPOINT] 与 [CATALOG_ENDPOINT] 两个公开接口；
 * 阅读、登录和付费引导到 [HOME_URL] / 作品页，在应用内 WebView 完成。
 */
object KuaikanSite {
    const val HOME_URL = "https://m.kuaikanmanhua.com/"
    const val SUGGEST_ENDPOINT = "https://www.kuaikanmanhua.com/search/mini/suggest"
    const val CATALOG_ENDPOINT =
        "https://m.kuaikanmanhua.com/mini/v1/comic/mkuaikan/topic/catalog"
    const val CHAPTER_PAGE_BASE = "https://www.kuaikanmanhua.com/webs/comic-next/"

    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    const val OFF_SITE_MESSAGE =
        "外部链接已拦截，未跳转。插件只打开快看漫画官方站点（kuaikanmanhua.com）内的页面。"

    const val INTERNAL_LINK_MESSAGE = "该页面内部链接已拦截，未跳转。"

    fun topicListUrl(topicId: Long): String =
        if (topicId > 0L) "https://m.kuaikanmanhua.com/mobile/$topicId/list/" else HOME_URL

    fun comicUrl(comicId: Long): String =
        if (comicId > 0L) "https://m.kuaikanmanhua.com/mobile/comics/$comicId" else HOME_URL

    /** 官方章节 H5 页面；页面内嵌的公开数据包含该章节的签名图片列表。 */
    fun chapterPageUrl(comicId: Long): String =
        if (comicId > 0L) "$CHAPTER_PAGE_BASE$comicId" else HOME_URL

    /**
     * 章节图片请求头。2026-12-20 匿名实测：无请求头、仅 UA、UA+Referer 均返回 200，
     * 因此只发送 UA，不发送 Referer/Cookie/账号信息。
     */
    fun chapterImageHeaders(): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT
    )

    /** 章节图片只允许快看官方图片 CDN 的 https 地址。 */
    fun isChapterImageUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "https") return false
        if (parsed.userInfo != null) return false
        val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
        return host == "v3mh.com" || host.endsWith(".v3mh.com") ||
            host == "kkmh.com" || host.endsWith(".kkmh.com")
    }

    /**
     * 快看漫画官方域名（含子域），只认可 http/https。
     *
     * 防相似后缀：host 必须等于 kuaikanmanhua.com 或以 .kuaikanmanhua.com 结尾；
     * 防 userinfo：带 user:pass@ 的地址一律拒绝（避免把 @ 前的站外域名当官网页）。
     */
    fun isOfficialUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val parsed = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "https" && scheme != "http") return false
        if (parsed.userInfo != null) return false
        val host = parsed.host?.lowercase(Locale.ROOT) ?: return false
        return host == "kuaikanmanhua.com" || host.endsWith(".kuaikanmanhua.com")
    }

    /**
     * WebView 主框架只允许快看漫画官方域名页面。
     * about:blank 仅用于销毁时清理，data:/blob: 不作为主框架导航放行。
     */
    fun isAllowedInWebView(url: String?): Boolean = isOfficialUrl(url)

    /** 是否网页协议（http/https），用于区分站外主框架跳转与非网页协议。 */
    fun isWebProtocol(url: String?): Boolean {
        val scheme = schemeOf(url) ?: return false
        return scheme == "http" || scheme == "https"
    }

    /**
     * 非主框架（子资源/内嵌框架）允许网页自身的 http/https 与 about/data/blob；
     * 非网页协议在子框架里同样拦截，避免拉起外部应用。
     */
    fun isAllowedInSubframe(url: String?): Boolean {
        val scheme = schemeOf(url) ?: return false
        return scheme == "http" || scheme == "https" ||
            scheme == "about" || scheme == "data" || scheme == "blob"
    }

    /**
     * 主框架导航结果：
     * - 返回 null：允许在应用内加载（仅快看漫画官方 http/https）；
     * - 返回文案：阻止加载并向用户提示。
     */
    fun navigationBlockMessage(url: String?): String? {
        if (isAllowedInWebView(url)) return null
        return when (schemeOf(url)) {
            "http", "https" -> OFF_SITE_MESSAGE
            "about", "data", "blob" -> INTERNAL_LINK_MESSAGE
            null -> "无法识别的链接，已拦截，未跳转。"
            else -> blockedProtocolMessage(url)
        }
    }

    fun hostOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        val host = runCatching { URI(url).host }.getOrNull()
        return host?.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)
    }

    /** 非网页协议被拦截时给用户的提示；协议只取 scheme，不回显完整链接。 */
    fun blockedProtocolMessage(url: String?): String {
        val scheme = schemeOf(url)
        return "此链接需要外部应用（${scheme ?: "未知协议"}），已拦截，未跳转。"
    }

    private fun schemeOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return runCatching { URI(url).scheme }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.lowercase(Locale.ROOT)
    }
}
