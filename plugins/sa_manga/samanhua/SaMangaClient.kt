package com.dsh.vbz.plugin.samanhua

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 飒漫画公开元数据与图片客户端（匿名、无 Cookie、无登录态）。
 *
 * - 元数据：`http://www.samanhua.com` 的公开 SSR 页面与公开推荐 JSON；搜索走公开 H5 签名；
 * - 图片：只请求 `chapterImageList` 给出的官方图源（`mhpic.isamanhua.com` / `mhpic.cnmanhua.com`）；
 * - 显式 `CookieJar.NO_COOKIES`，不发送 Cookie/Authorization/Referer，不读取 WebView 登录态；
 * - 不落盘：没有 OkHttp 磁盘缓存，没有图片磁盘缓存；推荐目录仅进程内短期缓存；
 * - 不跟随站外重定向：元数据仅手动跟随同域最多 2 跳；图片不跟随重定向；
 * - 元数据请求之间至少间隔 [MIN_METADATA_INTERVAL_MILLIS]，失败不自动重试、不轮换设备标识。
 */
class SaMangaClient(
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val nonceFactory: () -> String = { SaMangaSigner.nonce() },
    deviceId: String = SaMangaSigner.newDeviceId(),
    private val userAgent: String = SaMangaSite.USER_AGENT
) : SaMangaRemote {
    private val deviceId: String = deviceId
    private val metadataClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val imageClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS)
        .cookieJar(CookieJar.NO_COOKIES)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val throttleLock = Mutex()
    private var lastMetadataNanos: Long = 0L

    private val discoverLock = Mutex()
    @Volatile
    private var discoverCache: List<SaMangaSearchResult>? = null
    @Volatile
    private var discoverCacheAt: Long = 0L

    // ---------- 搜索（公开 H5 签名） ----------

    suspend fun search(keyword: String, pageSize: Int = DEFAULT_PAGE_SIZE, pageNum: Int = 1): SaMangaSearchPage {
        val query = keyword.trim()
        if (query.isEmpty()) throw SaMangaException("请输入作品名、作者或作品链接")
        val size = pageSize.coerceIn(1, 20)
        val page = pageNum.coerceAtLeast(1)
        val url = (SaMangaSite.BASE_URL + SaMangaSite.SEARCH_PATH).toHttpUrl().newBuilder()
            .addQueryParameter("keyWord", query)
            .addQueryParameter("pageSize", size.toString())
            .addQueryParameter("pageNum", page.toString())
            .build()
        val timeStamp = clock()
        val nonce = nonceFactory()
        val signed = SaMangaSigner.signSearch(
            keyword = query,
            pageSize = size,
            pageNum = page,
            timeStamp = timeStamp,
            nonce = nonce,
            deviceId = deviceId
        )
        val headers = mapOf(
            "client" to "web-kumanhua-pc",
            "timeStamp" to signed.timeStamp.toString(),
            "nonce" to signed.nonce,
            "sign" to signed.sign,
            "telDeviceNo" to signed.telDeviceNo,
            "Accept" to "application/json, text/plain, */*"
        )
        val body = metadataGet(url.toString(), headers, label = "搜索服务")
        return withContext(Dispatchers.IO) { SaMangaParser.parseSearch(body, size, page) }
    }

    // ---------- 详情 / 章节 ----------

    suspend fun detail(rawId: String): SaMangaDetail {
        val id = SaMangaSite.normalizeComicId(rawId) ?: throw SaMangaException("作品编号无效")
        val body = metadataGet(SaMangaSite.detailUrl(id), label = "作品详情")
        if (looksLikeErrorPage(body)) {
            throw SaMangaException("官网详情页暂时异常，请稍后重试或在官方页面查看")
        }
        return withContext(Dispatchers.IO) { SaMangaParser.parseDetail(body, id) }
    }

    override suspend fun chapterContent(comicId: String, chapterId: String): SaMangaChapterContent {
        val cid = SaMangaSite.normalizeComicId(comicId) ?: throw SaMangaException("作品编号无效")
        val chid = SaMangaSite.normalizeChapterId(chapterId) ?: throw SaMangaException("章节编号无效")
        val body = metadataGet(SaMangaSite.chapterUrl(cid, chid), label = "章节页")
        if (looksLikeErrorPage(body)) {
            throw SaMangaException("官网章节页暂时异常，请稍后重试或在官方页面查看")
        }
        return withContext(Dispatchers.IO) { SaMangaParser.parseChapterPages(body, chid) }
    }

    // ---------- 首页推荐目录（公开 JSON；用于发现与搜索服务不可用时的本地匹配） ----------

    suspend fun discover(force: Boolean = false): List<SaMangaSearchResult> {
        val now = clock()
        val cached = discoverCache
        if (!force && cached != null && now - discoverCacheAt in 0..DISCOVER_TTL_MILLIS) return cached
        return discoverLock.withLock {
            val again = discoverCache
            val now2 = clock()
            if (!force && again != null && now2 - discoverCacheAt in 0..DISCOVER_TTL_MILLIS) {
                return@withLock again
            }
            val udid = deviceId
            val homeBody = metadataGet(SaMangaSite.recommendHomeUrl(udid), label = "官网推荐")
            val merged = LinkedHashMap<String, SaMangaSearchResult>()
            withContext(Dispatchers.IO) {
                SaMangaParser.parseRecommendComics(homeBody)
            }.forEach { merged.putIfAbsent(it.id, it) }
            for (sectionId in SaMangaSite.MORE_SECTION_IDS) {
                try {
                    val moreBody = metadataGet(
                        SaMangaSite.recommendMoreUrl(sectionId, 0, MORE_PAGE_SIZE, udid),
                        label = "官网推荐"
                    )
                    withContext(Dispatchers.IO) {
                        SaMangaParser.parseRecommendComics(moreBody)
                    }.forEach { merged.putIfAbsent(it.id, it) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SaMangaException) {
                    // 403/429 立即停止后续请求，不绕过限流；保留已拿到的首页推荐条目。
                    if (e.httpStatus == 403 || e.httpStatus == 429) break
                    // 其他栏目失败不拖垮整体；首页已有的条目仍然可用。
                } catch (_: SaMangaParseException) {
                    // 同栏目解析失败跳过，不重试。
                }
            }
            val result = merged.values.toList()
            if (result.isEmpty()) throw SaMangaException("官网推荐目录暂时为空，请稍后重试或打开官方页面")
            discoverCache = result
            discoverCacheAt = clock()
            result
        }
    }

    // ---------- 图片（只内存返回字节） ----------

    override suspend fun imageBytes(url: String, headers: Map<String, String>): ByteArray {
        val safeUrl = SaMangaSite.normalizeImageUrl(url)
            ?: throw SaMangaException("图片地址不在官方图源范围内，已停止加载")
        // 只允许公开 UA；忽略任何 Cookie/Authorization/Referer 等头部。
        val ua = headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value?.takeIf { it.isNotBlank() }
            ?: userAgent
        val request = Request.Builder()
            .url(safeUrl)
            .get()
            .header("User-Agent", ua)
            .header("Accept", "image/webp,image/apng,image/*,*/*;q=0.8")
            .build()
        return withContext(Dispatchers.IO) {
            val response = try {
                executeCall(imageClient, request)
            } catch (e: IOException) {
                throw networkError(e)
            }
            response.use { resp ->
                if (resp.code in 300..399) {
                    throw SaMangaException("图片地址发生跳转，已停止加载", httpStatus = resp.code)
                }
                if (!resp.isSuccessful) {
                    throw SaMangaException(imageHttpMessage(resp.code), httpStatus = resp.code)
                }
                val contentType = resp.header("Content-Type")?.lowercase(Locale.ROOT).orEmpty()
                if (contentType.startsWith("text/") || contentType.contains("html") ||
                    contentType.contains("json") || contentType.contains("xml")
                ) {
                    throw SaMangaException("图源返回了非图片内容，请稍后重试或到官方页面查看")
                }
                val body = resp.body ?: throw SaMangaException("图源返回了空图片，请稍后重试")
                val declared = body.contentLength()
                if (declared > MAX_IMAGE_BYTES) throw imageTooLarge()
                val bytes = readLimited(body.byteStream(), MAX_IMAGE_BYTES) ?: throw imageTooLarge()
                if (bytes.isEmpty()) throw SaMangaException("图源返回了空图片，请稍后重试")
                bytes
            }
        }
    }

    // ---------- HTTP 基础 ----------

    private suspend fun metadataGet(
        url: String,
        extraHeaders: Map<String, String> = emptyMap(),
        label: String
    ): String {
        if (!SaMangaSite.isAllowedMetadataUrl(url)) {
            throw SaMangaException("请求地址不在飒漫画官方域内，已拦截")
        }
        throttleMetadata()
        var current = url
        var hops = 0
        while (true) {
            if (!SaMangaSite.isAllowedMetadataUrl(current)) {
                throw SaMangaException("页面跳转到站外，已拦截")
            }
            val builder = Request.Builder()
                .url(current)
                .get()
                .header("User-Agent", userAgent)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            for ((name, value) in extraHeaders) {
                if (name.lowercase(Locale.ROOT) in SENSITIVE_HEADERS) continue
                if (name.equals("Host", ignoreCase = true) || name.equals("Cookie", ignoreCase = true)) continue
                builder.header(name, value)
            }
            val response = try {
                executeCall(metadataClient, builder.build())
            } catch (e: IOException) {
                throw networkError(e, label)
            }
            var redirectTo: String? = null
            response.use { resp ->
                if (resp.code in 300..399 && resp.header("Location") != null) {
                    redirectTo = resp.request.url.resolve(resp.header("Location")!!)?.toString()
                        ?: throw SaMangaException("官网重定向地址无效")
                } else {
                    return readMetadataResponse(resp, label)
                }
            }
            val next = redirectTo ?: throw SaMangaException("官网返回了不完整的重定向")
            if (hops >= MAX_REDIRECT_HOPS) throw SaMangaException("页面重定向次数过多，请稍后重试")
            hops++
            if (!SaMangaSite.isAllowedMetadataUrl(next)) throw SaMangaException("页面跳转到站外，已拦截")
            current = next
        }
    }

    private suspend fun readMetadataResponse(resp: Response, label: String): String {
        val code = resp.code
        if (!resp.isSuccessful) {
            throw SaMangaException(httpMessage(code, label), httpStatus = code)
        }
        val body = withContext(Dispatchers.IO) { resp.body?.string() }
        if (body.isNullOrBlank()) throw SaMangaException("官网返回了空页面，请稍后重试")
        return body
    }

    private suspend fun throttleMetadata() {
        throttleLock.withLock {
            val now = System.nanoTime()
            val gapMillis = MIN_METADATA_INTERVAL_MILLIS - (now - lastMetadataNanos) / 1_000_000L
            if (lastMetadataNanos != 0L && gapMillis > 0L) {
                kotlinx.coroutines.delay(gapMillis)
            }
            lastMetadataNanos = System.nanoTime()
        }
    }

    private suspend fun executeCall(client: OkHttpClient, request: Request): Response =
        suspendCancellableCoroutine { continuation ->
            val call: Call = client.newCall(request)
            continuation.invokeOnCancellation {
                runCatching { call.cancel() }
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    if (continuation.isActive) {
                        continuation.resume(response)
                    } else {
                        runCatching { response.close() }
                    }
                }
            })
        }

    private suspend fun readLimited(input: InputStream, maxBytes: Long): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        var total = 0L
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buffer, 0, read)
            }
        } finally {
            runCatching { input.close() }
        }
        return out.toByteArray()
    }

    private fun looksLikeErrorPage(body: String): Boolean =
        body.contains("<title>飒漫 - 发生了错误</title>") ||
            body.contains("<title>Server error</title>") ||
            !body.contains("window.__NUXT__")

    private fun networkError(e: IOException, label: String = ""): SaMangaException = when (e) {
        is SocketTimeoutException -> SaMangaException("网络请求超时，请检查网络后重试", cause = e)
        is UnknownHostException -> SaMangaException("无法连接网络，请检查网络后重试", cause = e)
        is ConnectException -> SaMangaException("网络连接失败，请检查网络后重试", cause = e)
        else -> SaMangaException(
            if (label.isNotEmpty()) "$label 网络异常或连接中断，请检查网络后重试"
            else "网络异常或连接中断，请检查网络后重试",
            cause = e
        )
    }

    private fun httpMessage(code: Int, label: String): String = when (code) {
        404, 410 -> "$label 不存在或已下架（HTTP $code）"
        403, 429 -> "官网暂时限制访问（HTTP $code），请稍后重试"
        in 500..599 -> "官网服务暂时异常（HTTP $code），请稍后重试或打开官方页面"
        else -> "官网返回 HTTP $code，$label 暂时无法访问"
    }

    private fun imageHttpMessage(code: Int): String = when (code) {
        401, 403 -> "图片访问受限（HTTP $code），可能需要在官方页面登录或购买后阅读"
        404, 410 -> "图片不存在（HTTP $code），可能已下架"
        429 -> "图片请求过于频繁（HTTP $code），请稍后重试"
        in 500..599 -> "图源服务器暂时异常（HTTP $code），请稍后重试"
        else -> "图片加载失败（HTTP $code）"
    }

    private fun imageTooLarge(): SaMangaException =
        SaMangaException("图片过大（超过 ${MAX_IMAGE_BYTES / (1024 * 1024)}MB），已停止加载")

    private companion object {
        const val DEFAULT_PAGE_SIZE = 20
        const val MORE_PAGE_SIZE = 20
        const val MAX_REDIRECT_HOPS = 2
        const val MIN_METADATA_INTERVAL_MILLIS = 400L
        const val DISCOVER_TTL_MILLIS = 10 * 60 * 1000L
        const val MAX_IMAGE_BYTES = 12L * 1024 * 1024
        val SENSITIVE_HEADERS = setOf("cookie", "authorization", "proxy-authorization")
    }
}
