package com.dsh.vbz.plugin.iqiyicomic

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * 爱奇艺漫画公开 H5 API 客户端。
 *
 * 合规边界：
 * - 只请求用户主动触发的公开搜索、热门、详情/目录、免费章节读取和原生阅读图片；
 * - 请求带公开 H5 签名头（md5(path+query+公开 appKey)）与 qiyiId/timeStamp 等公开参数；
 * - 不携带 Cookie、Authorization、账号 token；OkHttp 显式 `CookieJar.NO_COOKIES`；
 * - 锁定章节不请求图片；读取接口 authPass != 1 时直接标记锁定并返回空列表；
 * - 不自动翻页、不后台轮询、不落盘缓存正文/图片，内存缓存有上限。
 */
class IqiyiComicClient : IqiyiComicReadingBackend {
    private data class CacheEntry(val expiresAtMillis: Long, val body: String)

    private val apiClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        // 只请求已校验的官方 API 地址，不自动跟随重定向到站外。
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .build()

    private val imageClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        // 只请求已校验的官方图片 CDN，不自动跟随重定向到站外。
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .build()

    private val qiyiId = IqiyiComicSigner.randomQiyiId()
    private val requestLock = Mutex()
    private val bodyCache = object : LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, CacheEntry>?
        ): Boolean = size > MAX_BODY_CACHE_ENTRIES
    }
    private var lastRequestNanos = 0L

    suspend fun search(query: String, page: Int = 1): IqiyiComicSearchPage =
        withContext(Dispatchers.IO) {
            val keyword = query.trim()
            if (keyword.isBlank()) throw IqiyiComicException("请输入书名或作者")
            val pageNo = page.coerceAtLeast(1)
            val body = getJson(
                label = "搜索",
                path = IqiyiComicApiPaths.SEARCH,
                params = listOf("key" to keyword, "page_num" to pageNo.toString()),
                cacheKey = "search:$pageNo:$keyword",
                ttlMillis = SEARCH_CACHE_MILLIS
            )
            IqiyiComicParser.parseSearch(body)
        }

    suspend fun popular(): List<IqiyiComicSummary> = withContext(Dispatchers.IO) {
        val body = getJson(
            label = "热门榜单",
            path = IqiyiComicApiPaths.POPULAR,
            params = listOf(
                "type" to "1",
                "pageSize" to POPULAR_PAGE_SIZE.toString(),
                "pageNo" to "1"
            ),
            cacheKey = "popular:1",
            ttlMillis = POPULAR_CACHE_MILLIS
        )
        IqiyiComicParser.parsePopular(body)
    }

    /**
     * 详情 + 目录两次公开请求：详情提供简介/封面等元数据，目录提供每个章节的
     * episodeAuthStatus/episodeBossStatus 等锁定标记，锁定章节不进入阅读请求。
     */
    suspend fun detail(comicId: Long): IqiyiComicDetail = withContext(Dispatchers.IO) {
        if (comicId <= 0L) throw IqiyiComicException("作品 ID 无效")
        val detailBody = getJson(
            label = "作品详情",
            path = IqiyiComicApiPaths.DETAIL,
            params = listOf("comicId" to comicId.toString()),
            cacheKey = "detail:$comicId",
            ttlMillis = DETAIL_CACHE_MILLIS
        )
        val catalogBody = getJson(
            label = "章节目录",
            path = IqiyiComicApiPaths.CATALOG,
            params = listOf(
                "comicId" to comicId.toString(),
                "episodeId" to "0",
                "episodeIndex" to "0",
                "order" to "0",
                "size" to "10000"
            ),
            cacheKey = "catalog:$comicId",
            ttlMillis = DETAIL_CACHE_MILLIS
        )
        val detail = IqiyiComicParser.parseDetail(detailBody, comicId)
        val catalog = IqiyiComicParser.parseCatalog(catalogBody, comicId)
        IqiyiComicParser.combineDetail(detail, catalog)
    }

    /** 读取免费章节的图片元数据；不缓存，确保每次都检查 authPass 锁定状态。 */
    override suspend fun read(episodeId: Long): IqiyiComicReadResult = withContext(Dispatchers.IO) {
        if (episodeId <= 0L) throw IqiyiComicException("章节 ID 无效")
        val body = getJson(
            label = "章节内容",
            path = IqiyiComicApiPaths.READ,
            params = listOf("episodeId" to episodeId.toString()),
            cacheKey = null,
            ttlMillis = 0L
        )
        IqiyiComicParser.parseRead(body)
    }

    /**
     * 原生阅读图片加载：只允许 iqiyipic.com/iqiyi.com 图片域，统一 https，
     * 带 UA/Referer/Accept，不带 Cookie；返回字节由原生阅读器解码显示。
     */
    override suspend fun fetchPageImage(page: IqiyiComicPage): ByteArray = withContext(Dispatchers.IO) {
        val url = IqiyiComicSite.normalizeImageUrl(page.url)
            ?: throw IqiyiComicImageException("图片地址不在爱奇艺官方图片域内，已拦截。")
        val requestBuilder = Request.Builder().url(url).get()
        IqiyiComicSite.IMAGE_HEADERS.forEach { (name, value) ->
            requestBuilder.header(name, value)
        }
        val bytes = try {
            imageClient.newCall(requestBuilder.build()).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IqiyiComicImageException(
                        IqiyiComicErrors.http("章节图片", response.code)
                    )
                }
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.contains("text/") ||
                    contentType.contains("html") ||
                    contentType.contains("json")
                ) {
                    throw IqiyiComicImageException(
                        "章节图片返回了网页内容，请稍后重试或打开官网页面查看。"
                    )
                }
                val body = response.body
                    ?: throw IqiyiComicImageException("章节图片返回了空响应，请稍后重试。")
                if (body.contentLength() > MAX_IMAGE_BYTES) {
                    throw IqiyiComicImageException(
                        "章节图片超过 12MB，已停止加载。"
                    )
                }
                val bytes = body.byteStream().use { input ->
                    readImageBytesLimited(input, MAX_IMAGE_BYTES)
                }
                if (bytes.isEmpty()) {
                    throw IqiyiComicImageException("章节图片返回了空响应，请稍后重试。")
                }
                bytes
            }
        } catch (e: IqiyiComicImageException) {
            throw e
        } catch (_: SocketTimeoutException) {
            throw IqiyiComicImageException("章节图片加载超时，请检查网络后重试。")
        } catch (_: UnknownHostException) {
            throw IqiyiComicImageException("章节图片加载失败：无法连接图片服务器，请检查网络后重试。")
        } catch (_: IOException) {
            throw IqiyiComicImageException(IqiyiComicErrors.imageFailed())
        }
        bytes
    }

    private suspend fun getJson(
        label: String,
        path: String,
        params: List<Pair<String, String>>,
        cacheKey: String?,
        ttlMillis: Long
    ): String {
        if (cacheKey != null) readBodyCache(cacheKey)?.let { return it }
        return requestLock.withLock {
            if (cacheKey != null) readBodyCache(cacheKey)?.let { return@withLock it }
            throttle()
            val signed = IqiyiComicSigner.signedRequest(
                path = path,
                params = params,
                qiyiId = qiyiId,
                timeStamp = System.currentTimeMillis()
            )
            val requestBuilder = Request.Builder()
                .url(signed.url)
                .get()
                .header("md5", signed.sign)
            IqiyiComicSite.API_HEADERS.forEach { (name, value) ->
                requestBuilder.header(name, value)
            }
            val body = try {
                apiClient.newCall(requestBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IqiyiComicException(IqiyiComicErrors.http(label, response.code))
                    }
                    response.body?.string()
                }
            } catch (e: IqiyiComicException) {
                throw e
            } catch (_: SocketTimeoutException) {
                throw IqiyiComicException(IqiyiComicErrors.timeout(label))
            } catch (_: UnknownHostException) {
                throw IqiyiComicException(IqiyiComicErrors.unreachable(label))
            } catch (_: IOException) {
                throw IqiyiComicException(IqiyiComicErrors.interrupted(label))
            }
            if (body.isNullOrBlank()) {
                throw IqiyiComicException(IqiyiComicErrors.empty(label))
            }
            if (cacheKey != null) writeBodyCache(cacheKey, body, ttlMillis)
            body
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

    private fun readBodyCache(key: String): String? = synchronized(bodyCache) {
        val entry = bodyCache[key] ?: return@synchronized null
        if (entry.expiresAtMillis <= System.currentTimeMillis()) {
            bodyCache.remove(key)
            null
        } else {
            entry.body
        }
    }

    private fun writeBodyCache(key: String, body: String, ttlMillis: Long) {
        synchronized(bodyCache) {
            bodyCache[key] = CacheEntry(System.currentTimeMillis() + ttlMillis, body)
        }
    }

    companion object {
        /** 单张章节图片字节上限，与快看/知音/咚漫等站点保持一致。 */
        const val MAX_IMAGE_BYTES = 12L * 1024 * 1024
        const val POPULAR_PAGE_SIZE = 100
        private const val MIN_REQUEST_INTERVAL_MILLIS = 700L
        private const val SEARCH_CACHE_MILLIS = 5 * 60 * 1000L
        private const val POPULAR_CACHE_MILLIS = 10 * 60 * 1000L
        private const val DETAIL_CACHE_MILLIS = 10 * 60 * 1000L
        private const val MAX_BODY_CACHE_ENTRIES = 32
    }
}

/**
 * 有上限读取图片字节；Content-Length 缺失/错误时也能在读取过程中阻断超限图片，
 * 避免 OOM。测试可用较小的 maxBytes 离线验证。
 */
internal fun readImageBytesLimited(input: InputStream, maxBytes: Long): ByteArray {
    require(maxBytes > 0L) { "maxBytes 必须大于 0" }
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8 * 1024)
    var total = 0L
    while (true) {
        val read = input.read(buffer)
        if (read < 0) break
        if (read == 0) continue
        total += read
        if (total > maxBytes) {
            throw IqiyiComicImageException("章节图片超过 12MB，已停止加载。")
        }
        output.write(buffer, 0, read)
    }
    return output.toByteArray()
}
