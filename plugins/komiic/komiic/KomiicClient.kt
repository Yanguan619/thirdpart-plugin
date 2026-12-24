package com.dsh.vbz.plugin.komiic

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class KomiicHttpResponse(
    val code: Int,
    val body: String
)

data class KomiicImageResponse(
    val code: Int,
    val bytes: ByteArray
)

interface KomiicTransport {
    suspend fun postGraphql(body: String): KomiicHttpResponse

    suspend fun getImage(url: String, ticket: String): KomiicImageResponse
}

interface KomiicReaderRemote {
    suspend fun chapterTickets(chapterId: String): List<KomiicImageTicket>

    suspend fun imageTicket(kid: String): KomiicImageTicket

    suspend fun imageBytes(url: String, ticket: String): ByteArray
}

class OkHttpKomiicTransport(
    private val client: OkHttpClient = defaultClient()
) : KomiicTransport {
    override suspend fun postGraphql(body: String): KomiicHttpResponse {
        if (!KomiicSite.isAllowedMetadataUrl(KomiicSite.QUERY_URL)) {
            throw IOException("Komiic 查询地址不在官方白名单")
        }
        val request = Request.Builder()
            .url(KomiicSite.QUERY_URL)
            .header("User-Agent", KomiicSite.USER_AGENT)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Origin", KomiicSite.BASE_URL)
            .header("Referer", KomiicSite.HOME_URL)
            .post(body.toRequestBody(KomiicClient.JSON_MEDIA_TYPE))
            .build()
        val response = execute(request, MAX_TEXT_BYTES)
        return KomiicHttpResponse(
            code = response.code,
            body = response.bytes.toString(Charsets.UTF_8)
        )
    }

    override suspend fun getImage(url: String, ticket: String): KomiicImageResponse {
        val normalized = KomiicSite.normalizeImageUrl(url)
            ?: throw IOException("非 Komiic 官方图片地址")
        if (ticket.isBlank()) throw IOException("Komiic 图片票据为空")
        val request = Request.Builder()
            .url(normalized)
            .header("User-Agent", KomiicSite.USER_AGENT)
            .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .header("Referer", KomiicSite.HOME_URL)
            .header("X-Image-Ticket", ticket)
            .get()
            .build()
        val response = execute(request, MAX_IMAGE_BYTES)
        return KomiicImageResponse(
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

    private data class RawResponse(
        val code: Int,
        val bytes: ByteArray
    )

    companion object {
        const val MAX_TEXT_BYTES = 4L * 1024L * 1024L
        const val MAX_IMAGE_BYTES = 12L * 1024L * 1024L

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

class KomiicClient(
    private val transport: KomiicTransport = OkHttpKomiicTransport()
) : KomiicReaderRemote {
    suspend fun browse(offset: Int, limit: Int): KomiicWorkPage {
        val variables = buildJsonObject {
            putJsonObject("pagination") {
                put("limit", limit)
                put("offset", offset)
                put("orderBy", "DATE_UPDATED")
                put("asc", true)
                put("status", "")
            }
        }
        val parsed = KomiicParser.parseBrowse(
            query("recentUpdate", RECENT_UPDATE_QUERY, variables)
        )
        return parsed.copy(hasNext = parsed.items.size == limit)
    }

    suspend fun search(query: String): List<KomiicWork> =
        KomiicParser.parseSearch(
            query(
                operationName = "searchComicAndAuthorQuery",
                graphQl = SEARCH_QUERY,
                variables = buildJsonObject { put("keyword", query) }
            )
        )

    suspend fun detail(comicId: String): KomiicWork =
        KomiicParser.parseDetail(
            query(
                operationName = "comicById",
                graphQl = DETAIL_QUERY,
                variables = buildJsonObject { put("comicId", comicId) }
            )
        )

    suspend fun chapters(comicId: String): List<KomiicChapter> =
        KomiicParser.parseChapters(
            query(
                operationName = "chapterByComicId",
                graphQl = CHAPTERS_QUERY,
                variables = buildJsonObject { put("comicId", comicId) }
            )
        )

    override suspend fun chapterTickets(chapterId: String): List<KomiicImageTicket> =
        KomiicParser.parseImageTickets(
            query(
                operationName = "imageTicketsByChapterId",
                graphQl = IMAGE_TICKETS_QUERY,
                variables = buildJsonObject { put("chapterId", chapterId) }
            )
        )

    override suspend fun imageTicket(kid: String): KomiicImageTicket =
        KomiicParser.parseImageTicket(
            query(
                operationName = "getImageTicket",
                graphQl = IMAGE_TICKET_QUERY,
                variables = buildJsonObject { put("kid", kid) }
            )
        )

    override suspend fun imageBytes(url: String, ticket: String): ByteArray {
        val response = transport.getImage(url, ticket)
        if (response.code !in 200..299) throw httpError(response.code, isImage = true)
        if (response.bytes.isEmpty()) {
            throw KomiicException(
                "Komiic 图片内容为空。",
                KomiicFailureKind.PARSE
            )
        }
        return response.bytes
    }

    private suspend fun query(
        operationName: String,
        graphQl: String,
        variables: JsonObject
    ): String {
        val body = buildJsonObject {
            put("operationName", operationName)
            put("query", graphQl)
            put("variables", variables)
        }.toString()
        val response = transport.postGraphql(body)
        if (response.code !in 200..299) throw httpError(response.code, isImage = false)
        return response.body
    }

    private fun httpError(status: Int, isImage: Boolean): KomiicException {
        val kind = when (status) {
            401, 403 -> KomiicFailureKind.BLOCKED
            402 -> KomiicFailureKind.QUOTA
            404, 410 -> KomiicFailureKind.NOT_FOUND
            429 -> KomiicFailureKind.RATE_LIMIT
            else -> KomiicFailureKind.UNKNOWN
        }
        val message = when {
            status == 402 || (status == 403 && isImage) ->
                "已达到 Komiic 图片读取限制或票据失效，请在官方页面读取。"
            status == 401 || status == 403 ->
                "该内容需要登录或完成官方验证，请在 Komiic 官方页面读取。"
            status == 404 || status == 410 -> "Komiic 内容不存在。"
            status == 429 -> "Komiic 请求过于频繁，请稍后再试。"
            else -> "Komiic 请求失败（HTTP $status），请稍后重试。"
        }
        return KomiicException(
            message = message,
            kind = kind,
            httpStatus = status
        )
    }

    companion object {
        val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaTypeOrNull()

        private val RECENT_UPDATE_QUERY = """
            query recentUpdate(${'$'}pagination: Pagination!) {
              recentUpdate(pagination: ${'$'}pagination) {
                id
                title
                status
                year
                imageUrl
                authors { id name }
                categories { id name }
                dateUpdated
                contentType
              }
            }
        """.trimIndent()

        private val SEARCH_QUERY = """
            query searchComicAndAuthorQuery(${'$'}keyword: String!) {
              searchComicsAndAuthors(keyword: ${'$'}keyword) {
                comics {
                  id
                  title
                  status
                  year
                  imageUrl
                  authors { id name }
                  categories { id name }
                  dateUpdated
                  contentType
                }
              }
            }
        """.trimIndent()

        private val DETAIL_QUERY = """
            query comicById(${'$'}comicId: ID!) {
              comicById(comicId: ${'$'}comicId) {
                id
                title
                status
                year
                imageUrl
                authors { id name }
                categories { id name }
                description
                dateCreated
                dateUpdated
                lastBookUpdate
                lastChapterUpdate
                contentType
              }
            }
        """.trimIndent()

        private val CHAPTERS_QUERY = """
            query chapterByComicId(${'$'}comicId: ID!) {
              chaptersByComicId(comicId: ${'$'}comicId) {
                id
                serial
                type
                dateCreated
                dateUpdated
                size
              }
            }
        """.trimIndent()

        private val IMAGE_TICKETS_QUERY = """
            query imageTicketsByChapterId(${'$'}chapterId: ID!) {
              imageTicketsByChapterId(chapterId: ${'$'}chapterId) {
                url
                ticket
                kid
                width
                height
                expiresAt
              }
            }
        """.trimIndent()

        private val IMAGE_TICKET_QUERY = """
            query getImageTicket(${'$'}kid: String!) {
              getImageTicket(kid: ${'$'}kid) {
                url
                ticket
                kid
                width
                height
                expiresAt
              }
            }
        """.trimIndent()
    }
}
