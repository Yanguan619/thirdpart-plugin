package com.dsh.vbz.plugins

import com.dsh.vbz.source.api.SourceWebEntry
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * 低调影视（ddys.app）官方地址与官方网页入口配置。
 *
 * 站点目前对访客返回门禁页（访客密码 + 人机验证 + 会员登录），`/wp-json/` 返回 401、
 * `/feed/` 返回 410、`robots.txt` 声明 `Disallow: /`。插件只访问官方站点地址：
 * 用户先在应用内官方 WebView 完成访客验证/登录，随后用该会话调用官方 WordPress
 * REST/HTML 页面做原生搜索、详情与选集；插件不自动填密码或验证码、不绕过验证。
 * WebView 只用于验证/登录和无法提取播放地址时的官方兜底。
 */
object DdysSite {
    const val HOME_URL = "https://ddys.app/"

    /** 唯一认可的官方站点主机；WebView 只允许该主机及其子域。 */
    const val OFFICIAL_HOST = "ddys.app"

    /** 官方网页入口标题。 */
    const val LABEL = "低调影视"

    /**
     * 官方站内搜索地址。
     *
     * - 空白查询回退到官方首页；
     * - 其余查询按 UTF-8 编码放进官方 `?s=` 参数，空格编码为 `%20`（不是 `+`）；
     * - 不访问第三方搜索/镜像，不拼接除 `ddys.app` 以外的任何地址。
     */
    fun searchUrl(rawQuery: String): String {
        val query = rawQuery.trim()
        if (query.isEmpty()) return HOME_URL
        return "$HOME_URL?s=${encodeQuery(query)}"
    }

    /** 官方 WordPress REST 搜索地址；查询按 UTF-8 编码、空格为 `%20`。 */
    fun restSearchUrl(rawQuery: String): String =
        "${HOME_URL}wp-json/wp/v2/search?search=${encodeQuery(rawQuery.trim())}&per_page=20"

    /**
     * 官方 WordPress REST 文章详情地址；仅接受纯数字文章 id，非法 id 返回 null。
     * 自定义文章类型或 REST 不可用时由客户端回退到 HTML 详情页。
     */
    fun restPostUrl(id: String): String? {
        val safe = id.trim()
        if (safe.isEmpty() || !safe.all { it.isDigit() }) return null
        return "${HOME_URL}wp-json/wp/v2/posts/$safe?_embed=1"
    }

    /** REST 退化的官方文章地址，仅接受纯数字 id。 */
    fun postUrl(id: String): String? {
        val safe = id.trim()
        if (safe.isEmpty() || !safe.all { it.isDigit() }) return null
        return "${HOME_URL}?p=$safe"
    }

    /**
     * 是否为官方 `ddys.app`（含子域）的 https 页面地址。
     * 拒绝 http、userinfo、相似后缀站外域与非法 URI。
     */
    fun isOfficialUrl(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (!uri.rawUserInfo.isNullOrEmpty() || uri.userInfo != null) return false
        if (uri.rawAuthority?.contains('@') == true) return false
        val host = uri.host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return false
        if (host.isEmpty()) return false
        return host == OFFICIAL_HOST || host.endsWith(".$OFFICIAL_HOST")
    }

    /**
     * 构造共享 [SourceWebEntry]。域名白名单只含 `ddys.app`，不允许 http 例外，
     * 因此 http、站外域、userinfo 地址都会被 [com.dsh.vbz.source.api.SourceWebEntryPolicy] 拒绝。
     */
    fun webEntry(url: String): SourceWebEntry = SourceWebEntry(
        url = url,
        allowedHosts = setOf(OFFICIAL_HOST),
        allowHttpHosts = emptySet(),
        label = LABEL
    )

    private fun encodeQuery(query: String): String =
        URLEncoder.encode(query, StandardCharsets.UTF_8.name()).replace("+", "%20")
}
