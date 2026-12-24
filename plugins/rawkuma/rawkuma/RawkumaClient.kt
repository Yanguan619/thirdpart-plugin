package com.dsh.vbz.plugin.rawkuma

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class RawkumaHttpResponse(
    val code: Int,
    val body: String,
    val finalUrl: String,
    val location: String? = null
)

interface RawkumaTransport {
    suspend fun get(url: String): RawkumaHttpResponse

    suspend fun postMultipart(
        url: String,
        fields: Map<String, String>
    ): RawkumaHttpResponse

    suspend fun getBytes(url: String, headers: Map<String, String>): ByteArray
}

interface RawkumaReaderRemote {
    suspend fun chapterContent(slug: String, chapterId: String): RawkumaChapterContent

    suspend fun imageBytes(url: String, headers: Map<String, String>): ByteArray
}

class OkHttpRawkumaTransport(
    private val client: OkHttpClient = defaultClient()
) : RawkumaTransport {
    override suspend fun get(url: String): RawkumaHttpResponse {
        var current = url.trim()
        var redirects = 0
        while (true) {
            if (!RawkumaSite.isAllowedMetadataUrl(current)) {
                throw IOException("非 Rawkuma 官方页地址")
            }
            val response = executeOnce(current, RequestKind.GET)
            if (response.code !in 300..399) return response
            val location = response.location?.trim().orEmpty()
            if (location.isEmpty() || redirects >= MAX_REDIRECTS) return response.withoutLocation()
            val next = java.net.URI(current).resolve(location).toString()
            if (!RawkumaSite.isAllowedMetadataUrl(next)) {
                throw IOException("已阻止跳转到非 Rawkuma 官方地址")
            }
            current = next
            redirects++
        }
    }

    override suspend fun postMultipart(
        url: String,
        fields: Map<String, String>
    ): RawkumaHttpResponse {
        if (!RawkumaSite.isAllowedMetadataUrl(url)) {
            throw IOException("非 Rawkuma 官方接口地址")
        }
        return executeOnce(url.trim(), RequestKind.POST_MULTIPART, fields).withoutLocation()
    }

    override suspend fun getBytes(
        url: String,
        headers: Map<String, String>
    ): ByteArray {
        if (!RawkumaSite.isAllowedImageUrl(url)) {
            throw IOException("非 Rawkuma 官方图源地址")
        }
        return executeBytesOnce(url.trim(), headers)
    }

    private suspend fun executeOnce(
        url: String,
        kind: RequestKind,
        fields: Map<String, String> = emptyMap()
    ): RawkumaHttpResponse = suspendCancellableCoroutine { continuation ->
        val builder = try {
            Request.Builder()
                .url(url)
                .header("User-Agent", RawkumaSite.USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "en-US,en;q=0.9")
        } catch (e: IllegalArgumentException) {
            continuation.resumeWithException(IOException("请求地址无效", e))
            return@suspendCancellableCoroutine
        }
        when (kind) {
            RequestKind.GET -> builder.get()
            RequestKind.POST_MULTIPART -> {
                val body = MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .apply {
                        fields.forEach { (name, value) -> addFormDataPart(name, value) }
                    }
                    .build()
                builder.post(body)
            }
        }
        val call = client.newCall(builder.build())
        continuation.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                if (call.isCanceled()) continuation.cancel() else continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { result ->
                    try {
                        val bytes = readLimited(result, MAX_TEXT_BYTES)
                        if (continuation.isActive) {
                            continuation.resume(
                                RawkumaHttpResponse(
                                    code = result.code,
                                    body = bytes.toString(Charsets.UTF_8),
                                    finalUrl = result.request.url.toString(),
                                    location = result.header("Location")
                                )
                            )
                        }
                    } catch (e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            }
        })
    }

    private suspend fun executeBytesOnce(
        url: String,
        headers: Map<String, String>
    ): ByteArray = suspendCancellableCoroutine { continuation ->
        val builder = try {
            Request.Builder()
                .url(url)
                .header("User-Agent", RawkumaSite.USER_AGENT)
                .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
        } catch (e: IllegalArgumentException) {
            continuation.resumeWithException(IOException("图片地址无效", e))
            return@suspendCancellableCoroutine
        }
        headers.forEach { (name, value) ->
            if (name.isNotBlank() && value.isNotBlank()) builder.header(name, value)
        }
        val call = client.newCall(builder.get().build())
        continuation.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (!continuation.isActive) return
                if (call.isCanceled()) continuation.cancel() else continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { result ->
                    try {
                        if (!result.isSuccessful) {
                            throw IOException("图片请求失败（HTTP ${result.code}）")
                        }
                        val bytes = readLimited(result, MAX_IMAGE_BYTES)
                        if (bytes.isEmpty()) throw IOException("图片内容为空")
                        if (continuation.isActive) continuation.resume(bytes)
                    } catch (e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            }
        })
    }

    private fun readLimited(response: Response, limit: Long): ByteArray {
        val body = response.body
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

    private fun RawkumaHttpResponse.withoutLocation(): RawkumaHttpResponse =
        copy(location = null)

    private enum class RequestKind {
        GET,
        POST_MULTIPART
    }

    companion object {
        const val MAX_REDIRECTS = 3
        const val MAX_TEXT_BYTES = 20L * 1024L * 1024L
        const val MAX_IMAGE_BYTES = 12L * 1024L * 1024L

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .callTimeout(5, TimeUnit.SECONDS)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }
}

class RawkumaClient(
    private val transport: RawkumaTransport = OkHttpRawkumaTransport()
) : RawkumaReaderRemote {
    suspend fun browse(page: Int): RawkumaSearchPage = search("", page)

    suspend fun search(query: String, page: Int): RawkumaSearchPage {
        val nonceResponse = transport.get(RawkumaSite.nonceUrl())
        ensureSuccess(nonceResponse, "Rawkuma 搜索校验信息加载失败")
        val nonce = RawkumaParser.parseNonce(nonceResponse.body)
            ?: throw RawkumaException("Rawkuma 搜索校验信息格式异常")
        val fields = linkedMapOf(
            "nonce" to nonce,
            "query" to RawkumaSite.normalizeQuery(query),
            "page" to page.toString(),
            "genre" to "[]",
            "genre_exclude" to "[]",
            "author" to "[]",
            "artist" to "[]",
            "project" to "0",
            "type" to "[]",
            "status" to "[]",
            "order" to "desc",
            "orderby" to "popular",
            "inclusion" to "OR",
            "exclusion" to "OR"
        )
        val response = transport.postMultipart(RawkumaSite.advancedSearchUrl(), fields)
        ensureSuccess(response, "Rawkuma 搜索失败")
        val parsed = try {
            RawkumaParser.parseSearchPage(response.body)
        } catch (e: RawkumaParseException) {
            throw RawkumaException(e.message ?: "Rawkuma 搜索结果解析失败", cause = e)
        }
        return parsed.copy(hasNextPage = RawkumaParser.hasNextPage(response.body, page))
    }

    suspend fun detail(slug: String): RawkumaDetail {
        val normalized = RawkumaSite.normalizeSlug(slug)
            ?: throw RawkumaException("Rawkuma 作品编号无效")
        val response = transport.get(RawkumaSite.detailUrl(normalized))
        ensureSuccess(response, "Rawkuma 作品详情加载失败")
        return try {
            RawkumaParser.parseDetail(normalized, response.body)
        } catch (e: RawkumaParseException) {
            throw RawkumaException(e.message ?: "Rawkuma 作品详情解析失败", cause = e)
        }
    }

    override suspend fun chapterContent(
        slug: String,
        chapterId: String
    ): RawkumaChapterContent {
        val normalizedSlug = RawkumaSite.normalizeSlug(slug)
            ?: throw RawkumaException("Rawkuma 作品编号无效")
        val normalizedChapter = RawkumaSite.normalizeChapterId(chapterId)
            ?: throw RawkumaException("Rawkuma 章节编号无效")
        val response = transport.get(RawkumaSite.chapterUrl(normalizedSlug, normalizedChapter))
        ensureSuccess(response, "Rawkuma 章节加载失败")
        return try {
            RawkumaParser.parseChapterContent(normalizedChapter, response.body)
        } catch (e: RawkumaParseException) {
            throw RawkumaException(e.message ?: "Rawkuma 章节解析失败", cause = e)
        }
    }

    override suspend fun imageBytes(url: String, headers: Map<String, String>): ByteArray {
        val normalized = RawkumaSite.normalizeImageUrl(url)
            ?: throw RawkumaException("Rawkuma 图片地址无效")
        return try {
            transport.getBytes(normalized, headers)
        } catch (e: IOException) {
            throw RawkumaException("Rawkuma 图片加载失败", cause = e)
        }
    }

    private fun ensureSuccess(response: RawkumaHttpResponse, fallback: String) {
        if (response.code !in 200..299) {
            throw RawkumaException("$fallback（HTTP ${response.code}）", httpStatus = response.code)
        }
    }
}
