package com.dsh.vbz.plugin.kuaikan

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * 快看漫画官方章节页客户端。
 *
 * - 只在用户打开某个未锁定章节时请求一次官方 H5 页面；
 * - 不携带 Cookie/Authorization，不绕登录、付费或验证码；
 * - 页面只取公开内嵌数据（Nuxt 载荷）中的图片地址，不在磁盘缓存 HTML 或图片；
 * - 签名图片地址带时效，因此这里不做页面级长期缓存，避免复用过期签名。
 */
class KuaikanChapterClient {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .cookieJar(CookieJar.NO_COOKIES)
        .build()

    private val requestLock = Mutex()
    private var lastRequestNanos = 0L

    suspend fun chapter(comicId: Long): KuaikanChapterPayload = withContext(Dispatchers.IO) {
        if (comicId <= 0L) throw KuaikanException("章节 ID 无效")
        requestLock.withLock {
            throttle()
            val request = Request.Builder()
                .url(KuaikanSite.chapterPageUrl(comicId))
                .get()
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .header("User-Agent", KuaikanSite.USER_AGENT)
                .build()
            val html = try {
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw KuaikanException(KuaikanErrors.http("章节页面", response.code))
                    }
                    response.body?.string()
                }
            } catch (e: KuaikanException) {
                throw e
            } catch (_: SocketTimeoutException) {
                throw KuaikanException(KuaikanErrors.timeout("章节页面"))
            } catch (_: UnknownHostException) {
                throw KuaikanException(KuaikanErrors.unreachable("章节页面"))
            } catch (_: IOException) {
                throw KuaikanException(KuaikanErrors.interrupted("章节页面"))
            }
            if (html.isNullOrBlank()) {
                throw KuaikanException(KuaikanErrors.empty("章节页面"))
            }
            KuaikanChapterParser.parse(html)
        }
    }

    private suspend fun throttle() {
        val gapMillis = MIN_REQUEST_INTERVAL_MILLIS -
            (System.nanoTime() - lastRequestNanos) / 1_000_000L
        if (lastRequestNanos > 0L && gapMillis > 0L) {
            delay(gapMillis)
        }
        lastRequestNanos = System.nanoTime()
    }

    private companion object {
        const val MIN_REQUEST_INTERVAL_MILLIS = 1_200L
    }
}
