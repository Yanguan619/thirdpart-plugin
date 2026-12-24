package com.dsh.vbz.plugin.kuaikan

import android.webkit.WebViewClient

/**
 * 将 WebView 主文档错误码映射为中文提示，避免把系统/Chromium 的英文
 * error.description 直接展示给用户。未知错误统一使用中文兜底。
 */
object KuaikanWebErrors {
    fun message(errorCode: Int): String = when (errorCode) {
        WebViewClient.ERROR_HOST_LOOKUP -> "无法解析服务器地址，请检查网络后重试。"
        WebViewClient.ERROR_CONNECT -> "无法连接服务器，请检查网络后重试。"
        WebViewClient.ERROR_TIMEOUT -> "连接超时，请检查网络后重试。"
        WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "安全连接校验失败，已停止加载以保护连接。"
        WebViewClient.ERROR_IO -> "网络连接中断，请稍后重试。"
        WebViewClient.ERROR_PROXY_AUTHENTICATION,
        WebViewClient.ERROR_AUTHENTICATION,
        WebViewClient.ERROR_UNSUPPORTED_AUTH_SCHEME -> "页面认证失败，请稍后重试。"
        WebViewClient.ERROR_REDIRECT_LOOP -> "页面重定向次数过多，已停止加载。"
        WebViewClient.ERROR_UNSUPPORTED_SCHEME,
        WebViewClient.ERROR_BAD_URL -> "网页地址无法打开，请检查后重试。"
        WebViewClient.ERROR_FILE,
        WebViewClient.ERROR_FILE_NOT_FOUND -> "页面文件不存在或无法读取。"
        WebViewClient.ERROR_TOO_MANY_REQUESTS -> "请求过于频繁，请稍后再试。"
        WebViewClient.ERROR_UNSAFE_RESOURCE -> "页面资源加载被阻止，请重试。"
        else -> "页面暂时无法打开，请检查网络后重试。"
    }
}
