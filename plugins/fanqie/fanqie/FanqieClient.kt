package com.dsh.vbz.plugin.fanqie

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 一次匿名 HTTP GET 的结果；保留响应头用于识别站点的人机验证要求。 */
data class FanqieHttpResponse(
    val code: Int,
    val body: String,
    val finalUrl: String,
    val headers: Map<String, String> = emptyMap()
) {
    fun header(name: String): String? = headers.entries
        .firstOrNull { it.key.equals(name, ignoreCase = true) }
        ?.value
}

/** 可注入传输层：单测用夹具，不联网。生产默认 OkHttp，无 Cookie、无磁盘缓存。 */
interface FanqieTransport {
    suspend fun get(url: String): FanqieHttpResponse
}

/**
 * 匿名只读 OkHttp 传输层。
 *
 * - 只允许官方 `https://fanqienovel.com`；重定向逐跳复查，非官方目标直接停止；
 * - `CookieJar.NO_COOKIES`、不读/不共享 WebView Cookie、不附加任何登录态或设备标识；
 * - 不自动跟随重定向、不缓存到磁盘；响应体过大时拒绝读取；
 * - 站点返回 403/429/人机验证时原样交给上层降级，不重试绕过。
 */
class OkHttpFanqieTransport(
    private val client: OkHttpClient = defaultClient()
) : FanqieTransport {
    override suspend fun get(url: String): FanqieHttpResponse {
        var current = url.trim()
        if (!FanqieUrls.isOfficialPageUrl(current)) {
            throw IOException("只能访问番茄小说官方页面。")
        }
        var hop = 0
        while (true) {
            val response = executeOnce(current)
            if (response.code in 300..399) {
                val location = response.header("Location") ?: return response
                if (hop >= MAX_REDIRECTS) {
                    throw IOException("番茄小说官方页面重定向过多，已停止加载。")
                }
                val next = FanqieUrls.resolveOfficialRedirect(current, location)
                    ?: throw IOException("已阻止从番茄小说跳转到非官方地址。")
                current = next
                hop++
                continue
            }
            return response
        }
    }

    private suspend fun executeOnce(url: String): FanqieHttpResponse =
        suspendCancellableCoroutine { continuation ->
            val request = try {
                Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", BROWSER_USER_AGENT)
                    .header("Accept", "application/json, text/html;q=0.9")
                    .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
                    .header("Referer", FanqieUrls.homeUrl())
                    .build()
            } catch (_: IllegalArgumentException) {
                continuation.resumeWithException(IOException("请求地址无效，已停止加载。"))
                return@suspendCancellableCoroutine
            }
            val call = client.newCall(request)
            continuation.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        val declaredLength = res.body?.contentLength() ?: -1L
                        if (declaredLength > MAX_BODY_CHARS.toLong()) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(
                                    IOException("番茄小说响应超出只读插件限制，已停止读取。")
                                )
                            }
                            return
                        }
                        val body = try {
                            res.body?.string().orEmpty()
                        } catch (e: IOException) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(e)
                            }
                            return
                        }
                        if (body.length > MAX_BODY_CHARS) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(
                                    IOException("番茄小说响应超出只读插件限制，已停止读取。")
                                )
                            }
                            return
                        }
                        val headers = LinkedHashMap<String, String>()
                        for (name in res.headers.names()) {
                            headers[name.lowercase(Locale.ROOT)] = res.header(name).orEmpty()
                        }
                        if (continuation.isActive) {
                            continuation.resume(
                                FanqieHttpResponse(
                                    code = res.code,
                                    body = body,
                                    finalUrl = res.request.url.toString(),
                                    headers = headers
                                )
                            )
                        }
                    }
                }
            })
        }

    companion object {
        private const val MAX_BODY_CHARS = 4 * 1024 * 1024
        private const val MAX_REDIRECTS = 3
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private fun defaultClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .callTimeout(35, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .cookieJar(CookieJar.NO_COOKIES)
                .cache(null)
                .build()
        }
    }
}

/**
 * 番茄小说公开 H5 的最小只读客户端。
 *
 * 搜索、详情、目录与章节页全部匿名请求官方域名；遇到人机验证/登录/付费/锁定/
 * 字体混淆时返回明确失败原因和官方网页地址，由插件页降级到应用内官方 WebView。
 * 不访问第三方镜像/聚合接口，不绕过验证码，不导出/持久化任何正文。
 */
class FanqieClient(
    private val transport: FanqieTransport = OkHttpFanqieTransport()
) {
    suspend fun search(keyword: String): FanqieFetchResult<List<FanqieSearchResult>> =
        withContext(Dispatchers.IO) {
            val query = keyword.trim()
            val fallback = FanqieUrls.searchPageUrl(query)
            if (query.isEmpty()) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PARSE_ERROR,
                    "请输入书名或作者。",
                    fallback
                )
            }
            if (query.length > MAX_KEYWORD_LENGTH) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PARSE_ERROR,
                    "关键词过长，请缩短后再搜索。",
                    fallback
                )
            }
            val response = try {
                transport.get(FanqieUrls.searchApiUrl(query))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.NETWORK_ERROR,
                    "无法连接番茄小说，请检查网络后重试。",
                    fallback
                )
            }
            commonFailure(response, fallback)?.let { return@withContext it }

            val parsed = FanqieParser.parseSearchResponse(response.body)
                ?: return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PARSE_ERROR,
                    "搜索接口返回内容无法解析，可能站点已改版。可在应用内官方网页搜索。",
                    fallback
                )
            if (parsed.code != 0 && parsed.code != CODE_NO_RESULT) {
                val detail = parsed.message.ifBlank {
                    "番茄小说返回错误码 ${parsed.code}，暂时无法搜索。"
                }
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PARSE_ERROR,
                    "$detail 可在应用内官方网页搜索。",
                    fallback
                )
            }
            FanqieFetchResult.Success(parsed.results)
        }

    suspend fun bookDetail(bookId: String): FanqieFetchResult<FanqieBookDetail> =
        withContext(Dispatchers.IO) {
            val fallback = if (FanqieUrls.isValidId(bookId)) {
                FanqieUrls.bookPageUrl(bookId)
            } else {
                FanqieUrls.homeUrl()
            }
            if (!FanqieUrls.isValidId(bookId)) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PARSE_ERROR,
                    "作品地址无效。",
                    fallback
                )
            }
            val response = try {
                transport.get(FanqieUrls.bookInfoApiUrl(bookId))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.NETWORK_ERROR,
                    "无法连接番茄小说，请检查网络后重试。",
                    fallback
                )
            }
            commonFailure(response, fallback)?.let { return@withContext it }
            val detail = FanqieParser.parseBookDetailResponse(response.body, bookId)
                ?: return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PARSE_ERROR,
                    "作品详情暂时无法解析，可能作品已下架或站点已改版。可在应用内官方网页查看。",
                    fallback
                )
            FanqieFetchResult.Success(detail)
        }

    suspend fun chapters(bookId: String): FanqieFetchResult<List<FanqieVolume>> =
        withContext(Dispatchers.IO) {
            val fallback = if (FanqieUrls.isValidId(bookId)) {
                FanqieUrls.bookPageUrl(bookId)
            } else {
                FanqieUrls.homeUrl()
            }
            if (!FanqieUrls.isValidId(bookId)) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PARSE_ERROR,
                    "作品地址无效。",
                    fallback
                )
            }
            val response = try {
                transport.get(FanqieUrls.directoryApiUrl(bookId))
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.NETWORK_ERROR,
                    "无法连接番茄小说，请检查网络后重试。",
                    fallback
                )
            }
            commonFailure(response, fallback)?.let { return@withContext it }
            val volumes = FanqieParser.parseCatalogResponse(response.body)
                ?: return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PARSE_ERROR,
                    "目录页暂时无法解析，可能站点已改版。可在应用内官方网页查看目录。",
                    fallback
                )
            FanqieFetchResult.Success(volumes)
        }

    /**
     * 读取用户主动打开的公开章节页。
     *
     * 官方阅读页的正文当前带字体混淆私用区字符（见 FANQIE_PLUGIN_REPORT.md），
     * 这里检测到后返回 CONTENT_OBFUSCATED 并保留官方阅读页地址，由界面降级到
     * 应用内官方 WebView；只有页面返回无混淆纯文本时才交给原生阅读页。
     */
    suspend fun chapterContent(itemId: String): FanqieFetchResult<FanqieChapterContent> =
        withContext(Dispatchers.IO) {
            if (!FanqieUrls.isValidId(itemId)) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PARSE_ERROR,
                    "章节地址无效。",
                    FanqieUrls.homeUrl()
                )
            }
            val url = FanqieUrls.readerUrl(itemId)
            val response = try {
                transport.get(url)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.NETWORK_ERROR,
                    "无法连接番茄小说，请检查网络后重试。",
                    url
                )
            }
            commonFailure(response, url)?.let { return@withContext it }

            val page = FanqieParser.parseReaderPage(response.body)
                ?: return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PARSE_ERROR,
                    "章节页暂时无法解析，可能章节已下架或站点已改版。可在应用内官方网页查看。",
                    url
                )
            if (page.locked || page.paid) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PAYWALL,
                    "本章为锁定或付费章节，请在应用内番茄官方网页登录后查看；" +
                        "VBZ 不绕过登录、付费或验证码。",
                    url
                )
            }
            if (page.obfuscated) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.CONTENT_OBFUSCATED,
                    "番茄官方网页对正文做了字体混淆，VBZ 不绕过站点反爬限制；" +
                        "本章请在应用内官方网页阅读。",
                    url
                )
            }
            if (page.blocks.isEmpty()) {
                return@withContext FanqieFetchResult.Failure(
                    FanqieFailureReason.PARSE_ERROR,
                    "本章暂无可用正文，可在应用内官方网页查看。",
                    url
                )
            }
            FanqieFetchResult.Success(
                FanqieChapterContent(
                    title = page.title.ifBlank { "章节正文" },
                    blocks = page.blocks,
                    sourceUrl = url
                )
            )
        }

    private fun commonFailure(
        response: FanqieHttpResponse,
        fallback: String
    ): FanqieFetchResult.Failure? {
        if (response.code == 429) {
            return FanqieFetchResult.Failure(
                FanqieFailureReason.RATE_LIMITED,
                "番茄小说暂时限制了请求频率（HTTP 429），请稍后重试。",
                fallback
            )
        }
        if (response.code == 403) {
            return FanqieFetchResult.Failure(
                FanqieFailureReason.ACCESS_BLOCKED,
                "番茄小说拒绝了直接访问（HTTP 403，可能需要登录或人机验证）。请在应用内官方网页自行处理。",
                fallback
            )
        }
        if (response.header("bdturing-verify").notNullOrBlank() ||
            response.header("x-vc-bdturing-parameters").notNullOrBlank()
        ) {
            return FanqieFetchResult.Failure(
                FanqieFailureReason.CAPTCHA_REQUIRED,
                "番茄小说要求先完成人机验证（滑块），VBZ 不绕过验证。请在应用内官方网页自行完成验证后继续。",
                fallback
            )
        }
        if (response.code !in 200..299) {
            return FanqieFetchResult.Failure(
                FanqieFailureReason.SERVER_ERROR,
                "番茄小说返回 HTTP ${response.code}，请稍后重试。",
                fallback
            )
        }
        if (response.finalUrl.contains("/passport/", ignoreCase = true) ||
            response.finalUrl.contains("/login", ignoreCase = true)
        ) {
            return FanqieFetchResult.Failure(
                FanqieFailureReason.LOGIN_REQUIRED,
                "番茄小说要求登录后继续。请在应用内官方网页使用自己的账号登录；" +
                    "VBZ 不代填账号、验证码或共享会话。",
                fallback
            )
        }
        if (response.body.isBlank()) {
            return FanqieFetchResult.Failure(
                FanqieFailureReason.PARSE_ERROR,
                "番茄小说返回了空内容，可能站点限制了直接访问。可在应用内官方网页继续。",
                fallback
            )
        }
        return null
    }

    private fun String?.notNullOrBlank(): Boolean = !this.isNullOrBlank()

    private companion object {
        const val MAX_KEYWORD_LENGTH = 80
        const val CODE_NO_RESULT = -5
    }
}
