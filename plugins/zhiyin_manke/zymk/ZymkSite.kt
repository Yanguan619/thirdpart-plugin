package com.dsh.vbz.plugin.zymk

import java.net.URI
import java.net.URLEncoder
import java.util.Locale

/**
 * 知音漫客（zymk.cn）公开地址、官方域白名单与协议判断。
 *
 * 元数据只从 `www.zymk.cn` 的公开 SSR 页面与公开接口读取；阅读、登录和付费在应用内
 * WebView 打开官网页面完成。官方章节链接会 302/301 到同集团阅读域 `kanman.com`，
 * 因此主框架白名单同时包含 `zymk.cn` 与 `kanman.com` 及其子域；其他域名、内部地址
 * （about/data/blob）与所有非网页协议都留在应用内、不跳转。
 * `chapter-cover.yyhao.com` 只是官网公开封面 CDN，不作为主框架域名。
 */
object ZymkSite {
    const val HOME = "https://www.zymk.cn/"
    const val KANMAN_HOME = "https://www.kanman.com/"
    const val SEARCH_ENDPOINT = "https://www.zymk.cn/apinew/getsortlist/"
    const val SORT_ALL = "https://www.zymk.cn/sort/all.html"
    const val MOBILE_HOME = "https://m.zymk.cn/"
    const val COVER_CDN = "https://chapter-cover.yyhao.com/file/cover"

    private const val ZYMK_DOMAIN = "zymk.cn"
    private const val KANMAN_DOMAIN = "kanman.com"
    private val ID_PATTERN = Regex("""^[1-9]\d{0,8}$""")
    private val KANMAN_COMIC_ID_PATTERN = Regex("""^[1-9]\d{0,11}$""")
    private val KANMAN_FILE_PATTERN = Regex("""^[A-Za-z0-9][A-Za-z0-9._-]{0,80}$""")
    private val CHAPTER_IMAGE_HOSTS = listOf(
        "kaimanhua.com",
        "kanman.com",
        "yqmh.com",
        "mhxk.com",
        "mkzcdn.com"
    )

    /** 作品 ID 只接受 1–9 位、非 0 开头的数字，避免把任意路径拼进官网地址。 */
    fun isValidId(value: String?): Boolean = value != null && ID_PATTERN.matches(value)

    /** 公开搜索接口；`page` 从 1 开始。 */
    fun searchApi(query: String, page: Int = 1): String {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        return "$SEARCH_ENDPOINT?key=$encoded&page=${page.coerceAtLeast(1)}"
    }

    /** 作品详情 SSR 页。 */
    fun detail(id: String): String =
        if (isValidId(id)) "https://www.zymk.cn/$id/" else HOME

    /** 章节页；官网章节链接为相对路径 `{chapterId}.html`，落到 `/{comicId}/{chapterId}.html`。 */
    fun chapter(comicId: String, chapterId: String): String =
        if (isValidId(comicId) && isValidId(chapterId)) {
            "https://www.zymk.cn/$comicId/$chapterId.html"
        } else {
            detail(comicId)
        }

    /** kanman 作品页：用于读取 `#j_chapter_list` 锁定标记（不解析正文）。 */
    fun kanmanComicPage(comicId: String): String =
        if (KANMAN_COMIC_ID_PATTERN.matches(comicId)) "$KANMAN_HOME$comicId/" else KANMAN_HOME

    /** kanman 章节图片接口；`chapter_newid` 即章节 URL 去掉 `.html`。 */
    fun kanmanChapterApi(comicId: String, chapterFile: String): String {
        if (!KANMAN_COMIC_ID_PATTERN.matches(comicId)) return KANMAN_HOME
        val file = URLEncoder.encode(chapterFile, "UTF-8").replace("+", "%20")
        return "${KANMAN_HOME}api/getchapterinfov2?comic_id=$comicId&chapter_newid=$file"
    }

    /** kanman 章节文件名（不含 `.html`）合法性；用于 301 解析与接口参数。 */
    fun isValidKanmanFile(value: String?): Boolean =
        value != null && !value.contains("..") && KANMAN_FILE_PATTERN.matches(value)

    /** 章节图片只接受官方图片/阅读域 https 地址，并去掉不必要的认证信息。 */
    fun normalizeChapterImageUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        val candidate = when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://", ignoreCase = true) ->
                "https://" + value.removePrefix("http://")
            value.startsWith("https://", ignoreCase = true) -> value
            else -> return null
        }
        val parsed = parseUri(candidate) ?: return null
        if (parsed.scheme?.lowercase(Locale.ROOT) != "https") return null
        if (parsed.userInfo != null) return null
        val host = parsed.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
        if (CHAPTER_IMAGE_HOSTS.none { host == it || host.endsWith(".$it") }) return null
        val path = parsed.rawPath.orEmpty()
        if (path.isBlank() || path == "/") return null
        return candidate
    }

    /**
     * 图片 URL 的 `auth_key` 以 Unix 秒时间戳开头（如 `auth_key=1797665047-...`），
     * 实测约 1 小时有效；用于判断 403 时是否属于签名过期、可按需刷新后重试一次。
     */
    fun isExpiredChapterImageAuthKey(url: String?, nowMillis: Long = System.currentTimeMillis()): Boolean {
        if (url.isNullOrBlank()) return false
        val parsed = parseUri(url) ?: return false
        val query = parsed.rawQuery ?: return false
        val value = query.split('&')
            .firstOrNull { it.startsWith("auth_key=") }
            ?.substringAfter("auth_key=")
            ?: return false
        val expiresAtSec = value.substringBefore('-').toLongOrNull() ?: return false
        return expiresAtSec <= nowMillis / 1000L
    }

    /** 官网搜索页：`sort/all.html#关键词` 由官网脚本在客户端过滤，仅作应用内官网入口。 */
    fun officialSearch(query: String): String {
        val keyword = query.trim()
        if (keyword.isEmpty()) return HOME
        val encoded = URLEncoder.encode(keyword, "UTF-8").replace("+", "%20")
        return "$SORT_ALL#$encoded"
    }

    /**
     * 公开封面缩略图地址：`/file/cover/000/000/038.jpg-300x400`。
     * 只用于界面展示（Coil 关闭磁盘缓存），不请求章节图片。
     */
    fun cover(id: String?): String? {
        if (!isValidId(id)) return null
        val padded = id!!.padStart(9, '0')
        return "$COVER_CDN/${padded.substring(0, 3)}/${padded.substring(3, 6)}/${padded.substring(6)}.jpg-300x400"
    }

    /** 是否为同集团阅读域 kanman.com（含子域）。 */
    fun isKanmanHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val normalized = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        return normalized == KANMAN_DOMAIN || normalized.endsWith(".$KANMAN_DOMAIN")
    }

    /** 官方主框架域名：zymk.cn 与同集团阅读域 kanman.com（含子域）。 */
    fun isOfficialHost(host: String?): Boolean {
        if (host.isNullOrBlank()) return false
        val normalized = host.trim().trimEnd('.').lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        return normalized == ZYMK_DOMAIN ||
            normalized.endsWith(".$ZYMK_DOMAIN") ||
            isKanmanHost(normalized)
    }

    /**
     * 主框架白名单（收紧为纯官方域 http/https）：
     * - 仅允许 zymk.cn / kanman.com 及其子域（含 m.zymk.cn、activity.zymk.cn、
     *   www.kanman.com、m.kanman.com 等），用于跟随官网 302、章节阅读、登录与付费页面；
     * - about/data/blob 等网页内部地址不进入主框架导航，由 [blockedMessage] 给出可读提示；
     * - 其他协议（intent、weixin、alipays、tel、mailto、file、javascript 等）与站外域名
     *   一律拦截，不交给外部 App 或系统浏览器。
     *
     * about:blank 仅用于 WebView 销毁清理与内部占位，不通过本方法放行。
     */
    fun isAllowedInWebView(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val parsed = parseUri(url) ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        return isOfficialHost(parsed.host)
    }

    /** 插件主动打开 WebView 时只接受官方主框架地址，不接受 about/data/blob 等内部地址。 */
    fun isOfficialWebUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val parsed = parseUri(url) ?: return false
        val scheme = parsed.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        return isOfficialHost(parsed.host)
    }

    fun hostOf(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return parseUri(url)?.host?.takeIf { it.isNotBlank() }?.lowercase(Locale.ROOT)
    }

    /**
     * 被拦截时给用户的提示；只取 scheme/host，不回显完整链接与 query。
     * 站外 http(s) 与外部协议分开说明，避免把所有拦截都说成“需要外部应用”。
     */
    fun blockedMessage(url: String?): String {
        val parsed = if (url.isNullOrBlank()) null else parseUri(url)
        val scheme = parsed?.scheme?.lowercase(Locale.ROOT)
        if (scheme == "http" || scheme == "https") {
            val host = parsed?.host?.takeIf { it.isNotBlank() } ?: "未知站点"
            return "此链接不在知音漫客官方域名内（$host），已留在应用内，未跳转。请在官网页面阅读、登录或付费。"
        }
        if (scheme == "about" || scheme == "data" || scheme == "blob") {
            return "此链接是网页内部地址（$scheme），主框架不会打开；已留在当前页面。请从知音漫客官网页面继续。"
        }
        return "此链接需要外部应用（${scheme ?: "未知协议"}），已留在应用内，未跳转。"
    }

    private fun parseUri(raw: String): URI? = runCatching { URI(raw.trim()) }.getOrNull()
}
