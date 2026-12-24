package com.dsh.vbz.plugin.zymk

/**
 * 应用内 WebView 加载失败的中文提示。
 *
 * WebView 的 `WebResourceError.description` 是英文系统/Chromium 文案（如
 * `net::ERR_NAME_NOT_RESOLVED`），不直接展示给用户；按错误码映射为中文提示。
 * 错误码与 `android.webkit.WebViewClient.ERROR_*` 常量一致，这里保持纯 Kotlin，
 * 便于单测覆盖。
 */
object ZymkWebErrors {
    const val CODE_UNKNOWN = -1
    const val CODE_HOST_LOOKUP = -2
    const val CODE_UNSUPPORTED_AUTH_SCHEME = -3
    const val CODE_AUTHENTICATION = -4
    const val CODE_PROXY_AUTHENTICATION = -5
    const val CODE_CONNECT = -6
    const val CODE_IO = -7
    const val CODE_TIMEOUT = -8
    const val CODE_REDIRECT_LOOP = -9
    const val CODE_UNSUPPORTED_SCHEME = -10
    const val CODE_FAILED_SSL_HANDSHAKE = -11
    const val CODE_BAD_URL = -12
    const val CODE_FILE_NOT_FOUND = -13
    const val CODE_FILE_ACCESS = -14
    const val CODE_TOO_MANY_REQUESTS = -15
    const val CODE_UNSAFE_RESOURCE = -16

    /** 错误码到中文原因，不带结尾句号；未知错误使用中文兜底。 */
    fun reason(errorCode: Int): String = when (errorCode) {
        CODE_UNKNOWN -> "未知错误，请稍后重试"
        CODE_HOST_LOOKUP -> "域名解析失败，请检查网络后重试"
        CODE_UNSUPPORTED_AUTH_SCHEME -> "不支持的身份验证方式，请检查网络后重试"
        CODE_AUTHENTICATION -> "身份验证失败，请稍后重试"
        CODE_PROXY_AUTHENTICATION -> "代理身份验证失败，请检查网络设置"
        CODE_CONNECT -> "连接失败，请检查网络后重试"
        CODE_IO -> "读取中断，请稍后重试"
        CODE_TIMEOUT -> "连接超时，请稍后重试"
        CODE_REDIRECT_LOOP -> "重定向循环，已停止加载"
        CODE_UNSUPPORTED_SCHEME -> "不支持的协议，已停止加载"
        CODE_FAILED_SSL_HANDSHAKE -> "SSL 握手失败，无法建立安全连接"
        CODE_BAD_URL -> "URL 格式错误，无法加载"
        CODE_FILE_NOT_FOUND -> "文件不存在，无法加载"
        CODE_FILE_ACCESS -> "文件访问被拒绝，无法加载"
        CODE_TOO_MANY_REQUESTS -> "请求过多，请稍后重试"
        CODE_UNSAFE_RESOURCE -> "页面包含不安全的资源，已停止加载"
        else -> "未知错误，请稍后重试"
    }

    /** 主文档加载失败时展示的完整中文提示，不拼接英文 description。 */
    fun mainFrameError(errorCode: Int): String = "网页加载失败：${reason(errorCode)}。"

    /**
     * 主框架 HTTP 错误：404 与 5xx 走整页错误视图（带重试/官网首页）；
     * 403/429 由 WebPane 保留页面并用提示横幅，不调用这里。
     */
    fun httpStatus(code: Int): String = when {
        code == 404 -> "官方页面不存在（HTTP 404），可能内容已下架或地址有变化。请重试或回到官网首页。"
        code in 500..599 -> "站点暂时不可用（HTTP $code），请稍后重试。"
        else -> "官方页面返回 HTTP $code，请稍后重试。"
    }
}
