package com.dsh.vbz.plugin.iqiyicomic

import java.net.URI
import java.util.Locale

/**
 * 爱奇艺漫画：公开 H5 接口常量、图片边界、官方 WebView 入口与导航策略。
 *
 * 元数据与免费章节图片通过官方公开 H5 接口和图片 CDN 获取；登录、付费、
 * 验证码与官网兜底仍在应用内 WebView 打开的官方页面完成。接口请求不带
 * Cookie/账号 token，不绕过任何付费、登录或风控。
 */
object IqiyiComicSite {
    const val HOME_URL = "https://manhua.iqiyi.com/comic/index"
    const val API_HOST = "comic.iqiyi.com"

    /**
     * 公开 H5 前端使用的请求常量。
     *
     * 来源：Mihon 扩展 `iqiyi__Iqiyi.kt`（公开仓库）与爱奇艺漫画 H5 页面
     * `/comic/app.0eb680b6.js` 中的公开前端参数；不是账号/登录密钥。
     */
    const val API_KEY = "3sj8xof48xjf4tk9f4tk9ypgk9ypg5up"
    const val SRC_PLATFORM = "15"
    const val APP_VER = "3.0.0"
    const val AGENT_VERSION = "h5"
    const val AGENT_TYPE = "115"
    const val API_REFERER = "https://manhua.iqiyi.com/comic/index"
    const val API_ORIGIN = "https://manhua.iqiyi.com"
    const val IMAGE_REFERER = "https://manhua.iqiyi.com/"
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

    /** 公开 H5 JSON 请求头：不包含 Cookie/Authorization/账号 token。 */
    val API_HEADERS: Map<String, String> = mapOf(
        "Accept" to "application/json, text/plain, */*",
        "Accept-Language" to "zh-CN,zh;q=0.9",
        "Referer" to API_REFERER,
        "Origin" to API_ORIGIN,
        "User-Agent" to USER_AGENT
    )

    /** 章节图片/封面请求头：只带 UA、Referer 与图片 Accept，不携带 Cookie。 */
    val IMAGE_HEADERS: Map<String, String> = mapOf(
        "Accept" to "image/avif,image/webp,image/apng,image/*,*/*;q=0.8",
        "Accept-Language" to "zh-CN,zh;q=0.9",
        "Referer" to IMAGE_REFERER,
        "User-Agent" to USER_AGENT
    )

    /**
     * 官网入口在缺少 `Accept: text/html` 时会返回 404（QA 预检遇到过），
     * WebView 默认带 Accept，但首页首次加载/重试时仍显式带上，避免误判。
     */
    val HOME_LOAD_HEADERS: Map<String, String> = mapOf(
        "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        "Accept-Language" to "zh-CN,zh;q=0.9"
    )

    private val PAGE_INTERNAL_SCHEMES = setOf("about", "data", "blob")
    private val OFFICIAL_DOMAIN = "iqiyi.com"
    private val IMAGE_DOMAIN = "iqiyipic.com"

    /**
     * 站内所有官方页面与登录/支付子域（manhua/comic/passport/cashier/i.vip 等）
     * 都留在应用内 WebView；不接视频/DRM 接口，也不复用 video_iqiyi 的任何逻辑。
     */
    fun isOfficialHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase(Locale.ROOT)?.removeSuffix(".") ?: return false
        if (normalized.isEmpty()) return false
        return normalized == OFFICIAL_DOMAIN || normalized.endsWith(".$OFFICIAL_DOMAIN")
    }

    fun isOfficialUrl(url: String?): Boolean {
        val parsed = parse(url) ?: return false
        if (parsed.userInfo != null) return false
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        return isOfficialHost(parsed.host)
    }

    /** 章节图片/封面 CDN：iqiyipic.com 及子域，或 iqiyi.com 官方域。 */
    fun isAllowedImageHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase(Locale.ROOT)?.removeSuffix(".") ?: return false
        if (normalized.isEmpty()) return false
        return normalized == IMAGE_DOMAIN ||
            normalized.endsWith(".$IMAGE_DOMAIN") ||
            isOfficialHost(normalized)
    }

    /**
     * 校验并规范章节图片/封面 URL：只接受 iqiyipic.com/iqiyi.com 的 http/https，
     * 并统一升级为 https（实测 https 图片可访问），避免明文或站外图片。
     */
    fun normalizeImageUrl(url: String?): String? {
        val trimmed = url?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val parsed = parse(trimmed) ?: return null
        if (parsed.userInfo != null) return null
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (!isAllowedImageHost(parsed.host)) return null
        return when (scheme) {
            "http" -> "https://" + trimmed.substringAfter("://")
            else -> trimmed
        }
    }

    fun isAllowedImageUrl(url: String?): Boolean = normalizeImageUrl(url) != null

    /** 官方 H5 作品详情页（应用内 WebView 兜底）。 */
    fun detailUrl(comicId: Long): String =
        if (comicId > 0L) {
            "https://manhua.iqiyi.com/comic/detail?comicId=$comicId"
        } else {
            HOME_URL
        }

    /** 官方 H5 阅读页（仅用于登录/付费/验证码/官网兜底，不用于插件阅读）。 */
    fun readerUrl(comicId: Long, episodeId: Long): String =
        if (comicId > 0L && episodeId > 0L) {
            "https://manhua.iqiyi.com/comic/reader?prevPage=detail" +
                "&comicId=$comicId&episodeId=$episodeId&from="
        } else {
            detailUrl(comicId)
        }

    /** 官方 H5 搜索页（应用内 WebView 兜底）。 */
    fun searchUrl(query: String): String {
        val keyword = query.trim()
        if (keyword.isEmpty()) return HOME_URL
        val encoded = java.net.URLEncoder.encode(keyword, "UTF-8").replace("+", "%20")
        return "https://manhua.iqiyi.com/comic/search?keyword=$encoded&category=2"
    }

    /**
     * 主流 WebView 导航决策：
     * - 主框架只允许 http/https 且 host 为 iqiyi.com 或其子域；
     * - about/data/blob 等页面内部链接一律拦截（about:blank 仅用于销毁清理时
     *   直接 loadUrl，不经过 shouldOverride 放行）；
     * - iqiyi://、iqiyilite://、qiyi://、intent://、weixin://、alipays://、
     *   tel:、mailto:、file:、javascript: 等一律拦截，绝不拉起外部 App/浏览器。
     */
    fun isNavigationAllowed(url: String?): Boolean {
        val parsed = parse(url) ?: return false
        if (parsed.userInfo != null) return false
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        return isOfficialHost(parsed.host)
    }

    /** 被拦截时给用户的可读提示；只回显协议或 host，不回显完整链接/参数。 */
    fun blockedMessage(url: String?): String {
        val scheme = schemeOf(url)
        if (scheme == "http" || scheme == "https") {
            val host = hostOf(url) ?: "未知站点"
            return "此链接跳转到站外（$host），已拦截，仅允许留在爱奇艺官方页面内。"
        }
        if (scheme in PAGE_INTERNAL_SCHEMES) {
            return "页面内部链接（$scheme）已拦截，仅允许打开爱奇艺官方网页。"
        }
        return "此链接需要外部应用（${scheme ?: "未知协议"}），已留在应用内，未跳转。"
    }

    /**
     * 主框架 HTTP 错误 -> 可读文案；2xx/3xx 返回 null 表示不处理。
     * 404 明确提示入口可能调整，并指向重试与官网入口。
     */
    fun httpErrorMessage(code: Int): String? = when {
        code == 404 ->
            "官方页面返回 HTTP 404，可能入口或内容已调整。请重试，或打开爱奇艺漫画官网入口。"
        code == 401 || code == 403 ->
            "站点返回 HTTP $code。如页面要求登录、验证或付费，请在本页自行完成；插件不会绕过。"
        code == 429 ->
            "请求过于频繁（HTTP 429），请稍后重试。"
        code in 500..599 ->
            "站点暂时不可用（HTTP $code），请稍后重试。"
        code >= 400 ->
            "官方页面返回 HTTP $code，请重试或打开爱奇艺漫画官网入口。"
        else -> null
    }

    /**
     * WebView 网络错误码 -> 中文文案。
     *
     * 不再使用 WebView 的英文 description（如 ERR_NAME_NOT_RESOLVED / net::...），
     * 避免英文错误码直接暴露给用户；未知错误码统一使用中文兜底。
     */
    fun networkErrorMessage(errorCode: Int): String {
        val reason = when (errorCode) {
            -1 -> "发生未知错误，请稍后重试"
            -2 -> "无法解析官网地址，请检查网络后重试"
            -3 -> "页面要求的身份验证方式不受支持，请在官方页面自行完成"
            -4 -> "身份验证失败，请在官方页面自行完成登录"
            -5 -> "代理身份验证失败，如使用代理请检查设置后重试"
            -6 -> "无法连接到官网服务器，请检查网络后重试"
            -7 -> "网络连接中断，请稍后重试"
            -8 -> "连接超时，请检查网络后重试"
            -9 -> "页面重定向异常，请重试或打开官网入口"
            -10 -> "不支持的网址协议，已停止加载"
            -11 -> "安全连接握手失败，已停止加载"
            -12 -> "网址格式错误，无法打开该官方页面"
            -13 -> "本地文件访问被禁止"
            -14 -> "请求的文件不存在"
            -15 -> "请求过于频繁，请稍后重试"
            -16 -> "页面包含不安全的资源，已停止加载"
            else -> "无法完成加载，请检查网络或稍后重试"
        }
        return "网页加载失败：$reason。"
    }

    fun hostOf(url: String?): String? {
        val host = parse(url)?.host?.trim()?.lowercase(Locale.ROOT)
        return host?.takeIf { it.isNotEmpty() }?.removeSuffix(".")
    }

    fun schemeOf(url: String?): String? {
        val fromUri = parse(url)?.scheme
        val scheme = (fromUri ?: SCHEME_PATTERN.find(url?.trim().orEmpty())?.groupValues?.get(1))
            ?.trim()
            ?.lowercase(Locale.ROOT)
        return scheme?.takeIf { it.isNotEmpty() }
    }

    private fun parse(url: String?): URI? {
        if (url.isNullOrBlank()) return null
        return runCatching { URI(url.trim()) }.getOrNull()
    }

    private val SCHEME_PATTERN = Regex("^([A-Za-z][A-Za-z0-9+.-]*):")
}
