package com.dsh.vbz.plugin.fanqie.native

import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 番茄官方原生接口传输层（内存请求，不读/不写 Cookie 与磁盘缓存）。 */
interface FanqieNativeTransport {
    suspend fun execute(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?
    ): FanqieNativeResponse
}

data class FanqieNativeResponse(
    val status: Int,
    val body: ByteArray,
    val headers: Map<String, String>
) {
    fun header(name: String): String? = headers.entries
        .firstOrNull { it.key.equals(name, ignoreCase = true) }
        ?.value

    fun bodyText(): String = body.toString(Charsets.UTF_8)
}

/**
 * 设备注册/部分官方接口由调用方显式带 `Accept-Encoding: gzip`，OkHttp 不会
 * 透明解压；收到 gzip 包体时统一在内存解压（支持多层，避免把二进制交给 JSON 解析）。
 */
internal fun decodeFanqieGzipBody(raw: ByteArray): ByteArray {
    var current = raw
    var depth = 0
    while (depth < 3 && current.size >= 2 &&
        current[0] == 0x1F.toByte() && current[1] == 0x8B.toByte()
    ) {
        current = com.dsh.vbz.plugin.fanqie.protocol.FanqieCrypto.gunzipCapped(
            current,
            64 * 1024 * 1024
        )
        depth++
    }
    return current
}

/**
 * 官方域名白名单。
 *
 * 只允许番茄/红果官方 API 与官方图片/媒体域名；拒绝 userInfo、非默认端口和
 * 相似后缀域名（如 `fanqienovel.com.evil.example`）。
 */
object FanqieNativeHosts {
    private val apiHosts = setOf(
        "api5-normal-sinfonlinea.fqnovel.com",
        "api5-normal-sinfonlineb.fqnovel.com",
        "api5-normal-sinfonlinec.fqnovel.com",
        "api.fanqiesdk.com",
        "novel.snssdk.com",
        "reading.snssdk.com",
        "log.snssdk.com",
        "ichannel.snssdk.com",
        "log5-applog-lq.fqnovel.com",
        "log5-applog-lf.fqnovel.com",
        "api5-sinfonlineb.novelfm.com",
        "novelfm-hl.snssdk.com",
        "fanqienovel.com",
        "m.fanqienovel.com"
    )

    private val mediaSuffixes = listOf(
        "byteimg.com",
        "fqnovelpic.com",
        "snssdk.com",
        "fqnovel.com",
        "novelfm.com",
        // 2026-12-24 模拟器 release 网络探针：听书/短剧/漫剧真实媒体 CDN 域名（官方 vod）。
        "fqnovelvod.com",
        "qznovelvod.com"
    )

    fun isOfficialApiUrl(url: String): Boolean = parse(url)?.let { it.first in apiHosts } == true

    fun isOfficialMediaUrl(url: String): Boolean {
        val parsed = parse(url) ?: return false
        if (parsed.second != "https" && parsed.second != "http") return false
        val host = parsed.first
        if (host in apiHosts) return true
        return mediaSuffixes.any { suffix -> host == suffix || host.endsWith(".$suffix") }
    }

    private fun parse(url: String): Pair<String, String>? {
        val value = url.trim()
        val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        if (uri.userInfo != null || uri.rawAuthority?.contains('@') == true) return null
        val port = uri.port
        if (port != -1 && port != 80 && port != 443) return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        if (host.isEmpty()) return null
        return host to scheme
    }
}

class OkHttpFanqieNativeTransport(
    private val client: OkHttpClient = defaultClient()
) : FanqieNativeTransport {
    override suspend fun execute(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: ByteArray?
    ): FanqieNativeResponse {
        if (!FanqieNativeHosts.isOfficialApiUrl(url) && !FanqieNativeHosts.isOfficialMediaUrl(url)) {
            throw IOException("只能访问番茄官方域名。")
        }
        return suspendCancellableCoroutine { continuation ->
            val builder = try {
                Request.Builder().url(url)
            } catch (_: IllegalArgumentException) {
                continuation.resumeWithException(IOException("请求地址无效。"))
                return@suspendCancellableCoroutine
            }
            for ((key, value) in headers) {
                if (key.equals("host", ignoreCase = true) ||
                    key.equals("content-length", ignoreCase = true) ||
                    key.equals("connection", ignoreCase = true)
                ) continue
                builder.header(key, value)
            }
            if (body != null) {
                val contentType = headers.firstOrNull { it.first.equals("Content-Type", ignoreCase = true) }
                    ?.second?.toMediaTypeOrNull()
                builder.method(method.uppercase(Locale.ROOT), body.toRequestBody(contentType))
            } else {
                builder.method(method.uppercase(Locale.ROOT), null)
            }
            val call = client.newCall(builder.build())
            continuation.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { res ->
                        val declared = res.body?.contentLength() ?: -1L
                        if (declared > MAX_BODY_BYTES) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(IOException("番茄响应超出大小限制。"))
                            }
                            return
                        }
                        val rawBytes = try {
                            res.body?.bytes() ?: ByteArray(0)
                        } catch (e: IOException) {
                            if (continuation.isActive) continuation.resumeWithException(e)
                            return
                        }
                        val bytes = decodeFanqieGzipBody(rawBytes)
                        if (bytes.size > MAX_BODY_BYTES) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(IOException("番茄响应超出大小限制。"))
                            }
                            return
                        }
                        val map = LinkedHashMap<String, String>()
                        for (name in res.headers.names()) {
                            map[name.lowercase(Locale.ROOT)] = res.header(name).orEmpty()
                        }
                        if (continuation.isActive) {
                            continuation.resume(
                                FanqieNativeResponse(
                                    status = res.code,
                                    body = bytes,
                                    headers = map
                                )
                            )
                        }
                    }
                }
            })
        }
    }

    companion object {
        private const val MAX_BODY_BYTES = 160L * 1024 * 1024


        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(45, TimeUnit.SECONDS)
            .callTimeout(180, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .build()
    }
}

/** Go `url.Values.Encode` 风格编码（键排序，空格为 `+`）。 */
object FanqieQuery {
    fun escape(value: String): String {
        val out = StringBuilder(value.length)
        for (byte in value.encodeToByteArray()) {
            val c = byte.toInt() and 0xFF
            if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
            ) {
                out.append(c.toChar())
            } else if (c == ' '.code) {
                out.append('+')
            } else {
                out.append('%')
                out.append("0123456789ABCDEF"[c ushr 4])
                out.append("0123456789ABCDEF"[c and 15])
            }
        }
        return out.toString()
    }

    fun sorted(params: List<Pair<String, String>>): String = params
        .sortedBy { it.first }
        .joinToString("&") { (k, v) -> "${escape(k)}=${escape(v)}" }

    fun sortedDistinct(params: List<Pair<String, String>>): List<Pair<String, String>> {
        val map = LinkedHashMap<String, String>()
        for ((k, v) in params) map[k] = v
        return map.entries.map { it.key to it.value }.sortedBy { it.first }
    }
}
