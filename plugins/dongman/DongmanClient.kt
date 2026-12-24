package com.dsh.vbz.plugin

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 咚漫官网入口。阅读页/目录/官网入口都只使用这些官方域名。 */
object DongmanSite {
    const val BASE = "https://www.dongmanmanhua.cn"
    const val HOME = "$BASE/"
    const val GENRE = "$BASE/genre"
    const val SCHEDULE = "$BASE/dailySchedule"
    const val TOP = "$BASE/top"
    const val TERMS = "$BASE/terms"
    const val COMPANY = "$BASE/introduction/company"

    fun searchUrl(keyword: String): String {
        val encoded = URLEncoder.encode(keyword, Charsets.UTF_8.name())
            .replace("+", "%20")
        return "$BASE/search?keyword=$encoded"
    }

    fun workUrl(titleNo: String): String {
        val encoded = URLEncoder.encode(titleNo, Charsets.UTF_8.name())
        return "$BASE/episodeList?titleNo=$encoded"
    }

    /** 官网及其子域（含 cdn.dongmanmanhua.cn 图片域）使用官方域白名单。 */
    fun isOfficialHost(host: String?): Boolean {
        val value = host?.trim()?.trimEnd('.')?.lowercase() ?: return false
        if (value.isEmpty()) return false
        if (value == OFFICIAL_DOMAIN) return true
        return value.length > SUBDOMAIN_SUFFIX.length && value.endsWith(SUBDOMAIN_SUFFIX)
    }

    /** 基于解析后的 host 判断（不使用字符串前后缀，避免 userinfo/相似后缀绕过）。 */
    fun isOfficialUrl(url: String?): Boolean {
        val raw = url?.trim().orEmpty()
        if (raw.isEmpty()) return false
        val uri = runCatching { URI(raw) }.getOrNull() ?: return false
        if (uri.scheme?.lowercase() != "https" && uri.scheme?.lowercase() != "http") return false
        return isOfficialHost(uri.host)
    }

    /** 校验并规范化公开章节阅读页地址；仅接受官方域 https 的 /viewer 页面。 */
    fun normalizeEpisodeUrl(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        val normalized = when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://") -> "https://" + value.removePrefix("http://")
            else -> value
        }
        if (!normalized.startsWith("https://")) return null
        val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
        if (!isOfficialHost(uri.host)) return null
        if (!uri.path.orEmpty().contains("/viewer")) return null
        return normalized
    }

    private const val OFFICIAL_DOMAIN = "dongmanmanhua.cn"
    private const val SUBDOMAIN_SUFFIX = ".dongmanmanhua.cn"
}

/** 咚漫请求错误基类；message 为可直接展示的中文。 */
open class DongmanException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** 章节在匿名态不可读（需要登录/咚币解锁/等待免费/已下架）；不请求图片。 */
class DongmanLockedException(message: String) : DongmanException(message)

/**
 * 咚漫公开请求头与请求构造。
 *
 * 元数据/章节页请求只带浏览器 UA、Accept、Accept-Language；不携带 Cookie、Authorization
 * 或账号 token。图片请求额外带官方阅读页 Referer（实测 CDN 不强制校验 Referer/UA，
 * 但仍按公开页面常规请求头发送），同样不带任何 Cookie。
 */
object DongmanRequests {
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    const val HEADER_REFERER = "Referer"

    private val FORBIDDEN_HEADERS = setOf("cookie", "authorization", "proxy-authorization")

    fun metadataHeaders(): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept-Language" to "zh-CN,zh;q=0.9",
        "Accept" to "text/html,application/xhtml+xml"
    )

    fun imageHeaders(referer: String? = null): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "image/avif,image/webp,image/apng,image/*,*/*;q=0.8",
        HEADER_REFERER to (referer?.takeIf { DongmanSite.isOfficialUrl(it) } ?: DongmanSite.HOME)
    )

    /** 合并默认头与附加头；任何 Cookie/Authorization 类请求头都会被丢弃。 */
    fun mergeHeaders(base: Map<String, String>, extra: Map<String, String>): Map<String, String> {
        val merged = LinkedHashMap<String, String>()
        (base + extra).forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank() && name.lowercase() !in FORBIDDEN_HEADERS) {
                merged[name] = value
            }
        }
        return merged
    }

    fun request(url: String, headers: Map<String, String>): Request {
        val builder = Request.Builder().url(url).get()
        headers.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank() && name.lowercase() !in FORBIDDEN_HEADERS) {
                builder.header(name, value)
            }
        }
        return builder.build()
    }
}

/**
 * 读取咚漫官网公开检索、作品目录与公开章节页图片列表的客户端。
 *
 * - 所有请求均为匿名 GET：显式 `CookieJar.NO_COOKIES`，不读取/注入/导出 WebView 登录态；
 * - 目录按分页读取公开章节（逐页请求，页间不并发、不轮询、不重试）；
 * - 章节图片只在用户点开章节后请求该章阅读页与单页图片，图片字节只留在内存；
 * - 付费/登录/锁定章节不请求图片：匿名目录通常不列出它们，若目录标记锁定或阅读页
 *   302 回目录/出现购买墙，则抛出可读异常或锁定结果，由阅读器/界面引导到官方 WebView。
 */
class DongmanClient {
    private val textHttp = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .build()

    /** 图片请求：不跟随重定向（防止被跳转到站外），不重试，无 Cookie、无磁盘缓存。 */
    private val imageHttp = textHttp.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    private data class TextResult(val code: Int, val body: String, val finalUrl: String)
    private data class ImageResult(
        val code: Int,
        val bytes: ByteArray,
        val tooLarge: Boolean = false
    )

    suspend fun search(keyword: String): List<DongmanSearchResult> = withContext(Dispatchers.IO) {
        val html = fetchHtml(DongmanSite.searchUrl(keyword))
        DongmanHtml.parseSearch(html)
    }

    /**
     * 分页读取公开作品目录；每读完一页就发出一次更新，详情页可边读边显示。
     *
     * 首页失败直接抛出可读异常；后续页失败或超过 [MAX_CATALOG_PAGES] 页时保留已读章节，
     * 并在 [DongmanWork.catalogNote] 给出中文说明，不无限重试。
     */
    fun workFlow(titleNo: String): Flow<DongmanWork> = flow {
        val id = titleNo.trim()
        if (id.isEmpty() || !id.all { it.isDigit() }) {
            throw DongmanException(DongmanErrors.INVALID_WORK_ID)
        }
        val firstHtml = fetchHtml(DongmanSite.workUrl(id))
        var work = DongmanHtml.parseWork(firstHtml, id)
        val merged = LinkedHashMap<String, DongmanEpisode>()
        work.episodes.forEach { merged[it.episodeNo] = it }
        var lastEmitted: DongmanWork? = null
        suspend fun publish(value: DongmanWork) {
            if (value != lastEmitted) {
                lastEmitted = value
                emit(value)
            }
        }
        publish(work)

        val visited = mutableSetOf(DongmanSite.workUrl(id))
        var next = DongmanHtml.parseNextCatalogPage(firstHtml, id)
        var pages = 1
        while (next != null) {
            if (!visited.add(next)) break
            if (pages >= MAX_CATALOG_PAGES) {
                publish(
                    work.copy(
                        catalogNote = String.format(DongmanErrors.LONG_CATALOG, pages, merged.size)
                    )
                )
                return@flow
            }
            val html = try {
                        fetchHtml(next)
            } catch (e: CancellationException) {
                throw e
            } catch (e: DongmanException) {
                publish(work.copy(catalogNote = DongmanErrors.PARTIAL_CATALOG))
                return@flow
            }
                val pageEpisodes = DongmanHtml.parseEpisodes(html)
            val before = merged.size
            pageEpisodes.forEach { episode -> merged.putIfAbsent(episode.episodeNo, episode) }
            pages++
            if (merged.size != before) {
                work = work.copy(
                    episodes = DongmanHtml.sortEpisodes(merged.values),
                    catalogNote = null
                )
                publish(work)
            }
            next = DongmanHtml.parseNextCatalogPage(html, id)
        }
        publish(work.copy(episodes = DongmanHtml.sortEpisodes(merged.values), catalogNote = work.catalogNote))
    }.flowOn(Dispatchers.IO)

    suspend fun work(titleNo: String): DongmanWork = workFlow(titleNo).last()

    /**
     * 读取公开章节页的图片地址列表（只读 `#_imageList` 的 data-url，不抓正文）。
     *
     * - 锁定/受限章：抛出 [DongmanLockedException]，不请求任何图片；
     * - 可读但暂无图片：返回空列表（由共享阅读器显示空章态）；
     * - 404/5xx/403/429/解析失败：抛出带中文说明的 [DongmanException]，不自动重试。
     */
    suspend fun chapterImages(episodeUrl: String): List<String> = withContext(Dispatchers.IO) {
        val url = DongmanSite.normalizeEpisodeUrl(episodeUrl)
            ?: throw DongmanException(DongmanErrors.INVALID_CHAPTER_URL)
        val response = getText(url, DongmanRequests.metadataHeaders())
        if (response.code !in 200..299) {
            throw DongmanException(DongmanErrors.httpMessage(response.code, chapter = true))
        }
        if (response.body.isBlank()) {
            throw DongmanException(DongmanErrors.EMPTY_CHAPTER_PAGE)
        }
        when (val result = DongmanHtml.parseChapterPage(response.body, response.finalUrl)) {
            is DongmanChapterResult.Images -> {
                result.urls.forEach { imageUrl ->
                    if (!DongmanSite.isOfficialUrl(imageUrl)) {
                        throw DongmanException(DongmanErrors.NON_OFFICIAL_IMAGE)
                    }
                }
                result.urls
            }
            is DongmanChapterResult.Locked -> throw DongmanLockedException(result.reason)
            DongmanChapterResult.Unavailable -> throw DongmanException(DongmanErrors.UNREADABLE_CHAPTER)
        }
    }

    /**
     * 下载单页图片到内存：仅官方域名、不跟随重定向、无 Cookie、无磁盘缓存、12MB 上限。
     *
     * 调用方（[DongmanComicReaderSource]）负责把异常翻译为共享阅读器的可读错误。
     */
    suspend fun loadImage(url: String, headers: Map<String, String> = emptyMap()): ByteArray =
        withContext(Dispatchers.IO) {
            if (!DongmanSite.isOfficialUrl(url)) {
                throw DongmanException(DongmanErrors.NON_OFFICIAL_IMAGE)
            }
            // 图片只走官方 HTTPS CDN，避免明文请求或协议降级；解析器已把 http 图片地址升级为 https。
            if (!url.startsWith("https://")) {
                throw DongmanException(DongmanErrors.NON_OFFICIAL_IMAGE)
            }
            val extra = headers.filterKeys { !it.equals(DongmanRequests.HEADER_REFERER, ignoreCase = true) }
            val merged = DongmanRequests.mergeHeaders(
                DongmanRequests.imageHeaders(referer = extraReferer(headers)),
                extra
            )
                val result = getImage(url, merged)
            if (result.code !in 200..299) {
                throw DongmanException(DongmanErrors.imageHttpMessage(result.code))
            }
            if (result.tooLarge || result.bytes.size.toLong() > MAX_IMAGE_BYTES) {
                throw DongmanException(DongmanErrors.IMAGE_TOO_LARGE)
            }
            if (result.bytes.isEmpty()) {
                throw DongmanException(DongmanErrors.IMAGE_EMPTY)
            }
            result.bytes
        }

    private fun extraReferer(headers: Map<String, String>): String? =
        headers.entries.firstOrNull { it.key.equals(DongmanRequests.HEADER_REFERER, ignoreCase = true) }?.value

    private suspend fun fetchHtml(url: String): String {
        val response = getText(url, DongmanRequests.metadataHeaders())
        if (!DongmanSite.isOfficialUrl(response.finalUrl)) {
            throw DongmanException(DongmanErrors.NON_OFFICIAL_REDIRECT)
        }
        if (response.code !in 200..299) {
            throw DongmanException(DongmanErrors.httpMessage(response.code))
        }
        if (response.body.isBlank()) {
            throw DongmanException(DongmanErrors.EMPTY_PAGE)
        }
        return response.body
    }

    private suspend fun getText(url: String, headers: Map<String, String>): TextResult =
        suspendCancellableCoroutine { continuation ->
            val request = try {
                DongmanRequests.request(url, headers)
            } catch (e: IllegalArgumentException) {
                continuation.resumeWithException(DongmanException(DongmanErrors.NETWORK, e))
                return@suspendCancellableCoroutine
            }
            val call = textHttp.newCall(request)
            continuation.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(DongmanException(DongmanErrors.NETWORK, e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        val body = try {
                            r.body?.string().orEmpty()
                        } catch (e: IOException) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(
                                    DongmanException(DongmanErrors.READ_FAILED, e)
                                )
                            }
                            return
                        }
                        if (continuation.isActive) {
                            continuation.resume(
                                TextResult(r.code, body, r.request.url.toString())
                            )
                        }
                    }
                }
            })
        }

    private suspend fun getImage(url: String, headers: Map<String, String>): ImageResult =
        suspendCancellableCoroutine { continuation ->
            val request = try {
                DongmanRequests.request(url, headers)
            } catch (e: IllegalArgumentException) {
                continuation.resumeWithException(DongmanException(DongmanErrors.NON_OFFICIAL_IMAGE, e))
                return@suspendCancellableCoroutine
            }
            val call = imageHttp.newCall(request)
            continuation.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(DongmanException(DongmanErrors.IMAGE_NETWORK, e))
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        val body = r.body
                        val declared = body?.contentLength() ?: -1L
                        if (r.code !in 200..299) {
                            if (continuation.isActive) {
                                continuation.resume(ImageResult(r.code, ByteArray(0)))
                            }
                            return
                        }
                        if (declared > MAX_IMAGE_BYTES) {
                            if (continuation.isActive) {
                                continuation.resume(ImageResult(r.code, ByteArray(0), tooLarge = true))
                            }
                            return
                        }
                        val bytes = try {
                            readLimited(body, MAX_IMAGE_BYTES)
                        } catch (e: IOException) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(
                                    DongmanException(DongmanErrors.IMAGE_READ_FAILED, e)
                                )
                            }
                            return
                        }
                        if (continuation.isActive) {
                            continuation.resume(
                                ImageResult(r.code, bytes.first, tooLarge = bytes.second)
                            )
                        }
                    }
                }
            })
        }

    private fun readLimited(body: okhttp3.ResponseBody?, limit: Long): Pair<ByteArray, Boolean> {
        if (body == null) return ByteArray(0) to false
        val output = ByteArrayOutputStream()
        body.byteStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > limit) return output.toByteArray() to true
                output.write(buffer, 0, read)
            }
        }
        return output.toByteArray() to false
    }

    companion object {
        /** 公开目录最多读取的页数上限（每页约 10 话）；超出后提示到官网查看，不无限翻页。 */
        const val MAX_CATALOG_PAGES = 60

        /** 单张章节图片内存字节上限，与共享阅读器默认值一致。 */
        const val MAX_IMAGE_BYTES = 12L * 1024 * 1024
    }
}
