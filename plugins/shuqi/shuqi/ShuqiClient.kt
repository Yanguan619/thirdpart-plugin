package com.dsh.vbz.plugin.shuqi

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 一次匿名只读 HTTP 响应；不包含 Cookie、账号或任何会话信息。 */
data class ShuqiHttpResponse(
    val code: Int,
    val body: String,
    val finalUrl: String = "",
    val location: String? = null
)

/**
 * 可注入的匿名传输层，测试用假实现提供离线夹具。
 * 实现不得附加 Cookie / Authorization / 登录态；生产实现显式使用 NO_COOKIES。
 */
interface ShuqiTransport {
    suspend fun get(url: String): ShuqiHttpResponse
    suspend fun post(url: String, body: String, contentType: String): ShuqiHttpResponse
}

/**
 * 默认 OkHttp 传输：
 * - 无 CookieJar、无磁盘缓存、不重试、不自动跟随重定向（手动逐跳并校验官方域名）；
 * - 只发送浏览器 UA / Accept / Accept-Language，不发送 Referer、Cookie、Authorization；
 * - 取消协程时取消底层 OkHttp Call。
 */
class OkHttpShuqiTransport(
    private val client: OkHttpClient = defaultClient()
) : ShuqiTransport {
    override suspend fun get(url: String): ShuqiHttpResponse {
        var current = url.trim()
        var hop = 0
        while (true) {
            if (!ShuqiUrls.isOfficialApiUrl(current)) throw IOException("非官方书旗接口地址")
            val response = executeOnce(current, method = "GET", body = null, contentType = null)
            if (response.code in 300..399) {
                val location = response.location?.takeIf { it.isNotBlank() }
                    ?: return response
                if (hop >= MAX_REDIRECTS) throw IOException("官方页面重定向过多")
                val next = ShuqiUrls.resolveUrl(current, location)
                    ?: throw IOException("无法解析官方重定向地址")
                if (!ShuqiUrls.isOfficialApiUrl(next)) throw IOException("已阻止跳转到非官方地址")
                current = next
                hop++
                continue
            }
            return response
        }
    }

    override suspend fun post(url: String, body: String, contentType: String): ShuqiHttpResponse {
        if (!ShuqiUrls.isOfficialApiUrl(url)) throw IOException("非官方书旗接口地址")
        return executeOnce(url.trim(), method = "POST", body = body, contentType = contentType)
    }

    private suspend fun executeOnce(
        url: String,
        method: String,
        body: String?,
        contentType: String?
    ): ShuqiHttpResponse = suspendCancellableCoroutine { continuation ->
        val requestBuilder = try {
            Request.Builder()
                .url(url)
                .header("User-Agent", BROWSER_USER_AGENT)
                .header("Accept", "application/json,text/plain;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
        } catch (e: IllegalArgumentException) {
            continuation.resumeWithException(IOException("请求地址无效", e))
            return@suspendCancellableCoroutine
        }
        if (method == "POST") {
            val type = (contentType ?: "application/json").toMediaType()
            requestBuilder.post((body ?: "").toRequestBody(type))
        } else {
            requestBuilder.get()
        }
        val call = client.newCall(requestBuilder.build())
        continuation.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                if (call.isCanceled()) {
                    continuation.cancel()
                } else {
                    continuation.resumeWithException(e)
                }
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { res ->
                    val bodyText = try {
                        val contentLength = res.body?.contentLength() ?: 0L
                        if (contentLength > MAX_BODY_BYTES) {
                            throw IOException("响应体积超出限制")
                        }
                        val bytes = res.body?.bytes() ?: ByteArray(0)
                        if (bytes.size > MAX_BODY_BYTES) throw IOException("响应体积超出限制")
                        bytes.toString(Charsets.UTF_8)
                    } catch (e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                        return
                    }
                    if (continuation.isActive) {
                        continuation.resume(
                            ShuqiHttpResponse(
                                code = res.code,
                                body = bodyText,
                                finalUrl = res.request.url.toString(),
                                location = res.header("Location")
                            )
                        )
                    }
                }
            }
        })
    }

    companion object {
        private const val MAX_REDIRECTS = 3
        private const val MAX_BODY_BYTES = 8L * 1024L * 1024L
        const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(40, TimeUnit.SECONDS)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }
}

/**
 * 书旗小说原生只读客户端。
 *
 * 只调用书旗官方公开 H5 JSON 端点：
 * - 搜索：read.xiaoshuo1-sm.com 官方搜索接口（匿名 uid 8000000，不携带 Cookie）；
 * - 详情：content.shuqireader.com/openapi/book/info（签名只用公开 H5 前端常量）；
 * - 目录：content.shuqireader.com/openapi/book/chapterlist；
 * - 正文：仅对目录明确标记免费且非锁定的章节，GET 官方返回的 freeContUrlPrefix 地址。
 *
 * 不调用登录、支付、会员、购买、验证码、书签同步接口；不尝试绕过 403/429/验证页；
 * 任何锁定/登录/付费/验证码/解析失败都返回可读错误并给出官方网页兜底地址。
 */
class ShuqiClient(
    private val transport: ShuqiTransport = OkHttpShuqiTransport(),
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000L }
) {
    suspend fun search(rawQuery: String): ShuqiFetchResult<List<ShuqiSearchResult>> {
        val keyword = rawQuery.trim()
        val fallback = ShuqiUrls.searchPageUrl(keyword)
        if (keyword.isEmpty()) {
            return ShuqiFetchResult.Failure(
                ShuqiFailureReason.PARSE_ERROR,
                "请输入书名或作者。",
                fallback
            )
        }
        if (keyword.length > MAX_QUERY_LENGTH) {
            return ShuqiFetchResult.Failure(
                ShuqiFailureReason.PARSE_ERROR,
                "关键词过长，请缩短后再搜索。",
                fallback
            )
        }
        val url = ShuqiUrls.searchApiUrl(keyword, nowSeconds())
        return request(
            fallback = fallback,
            requestedUrl = url,
            isAllowedFinalUrl = { ShuqiUrls.isOfficialApiUrl(it) },
            call = { transport.get(url) }
        ) { response ->
            val results = ShuqiParser.parseSearch(response.body)
            val message = ShuqiParser.errorMessage(response.body)
            when {
                results == null -> ShuqiFetchResult.Failure(
                    ShuqiFailureReason.PARSE_ERROR,
                    "搜索结果暂时无法解析，可能站点已改版。可在应用内官方网页中搜索。",
                    fallback
                )
                results.isEmpty() && message != null -> ShuqiFetchResult.Failure(
                    ShuqiFailureReason.PARSE_ERROR,
                    "书旗小说搜索暂时不可用：$message。可在应用内官方网页中搜索。",
                    fallback
                )
                else -> ShuqiFetchResult.Success(results)
            }
        }
    }

    suspend fun bookDetail(id: Long): ShuqiFetchResult<ShuqiBookDetail> {
        val fallback = ShuqiUrls.coverPageUrl(id)
        if (id <= 0) {
            return ShuqiFetchResult.Failure(
                ShuqiFailureReason.PARSE_ERROR,
                "作品编号无效。",
                fallback
            )
        }
        val timestamp = nowSeconds()
        val url = ShuqiUrls.bookInfoUrl()
        val body = buildJsonObject {
            put("user_id", ShuqiUrls.ANONYMOUS_USER_ID)
            put("bookId", id)
            put("timestamp", timestamp)
            put("sign", ShuqiUrls.bookInfoSign(id, timestamp))
            put("platform", 0)
            put("needFreeStack", 1)
        }.toString()
        return request(
            fallback = fallback,
            requestedUrl = url,
            isAllowedFinalUrl = { ShuqiUrls.isOfficialApiUrl(it) },
            call = { transport.post(url, body, "application/json") }
        ) { response ->
            val detail = ShuqiParser.parseBookDetail(response.body, id)
            if (detail == null) {
                val message = ShuqiParser.errorMessage(response.body)
                ShuqiFetchResult.Failure(
                    ShuqiFailureReason.PARSE_ERROR,
                    "作品详情暂时无法读取" +
                        (message?.let { "：$it" } ?: "，可能站点已改版") +
                        "。可在应用内官方网页中查看。",
                    fallback
                )
            } else if (detail.hidden || !detail.readable) {
                ShuqiFetchResult.Failure(
                    ShuqiFailureReason.ACCESS_BLOCKED,
                    "该作品当前限制了直接访问或阅读。请在应用内官方网页中查看。",
                    fallback
                )
            } else {
                ShuqiFetchResult.Success(detail)
            }
        }
    }

    suspend fun chapters(
        bookId: Long,
        freeStack: Int? = null
    ): ShuqiFetchResult<ShuqiCatalog> {
        val fallback = ShuqiUrls.catalogPageUrl(bookId)
        if (bookId <= 0) {
            return ShuqiFetchResult.Failure(
                ShuqiFailureReason.PARSE_ERROR,
                "作品编号无效。",
                fallback
            )
        }
        val url = ShuqiUrls.chapterListApiUrl(bookId, nowSeconds())
        return request(
            fallback = fallback,
            requestedUrl = url,
            isAllowedFinalUrl = { ShuqiUrls.isOfficialApiUrl(it) },
            call = { transport.get(url) }
        ) { response ->
            val catalog = ShuqiParser.parseCatalog(response.body, bookId, freeStack)
            if (catalog == null) {
                val message = ShuqiParser.errorMessage(response.body)
                ShuqiFetchResult.Failure(
                    ShuqiFailureReason.PARSE_ERROR,
                    "目录暂时无法读取" +
                        (message?.let { "：$it" } ?: "，可能站点已改版") +
                        "。可在应用内官方网页中查看目录。",
                    fallback
                )
            } else {
                ShuqiFetchResult.Success(catalog)
            }
        }
    }

    suspend fun chapterContent(
        bookId: Long,
        chapter: ShuqiChapter
    ): ShuqiFetchResult<ShuqiChapterContent> {
        val fallback = ShuqiUrls.readerPageUrl(bookId, chapter.id)
        if (chapter.locked || chapter.contentUrl.isNullOrBlank()) {
            return ShuqiFetchResult.Failure(
                ShuqiFailureReason.LOCKED,
                "本章需要登录、购买或会员权限，请在应用内书旗官方网页中阅读；VBZ 不绕过锁定内容。",
                fallback
            )
        }
        val url = chapter.contentUrl.trim()
        if (!ShuqiUrls.isOfficialContentUrl(url)) {
            return ShuqiFetchResult.Failure(
                ShuqiFailureReason.ACCESS_BLOCKED,
                "只能读取书旗官方公开免费章节。",
                fallback
            )
        }
        return request(
            fallback = fallback,
            requestedUrl = url,
            isAllowedFinalUrl = { ShuqiUrls.isOfficialContentUrl(it) },
            call = { transport.get(url) }
        ) { response ->
            val content = ShuqiParser.parseChapterContent(
                body = response.body,
                title = chapter.title,
                sourceUrl = url
            )
            if (content == null) {
                val message = ShuqiParser.errorMessage(response.body)
                val loginLike = message?.let(::looksLikeLockedMessage) == true
                val reason = if (loginLike) ShuqiFailureReason.LOGIN_REQUIRED else ShuqiFailureReason.PARSE_ERROR
                ShuqiFetchResult.Failure(
                    reason,
                    if (loginLike) {
                        "本章需要登录、购买或会员权限。请在应用内官方网页中处理；VBZ 不绕过锁定内容。"
                    } else {
                        "章节正文暂时无法读取：页面可能要求登录、购买，或站点已改版。可在应用内官方网页中打开本章查看。"
                    },
                    fallback
                )
            } else {
                ShuqiFetchResult.Success(content)
            }
        }
    }

    private suspend fun <T> request(
        fallback: String,
        requestedUrl: String,
        isAllowedFinalUrl: (String?) -> Boolean,
        call: suspend () -> ShuqiHttpResponse,
        parse: (ShuqiHttpResponse) -> ShuqiFetchResult<T>
    ): ShuqiFetchResult<T> {
        val response = try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            return ShuqiFetchResult.Failure(
                ShuqiFailureReason.NETWORK_ERROR,
                "无法连接书旗小说，请检查网络后重试。",
                fallback
            )
        } catch (_: Exception) {
            return ShuqiFetchResult.Failure(
                ShuqiFailureReason.NETWORK_ERROR,
                "读取书旗小说时发生网络异常，请稍后重试。",
                fallback
            )
        }
        val finalUrl = response.finalUrl.ifBlank { requestedUrl }
        if (!isAllowedFinalUrl(finalUrl)) {
            return ShuqiFetchResult.Failure(
                ShuqiFailureReason.ACCESS_BLOCKED,
                "请求跳转到了非书旗官方页面，已停止读取。",
                fallback
            )
        }
        return when {
            response.code == 403 -> ShuqiFetchResult.Failure(
                ShuqiFailureReason.ACCESS_BLOCKED,
                "站点拒绝了直接访问（HTTP 403，可能需要登录或人机验证）。请在应用内官方网页中自行处理；VBZ 不会绕过验证。",
                fallback
            )
            response.code == 429 -> ShuqiFetchResult.Failure(
                ShuqiFailureReason.RATE_LIMITED,
                "站点返回 HTTP 429，暂时限制了请求频率。请稍后重试。",
                fallback
            )
            response.code !in 200..299 -> ShuqiFetchResult.Failure(
                ShuqiFailureReason.SERVER_ERROR,
                "书旗小说返回 HTTP ${response.code}，请稍后重试。",
                fallback
            )
            looksLikeChallenge(response.body) -> ShuqiFetchResult.Failure(
                ShuqiFailureReason.ACCESS_BLOCKED,
                "书旗小说返回了人机验证页面。请在应用内官方网页中自行完成验证；VBZ 不会绕过验证。",
                fallback
            )
            else -> parse(response)
        }
    }

    private fun looksLikeChallenge(body: String): Boolean {
        if (body.contains("bixi.alicdn.com/punish", ignoreCase = true)) return true
        if (body.contains("rgv587_flag", ignoreCase = true)) return true
        if (body.contains("x5secdata", ignoreCase = true)) return true
        if (body.length <= CHALLENGE_SCAN_LIMIT &&
            (body.contains("人机验证") || body.contains("访问过于频繁") || body.contains("验证码"))
        ) {
            return true
        }
        return false
    }

    private fun looksLikeLockedMessage(message: String): Boolean {
        return LOCKED_MESSAGE_MARKERS.any { message.contains(it) }
    }

    private companion object {
        const val MAX_QUERY_LENGTH = 80
        const val CHALLENGE_SCAN_LIMIT = 2000
        val LOCKED_MESSAGE_MARKERS = listOf(
            "登录",
            "购买",
            "订阅",
            "会员",
            "付费",
            "支付",
            "余额",
            "权限",
            "验证码",
            "人机验证"
        )
    }
}
