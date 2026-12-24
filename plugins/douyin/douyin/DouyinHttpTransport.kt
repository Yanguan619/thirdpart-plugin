package com.dsh.vbz.plugin.douyin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.util.concurrent.TimeUnit

data class DouyinHttpResponse(
    val code: Int,
    val body: ByteArray,
    val contentType: String?,
)

data class DouyinDownloadOutcome(
    val code: Int,
    val bytes: Long,
    val finalUrl: String,
)

/** 可注入传输层：单测用 fake，不联网；生产实现为无 Cookie、无磁盘缓存的 OkHttp。 */
interface DouyinHttpTransport {
    suspend fun postJson(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeoutSeconds: Long,
    ): DouyinHttpResponse

    suspend fun getBytes(
        url: String,
        headers: Map<String, String>,
        timeoutSeconds: Long,
    ): DouyinHttpResponse

    suspend fun downloadToFile(
        url: String,
        headers: Map<String, String>,
        timeoutSeconds: Long,
        target: File,
    ): DouyinDownloadOutcome
}

object DouyinMediaHeaders {
    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36"
    const val REFERER = "https://www.douyin.com/"

    fun media(): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Referer" to REFERER,
    )
}

class OkHttpDouyinTransport : DouyinHttpTransport {
    private val baseClient = OkHttpClient.Builder()
        .cookieJar(CookieJar.NO_COOKIES)
        .cache(null)
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun client(timeoutSeconds: Long): OkHttpClient =
        baseClient.newBuilder()
            .callTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()

    override suspend fun postJson(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeoutSeconds: Long,
    ): DouyinHttpResponse = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .headers(okhttp3.Headers.Builder().apply { headers.forEach { (k, v) -> add(k, v) } }.build())
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        client(timeoutSeconds).newCall(request).execute().use { response ->
            DouyinHttpResponse(
                code = response.code,
                body = response.body?.bytes() ?: ByteArray(0),
                contentType = response.header("Content-Type"),
            )
        }
    }

    override suspend fun getBytes(
        url: String,
        headers: Map<String, String>,
        timeoutSeconds: Long,
    ): DouyinHttpResponse = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .headers(okhttp3.Headers.Builder().apply { headers.forEach { (k, v) -> add(k, v) } }.build())
            .get()
            .build()
        client(timeoutSeconds).newCall(request).execute().use { response ->
            DouyinHttpResponse(
                code = response.code,
                body = response.body?.bytes() ?: ByteArray(0),
                contentType = response.header("Content-Type"),
            )
        }
    }

    override suspend fun downloadToFile(
        url: String,
        headers: Map<String, String>,
        timeoutSeconds: Long,
        target: File,
    ): DouyinDownloadOutcome = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url(url)
            .headers(okhttp3.Headers.Builder().apply { headers.forEach { (k, v) -> add(k, v) } }.build())
            .get()
            .build()
        client(timeoutSeconds).newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                return@withContext DouyinDownloadOutcome(
                    code = response.code,
                    bytes = 0,
                    finalUrl = response.request.url.toString(),
                )
            }
            target.parentFile?.mkdirs()
            var total = 0L
            response.body?.byteStream()?.use { input ->
                target.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        total += read
                    }
                }
            }
            DouyinDownloadOutcome(
                code = response.code,
                bytes = total,
                finalUrl = response.request.url.toString(),
            )
        }
    }
}
