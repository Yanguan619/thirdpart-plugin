package com.dsh.vbz.plugin.comic

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * 把站点/网络异常转成可读的中文提示。
 *
 * 站点应优先抛 [ComicReaderException] 自定义文案；其余常见弱网/连接异常由这里兜底，
 * 避免把英文堆栈直接展示给用户。取消异常（CancellationException）不应传入这里。
 */
object ComicErrorMapper {
    fun message(
        error: Throwable,
        fallback: String = "加载失败，请稍后重试"
    ): String {
        if (error is ComicReaderException) {
            return error.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
        }
        return when (error) {
            is SocketTimeoutException -> "网络请求超时，请检查网络后重试"
            is UnknownHostException -> "无法连接网络，请检查网络后重试"
            is ConnectException -> "网络连接失败，请检查网络后重试"
            is IOException -> "网络异常或连接中断，请检查网络后重试"
            else -> fallback
        }
    }
}
