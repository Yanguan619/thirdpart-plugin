package com.dsh.vbz.plugin.tencentcomic

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Locale

/**
 * 腾讯动漫原生阅读/官方 WebView 的域名与协议边界。
 *
 * 所有判断都基于 [HttpUrl] 解析结果（host 不含 userinfo），因此
 * `https://ac.qq.com@evil.example/`、`ac.qq.com.evil.example` 这类相似域会被拒绝。
 */
object TencentComicWebPolicy {
    /** 公开 PC 站点与章节/购买/登录回跳页所在官方域。 */
    const val PAGE_HOST = "ac.qq.com"

    /** 章节图片 CDN（2026-12-20 匿名抽样 249 张图片全部来自该域）。 */
    const val IMAGE_HOST = "manhua.acimg.cn"

    /**
     * WebView 主框架额外允许的腾讯官方登录/支付域：
     * - `graph.qq.com`、`open.weixin.qq.com`：公开 ac.base.js 中 QQ/微信 OAuth 登录地址；
     * - `pay.qq.com`、`wx.tenpay.com`：QQ/微信支付（真机登录/购买待确认项，见报告）；
     * - `ptlogin2.qq.com` / `xui.ptlogin2.qq.com`：QQ 登录弹层可能使用的官方域。
     * 其它第三方域一律拦截，不离开应用。
     */
    private val AUTH_PAY_HOSTS = setOf(
        "graph.qq.com",
        "open.weixin.qq.com",
        "pay.qq.com",
        "qpay.qq.com",
        "wx.tenpay.com",
        "ptlogin2.qq.com",
        "xui.ptlogin2.qq.com",
        "ssl.ptlogin2.qq.com"
    )

    private val AUTH_PAY_SUFFIX_HOSTS = setOf(
        "tenpay.com"
    )

    const val DESKTOP_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    const val IMAGE_REFERER = "https://ac.qq.com/"

    /** 章节页/详情页/搜索页只允许官方 PC 域 https 地址。 */
    fun isAllowedPageUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.scheme == "https" && parsed.port == 443 && isAllowedPageHost(parsed.host)
    }

    /** 图片只允许官方 CDN 的 https 地址（不跟随跳转，见 TencentComicClient）。 */
    fun isAllowedImageUrl(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.scheme == "https" && parsed.port == 443 && isAllowedImageHost(parsed.host)
    }

    fun isAllowedPageHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase(Locale.ROOT) ?: return false
        if (normalized.isEmpty()) return false
        return normalized == PAGE_HOST || normalized.endsWith(".$PAGE_HOST")
    }

    fun isAllowedImageHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase(Locale.ROOT) ?: return false
        return normalized == IMAGE_HOST
    }

    /** WebView 主框架（http/https）官方域白名单。 */
    fun isAllowedWebHost(host: String?): Boolean {
        val normalized = host?.trim()?.lowercase(Locale.ROOT) ?: return false
        if (normalized.isEmpty()) return false
        if (isAllowedPageHost(normalized)) return true
        if (normalized in AUTH_PAY_HOSTS) return true
        return AUTH_PAY_SUFFIX_HOSTS.any { suffix ->
            normalized == suffix || normalized.endsWith(".$suffix")
        }
    }

    /**
     * 只接受常见位图魔数（JPEG/PNG/WebP/GIF），拒绝把 HTML 错误页/风控页当图片返回。
     */
    fun looksLikeImage(bytes: ByteArray): Boolean {
        if (bytes.size < 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        if (b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF) return true
        if (b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47) return true
        if (b0 == 0x47 && b1 == 0x49 && b2 == 0x46 && b3 == 0x38) return true
        if (bytes.size >= 12 &&
            b0 == 0x52 && b1 == 0x49 && b2 == 0x46 && b3 == 0x46 &&
            (bytes[8].toInt() and 0xFF) == 0x57 &&
            (bytes[9].toInt() and 0xFF) == 0x45 &&
            (bytes[10].toInt() and 0xFF) == 0x42 &&
            (bytes[11].toInt() and 0xFF) == 0x50
        ) {
            return true
        }
        return false
    }

    fun parseUrl(url: String): HttpUrl? = url.toHttpUrlOrNull()
}
