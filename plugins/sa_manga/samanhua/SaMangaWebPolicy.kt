package com.dsh.vbz.plugin.samanhua

import java.util.Locale

/**
 * 飒漫画插件的纯 Kotlin 站点策略：官网入口、主机/协议白名单与加载错误文案。
 *
 * 站点现状（2026-12-20 复核）：
 * - `https://www.samanhua.com` 在当前网络 TLS 握手失败，只有 `http://www.samanhua.com/` 可用；
 * - 公开搜索接口需要前端 H5 签名，签名已由 `SaMangaSigner` 实现，但接口当前对官网 H5
 *   自身也返回 404；原生搜索因此降级为公开推荐目录本地匹配 + 本 WebView 官网兜底；
 * - 详情/目录/公开章节已改为原生 SSR 解析与原生图片阅读（见 `SaMangaClient` /
 *   `SaMangaParser` / `SaMangaReaderSource`）；本文件只保留登录、付费、验证码、
 *   锁定/已购章节与官网错误兜底的应用内 WebView。
 *
 * 本文件不发起任何网络请求，不读写 Cookie，也不包含页面解析或抓取逻辑，
 * 所有判断都可以在 JVM 单元测试中直接验证。
 */
object SaMangaWebPolicy {
    /** 允许留在应用内主框架的站点根域；只接受它本身和它的子域。 */
    const val SITE_HOST = "samanhua.com"

    /** 官网当前唯一可用的入口（https 握手失败，不能升级）。 */
    const val HOME_URL = "http://www.samanhua.com/"

    /** 应用内 WebView 使用的移动端 UA，与站点占位入口保持一致。 */
    const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

    /** 非网页协议提示里最多展示的 scheme 长度，避免异常长链接撑开横幅。 */
    private const val MAX_SCHEME_DISPLAY = 24

    /** WebViewClient.ERROR_FAILED_SSL_HANDSHAKE 的数值；避免策略层依赖 Android 框架。 */
    const val SSL_FAILURE_ERROR_CODE = -11

    const val INTRO_MESSAGE =
        "官网当前为 http 入口；登录、付费、验证码与锁定/已购章节在官方页面内完成；公开章节在应用内原生阅读，插件不抓取章节图片或正文。"

    const val DOWNLOAD_BLOCKED_MESSAGE =
        "官网页面请求了文件下载，插件不提供下载，已拦截；阅读请在官网页面内进行。"

    enum class BlockReason {
        /** kumanhua://、intent:// 等非网页协议。 */
        NON_WEB_SCHEME,
        /** 站外 http/https 链接。 */
        OFF_SITE,
        /** 链接里带 userinfo（user@host），用于伪装主机。 */
        USER_INFO,
        /** 空链接、缺主机、非法端口或非法主机名。 */
        MALFORMED
    }

    sealed class NavDecision {
        /** 留在应用内 WebView 加载；不重写 URL（不强制升级 https，也不强制降级）。 */
        data object Allow : NavDecision()

        /** 拦截主框架导航，并给用户一条可读提示。 */
        data class Block(val reason: BlockReason, val message: String) : NavDecision()
    }

    /** 主框架加载失败时展示的可读错误。 */
    data class LoadError(
        val title: String,
        val message: String,
        val retryLabel: String = "重试",
        val homeLabel: String = "打开官网首页"
    )

    /**
     * 判断主框架导航是否可以留在应用内 WebView。
     *
     * - 主框架只放行 `http`/`https` 且主机为 `samanhua.com` 或其子域；
     * - 不放行站外 http/https、非网页协议（含 about/data/blob）、带 userinfo 的链接；
     * - 返回 [NavDecision.Allow] 时不改写原始 URL。
     */
    fun decide(rawUrl: String?): NavDecision {
        val url = rawUrl?.trim().orEmpty()
        if (url.isEmpty()) return malformed()
        val schemeEnd = url.indexOf(':')
        if (schemeEnd <= 0) return malformed()
        val scheme = url.substring(0, schemeEnd).lowercase(Locale.ROOT)
        if (!SCHEME_PATTERN.matches(scheme)) return malformed()
        val rest = url.substring(schemeEnd + 1)

        if (scheme != "http" && scheme != "https") {
            val shown = if (scheme.length > MAX_SCHEME_DISPLAY) {
                scheme.take(MAX_SCHEME_DISPLAY) + "…"
            } else {
                scheme
            }
            return NavDecision.Block(
                BlockReason.NON_WEB_SCHEME,
                "已拦截非网页链接（$shown），不会跳转到外部应用。"
            )
        }

        // 解析 authority：`http://host:port/path?query#fragment`。
        val afterScheme = if (rest.startsWith("//")) rest.substring(2) else rest
        val authorityEnd = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (authorityEnd < 0) afterScheme else afterScheme.substring(0, authorityEnd)
        if (authority.isEmpty()) return malformedHost()
        if (authority.contains('@')) {
            return NavDecision.Block(
                BlockReason.USER_INFO,
                "该链接包含账号信息（@），已拦截，未跳转。"
            )
        }
        if (authority.startsWith("[")) return malformedHost() // 站点不使用 IPv6 字面量

        val hostPart: String
        val colon = authority.indexOf(':')
        if (colon >= 0) {
            val port = authority.substring(colon + 1)
            if (port.isEmpty() || port.length > 5 || port.any { it !in '0'..'9' }) {
                return malformedHost()
            }
            if (port.toIntOrNull() !in 0..65535) return malformedHost()
            hostPart = authority.substring(0, colon)
        } else {
            hostPart = authority
        }

        val host = normalizeHost(hostPart) ?: return malformedHost()
        if (!isSiteHost(host)) {
            return NavDecision.Block(
                BlockReason.OFF_SITE,
                "该链接指向站外（${host.take(80)}），已留在飒漫画站内，未跳转。"
            )
        }
        return NavDecision.Allow
    }

    /** 主机是否属于 `samanhua.com` 或其子域；带 scheme、端口、userinfo 的主机名一律为 false。 */
    fun isSiteHost(rawHost: String?): Boolean {
        val host = normalizeHost(rawHost) ?: return false
        return host == SITE_HOST || host.endsWith(".$SITE_HOST")
    }

    /** 是否是允许在应用内打开的主框架地址。 */
    fun isSiteUrl(rawUrl: String?): Boolean = decide(rawUrl) is NavDecision.Allow

    /**
     * 把主机规范化为小写、去尾点；只接受普通 DNS 标签（a-z、0-9、-）。
     * 空主机、单标签、IPv6、百分号编码、Unicode 相似字符等返回 null。
     */
    fun normalizeHost(rawHost: String?): String? {
        val host = rawHost?.trim()?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
        if (host.isEmpty() || host.length > 253) return null
        val labels = host.split('.')
        if (labels.size < 2) return null
        for (label in labels) {
            if (label.isEmpty() || label.length > 63) return null
            if (label.first() == '-' || label.last() == '-') return null
            if (label.any { it !in 'a'..'z' && it !in '0'..'9' && it != '-' }) return null
        }
        return host
    }

    /** 从 URL 里取规范化主机名，仅用于工具栏展示；非法 URL 返回 null。 */
    fun hostOf(rawUrl: String?): String? {
        val url = rawUrl?.trim().orEmpty()
        val schemeEnd = url.indexOf(':')
        if (schemeEnd <= 0) return null
        val scheme = url.substring(0, schemeEnd).lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        val rest = url.substring(schemeEnd + 1)
        val afterScheme = if (rest.startsWith("//")) rest.substring(2) else rest
        val authorityEnd = afterScheme.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (authorityEnd < 0) afterScheme else afterScheme.substring(0, authorityEnd)
        val hostPart = authority.substringAfterLast('@').substringBefore(':')
        return normalizeHost(hostPart)
    }

    /**
     * 站内 https 地址在官网 https 不可用时降级为 http 重试的目标。
     * 只转换站内地址；站外、带 userinfo、非法端口等返回 null。
     */
    fun fallbackHttp(rawUrl: String?): String? {
        val url = rawUrl?.trim().orEmpty()
        if (!url.startsWith("https://", ignoreCase = true)) return null
        val rest = url.substring("https://".length)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (authorityEnd < 0) rest else rest.substring(0, authorityEnd)
        val tail = if (authorityEnd < 0) "" else rest.substring(authorityEnd)
        if (authority.isEmpty() || authority.contains('@') || authority.startsWith("[")) return null
        val host = authority.substringBefore(':')
        val port = authority.substringAfter(':', "")
        val normalizedHost = normalizeHost(host) ?: return null
        val normalizedPort = when (port) {
            "", "443" -> ""
            else -> ":$port"
        }
        val candidate = "http://$normalizedHost$normalizedPort$tail"
        return if (decide(candidate) is NavDecision.Allow) candidate else null
    }

    /**
     * 失败后的重试目标：普通失败重试原地址；SSL 握手失败且为站内 https 时改用 http 地址。
     * 空地址、站外地址或非法地址一律回退到官网首页，避免把失败地址当作下一次 loadUrl 目标。
     */
    fun retryUrlFor(failedUrl: String?, sslFailure: Boolean): String {
        val failed = failedUrl?.trim()?.takeIf { it.isNotEmpty() } ?: HOME_URL
        val candidate = if (sslFailure) fallbackHttp(failed) ?: failed else failed
        return if (isSiteUrl(candidate)) candidate else HOME_URL
    }

    /** 主框架 HTTP 状态码 → 可读错误。 */
    fun httpError(status: Int): LoadError = when (status) {
        404, 410 -> LoadError(
            title = "页面不存在",
            message = "官网未找到这个页面（HTTP $status），可能已下架或链接失效。可以重试，或回到官网首页重新查找。"
        )
        403, 429 -> LoadError(
            title = "官网暂时限制访问",
            message = "官网返回 HTTP $status，请稍后重试，或打开官网首页。"
        )
        in 500..599 -> LoadError(
            title = "官网服务暂时异常",
            message = "官网返回 HTTP $status（服务器错误），可能正在维护。这不是你的网络问题，可以稍后重试或打开官网首页。"
        )
        in 400..499 -> LoadError(
            title = "页面无法打开",
            message = "官网返回 HTTP $status，请稍后重试或打开官网首页。"
        )
        else -> LoadError(
            title = "页面无法打开",
            message = "官网返回 HTTP $status，请重试或打开官网首页。"
        )
    }

    /**
     * 主框架断网/超时/加载失败 → 可读错误；[errorCode] 取 WebViewClient.ERROR_* 的数值。
     *
     * 所有文案都在这里本地化为中文：不拼接 WebView 的英文 description（如 `net::ERR_*`），
     * 未知错误也统一使用中文兜底，避免把系统/内核英文原文展示给用户。
     */
    fun webError(errorCode: Int): LoadError = when (errorCode) {
        -1 -> LoadError(
            title = "网页加载失败",
            message = "网页暂时无法加载，请检查网络后重试。"
        )
        -2 -> LoadError(
            title = "无法连接官网",
            message = "无法解析飒漫画官网地址，请检查网络后重试。"
        )
        -3 -> LoadError(
            title = "不支持的认证方式",
            message = "官网请求了不支持的认证方式，页面无法加载；请重试或打开官网首页。"
        )
        -4 -> LoadError(
            title = "认证失败",
            message = "官网页面认证失败，请稍后重试或打开官网首页。"
        )
        -5 -> LoadError(
            title = "代理认证失败",
            message = "当前网络代理要求认证，无法连接官网；请检查网络后重试。"
        )
        -6 -> LoadError(
            title = "无法连接官网",
            message = "连接飒漫画官网失败，请检查网络后重试。"
        )
        -7 -> LoadError(
            title = "连接中断",
            message = "连接飒漫画官网时 IO 中断，请检查网络后重试。"
        )
        -8 -> LoadError(
            title = "连接官网超时",
            message = "连接飒漫画官网超时，请检查网络后重试。"
        )
        -9 -> LoadError(
            title = "页面重定向异常",
            message = "官网页面重定向次数过多，无法打开；请重试或打开官网首页。"
        )
        -10 -> LoadError(
            title = "不支持的链接",
            message = "该链接使用了应用内不支持的协议，已停止加载；请重试或打开官网首页。"
        )
        SSL_FAILURE_ERROR_CODE -> sslError()
        -12 -> LoadError(
            title = "链接格式错误",
            message = "这个地址格式不正确，无法打开；请重试或打开官网首页。"
        )
        -13 -> LoadError(
            title = "页面无法打开",
            message = "无法读取请求的文件，请重试或打开官网首页。"
        )
        -14 -> LoadError(
            title = "页面不存在",
            message = "官网未找到请求的文件，可能已下架或链接失效；请重试或打开官网首页。"
        )
        -15 -> LoadError(
            title = "请求过于频繁",
            message = "官网暂时收到的请求过多，请稍后重试或打开官网首页。"
        )
        -16 -> LoadError(
            title = "资源被安全策略拦截",
            message = "页面包含不安全的资源，已停止加载；请重试或打开官网首页。"
        )
        else -> LoadError(
            title = "网页加载失败",
            message = "网页暂时无法加载，请检查网络后重试。"
        )
    }

    /** https 握手失败：官网当前只有 http 入口。 */
    fun sslError(): LoadError = LoadError(
        title = "安全连接失败",
        message = "与飒漫画官网的 HTTPS 连接失败；官网当前只支持 http 入口，请重试或打开官网首页。"
    )

    private val SCHEME_PATTERN = Regex("[a-z][a-z0-9+.-]*")

    private fun malformed(): NavDecision = NavDecision.Block(
        BlockReason.MALFORMED,
        "无法识别的链接，已留在应用内。"
    )

    private fun malformedHost(): NavDecision = NavDecision.Block(
        BlockReason.MALFORMED,
        "链接的主机名无效，已留在应用内。"
    )
}
