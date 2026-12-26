package com.dsh.vbz.plugin.pixivic

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class PixivicHttpResponse(
    val code: Int,
    val body: String
)

data class PixivicImageResponse(
    val code: Int,
    val bytes: ByteArray
)

interface PixivicTransport {
    suspend fun getApi(url: String): PixivicHttpResponse

    suspend fun getImage(url: String): PixivicImageResponse
}

interface PixivicReaderRemote {
    suspend fun imageBytes(url: String): ByteArray
}

class OkHttpPixivicTransport(
    private val client: OkHttpClient = defaultClient()
) : PixivicTransport {
    override suspend fun getApi(url: String): PixivicHttpResponse {
        if (!PixivicSite.isAllowedApiUrl(url)) {
            throw IOException("虾萌接口地址不在官方白名单")
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", PixivicSite.USER_AGENT)
            .header("Accept", "application/json")
            .header("Origin", PixivicSite.SITE_BASE)
            .header("Referer", PixivicSite.HOME_URL)
            .get()
            .build()
        val response = execute(request, MAX_TEXT_BYTES)
        return PixivicHttpResponse(
            code = response.code,
            body = response.bytes.toString(Charsets.UTF_8)
        )
    }

    override suspend fun getImage(url: String): PixivicImageResponse {
        val normalized = PixivicSite.normalizeImageUrl(url)
            ?: throw IOException("非虾萌官方图片地址")
        val request = Request.Builder()
            .url(normalized)
            .header("User-Agent", PixivicSite.USER_AGENT)
            .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .header("Referer", PixivicSite.HOME_URL)
            .get()
            .build()
        val response = execute(request, MAX_IMAGE_BYTES)
        return PixivicImageResponse(
            code = response.code,
            bytes = response.bytes
        )
    }

    private suspend fun execute(
        request: Request,
        limit: Long
    ): RawResponse = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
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
                response.use { result ->
                    try {
                        val bytes = readLimited(result, limit)
                        if (continuation.isActive) {
                            continuation.resume(
                                RawResponse(code = result.code, bytes = bytes)
                            )
                        }
                    } catch (e: IOException) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(e)
                        }
                    }
                }
            }
        })
    }

    private fun readLimited(response: Response, limit: Long): ByteArray {
        val body = response.body ?: throw IOException("响应为空")
        if (body.contentLength() > limit) throw IOException("响应体积超出限制")
        val input = body.byteStream()
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            if (total > limit) throw IOException("响应体积超出限制")
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private data class RawResponse(
        val code: Int,
        val bytes: ByteArray
    )

    companion object {
        const val MAX_TEXT_BYTES = 4L * 1024L * 1024L
        const val MAX_IMAGE_BYTES = 16L * 1024L * 1024L

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .callTimeout(90, TimeUnit.SECONDS)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }
}

class PixivicClient(
    private val transport: PixivicTransport = OkHttpPixivicTransport()
) : PixivicReaderRemote {
    suspend fun ranks(
        date: LocalDate,
        mode: String,
        page: Int,
        pageSize: Int
    ): PixivicIllustPage {
        val normalizedMode = PixivicSite.normalizeRankMode(mode)
            ?: throw IllegalArgumentException("虾萌排行模式无效")
        requirePage(page)
        requirePageSize(pageSize)
        val url = PixivicSite.ranksUrl(date, normalizedMode, page, pageSize)
        return PixivicParser.parseIllustPage(getJson(url))
    }

    suspend fun wallpapers(
        type: String,
        page: Int,
        pageSize: Int
    ): PixivicIllustPage {
        val normalizedType = PixivicSite.normalizeWallpaperType(type)
            ?: throw IllegalArgumentException("虾萌壁纸类型无效")
        requirePage(page)
        requirePageSize(pageSize)
        val url = PixivicSite.wallpapersUrl(normalizedType, page, pageSize)
        return PixivicParser.parseIllustPage(getJson(url))
    }

    suspend fun spotlights(limit: Int): List<PixivicSpotlight> {
        require(limit in 1..MAX_SPOTLIGHT_LIMIT) { "虾萌专题数量无效" }
        val url = PixivicSite.spotlightsUrl(page = 1, pageSize = limit)
        return PixivicParser.parseSpotlights(getJson(url))
    }

    suspend fun spotlightIllustrations(spotlightId: String): List<PixivicIllust> {
        val normalized = PixivicSite.normalizeSpotlightId(spotlightId)
            ?: throw IllegalArgumentException("虾萌专题编号无效")
        val url = PixivicSite.spotlightIllustrationsUrl(normalized)
        return PixivicParser.parseIllustList(getJson(url))
    }

    override suspend fun imageBytes(url: String): ByteArray {
        val normalized = PixivicSite.normalizeImageUrl(url)
            ?: throw PixivicException(
                "非虾萌官方图片地址。",
                PixivicFailureKind.PARSE
            )
        val response = transport.getImage(normalized)
        if (response.code !in 200..299) throw httpError(response.code)
        if (response.bytes.isEmpty()) {
            throw PixivicException("虾萌图片内容为空。", PixivicFailureKind.PARSE)
        }
        return response.bytes
    }

    private suspend fun getJson(url: String): String {
        if (!PixivicSite.isAllowedApiUrl(url)) {
            throw PixivicException(
                "虾萌接口地址不在官方白名单。",
                PixivicFailureKind.PARSE
            )
        }
        val response = transport.getApi(url)
        if (response.code !in 200..299) throw httpError(response.code)
        return response.body
    }

    private fun httpError(status: Int): PixivicException {
        val kind = when (status) {
            401, 403 -> PixivicFailureKind.AUTH_REQUIRED
            404, 410 -> PixivicFailureKind.NOT_FOUND
            408 -> PixivicFailureKind.NETWORK
            429 -> PixivicFailureKind.RATE_LIMIT
            in 500..599 -> PixivicFailureKind.UNKNOWN
            else -> PixivicFailureKind.UNKNOWN
        }
        val message = when {
            status == 401 || status == 403 ->
                "该内容需要登录或在虾萌官方页面查看。"
            status == 404 || status == 410 -> "虾萌内容不存在。"
            status == 408 -> "虾萌请求超时，请稍后重试。"
            status == 429 -> "虾萌请求过于频繁，请稍后再试。"
            status in 500..599 -> "虾萌服务暂时不可用（HTTP $status），请稍后重试。"
            else -> "虾萌请求失败（HTTP $status），请稍后重试。"
        }
        return PixivicException(message, kind, httpStatus = status)
    }

    private fun requirePage(page: Int) {
        require(page in 1..PixivicSite.MAX_PAGE) { "虾萌翻页位置无效" }
    }

    private fun requirePageSize(pageSize: Int) {
        require(pageSize in 1..MAX_PAGE_SIZE) { "虾萌每页数量无效" }
    }

    companion object {
        const val MAX_PAGE_SIZE = 100
        const val MAX_SPOTLIGHT_LIMIT = 50
    }
}
