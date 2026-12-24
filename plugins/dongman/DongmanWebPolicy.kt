package com.dsh.vbz.plugin

import java.util.Locale

/**
 * 咚漫应用内官方 WebView 的导航边界。
 *
 * WebView 只用于登录、验证码、咚币购买/解锁与官网入口，不承载章节阅读预览。
 * 主框架只允许 `dongmanmanhua.cn` 及其子域的 http/https 页面；站外页面、相似后缀、
 * 非网页 scheme（intent://、weixin://、alipays://、tel:、mailto: 等）一律拦截并提示，
 * 不跳系统浏览器、不拉起外部 App。
 *
 * 判断基于解析后的 host（非字符串前后缀），避免 userinfo 与相似后缀绕过。
 */
object DongmanWebPolicy {
    val HOME: String = DongmanSite.HOME
    private const val OFFICIAL_DOMAIN = "dongmanmanhua.cn"

    fun isAllowedHost(host: String?): Boolean = DongmanSite.isOfficialHost(host)

    fun isAllowedUrl(scheme: String?, host: String?): Boolean {
        val value = scheme?.trim()?.lowercase(Locale.ROOT) ?: return false
        if (value != "http" && value != "https") return false
        return isAllowedHost(host)
    }

    /** 允许访问返回 null；被拦截时返回可直接展示的中文提示。 */
    fun blockMessage(scheme: String?, host: String?): String? {
        if (isAllowedUrl(scheme, host)) return null
        val value = scheme?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (value == "http" || value == "https") {
            val target = host?.takeIf { it.isNotBlank() } ?: "未知站点"
            return "已拦截站外链接（$target）；应用内网页只允许 $OFFICIAL_DOMAIN 及其子域。"
        }
        val label = value.ifBlank { "未知协议" }
        return "已拦截非网页链接（$label），留在应用内，不跳转外部应用。"
    }

    /** 初始地址不安全或无效时回退到官网首页。 */
    fun safeStartUrl(initialUrl: String?): String {
        val raw = initialUrl?.trim().orEmpty()
        if (raw.isEmpty()) return HOME
        val uri = runCatching { java.net.URI(raw) }.getOrNull() ?: return HOME
        return if (isAllowedUrl(uri.scheme, uri.host)) raw else HOME
    }
}
