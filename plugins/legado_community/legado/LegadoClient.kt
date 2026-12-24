package com.dsh.vbz.plugin.legado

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
import java.net.InetAddress
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class LegadoHttpResponse(
    val code: Int,
    val body: String,
    val finalUrl: String,
    val headers: Map<String, String> = emptyMap()
)

/** 可注入传输层；单测用离线夹具，不联网。 */
interface LegadoTransport {
    suspend fun get(url: String, headers: Map<String, String> = emptyMap()): LegadoHttpResponse
}

/**
 * Legado 书源网络边界：
 *
 * - 只允许 http/https，且目标主机必须等于或属于书源 `bookSourceUrl` 的主机；
 * - 拒绝 userinfo、非标准端口、IP 字面量、localhost/内网域名；
 * - 不携带 Cookie/Authorization 等登录/凭证请求头；
 * - 重定向逐跳重新校验，不自动跟随到白名单外。
 */
class LegadoHostPolicy(sourceUrl: String) {
    private val baseHost: String? = runCatching { URI(sourceUrl.trim()).host }
        .getOrNull()
        ?.lowercase(Locale.ROOT)
        ?.takeIf { it.isNotBlank() }

    fun allowedHost(host: String?): Boolean {
        val base = baseHost ?: return false
        val target = host?.trim()?.lowercase(Locale.ROOT) ?: return false
        if (target.isBlank() || target == "localhost" || target.endsWith(".local")) return false
        if (target == base || target.endsWith(".$base")) return true
        return false
    }

    fun isHostSafe(host: String?): Boolean {
        val value = host?.trim()?.lowercase(Locale.ROOT) ?: return false
        if (value.isBlank() || value == "localhost" || value.endsWith(".local")) return false
        if (value.matches(Regex("^[0-9.]+$")) || value.contains(':')) return false
        if (value == "metadata.google.internal" || value.endsWith(".internal")) return false
        return true
    }

    fun validate(url: String): Boolean {
        val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return false
        if (uri.userInfo != null || uri.rawAuthority?.contains('@') == true) return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "https" && scheme != "http") return false
        val port = uri.port
        if (port != -1 && port != 80 && port != 443) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        if (!isHostSafe(host)) return false
        return allowedHost(host)
    }

    fun resolveAllowed(baseUrl: String, location: String?): String? {
        val href = location?.trim().orEmpty()
        if (href.isEmpty()) return null
        val resolved = runCatching { URI(baseUrl).resolve(href).toString() }.getOrNull() ?: return null
        return resolved.takeIf(::validate)
    }

    companion object {
        /** 供测试/诊断：解析主机并检查是否为明显的内网/IP 字面量。 */
        fun looksPrivateOrIp(host: String): Boolean {
            val value = host.lowercase(Locale.ROOT)
            if (value == "localhost" || value.endsWith(".local")) return true
            if (value.matches(Regex("^[0-9.]+$")) || value.contains(':')) return true
            val ip = runCatching { InetAddress.getByName(value) }.getOrNull()
            return ip?.isLoopbackAddress == true || ip?.isSiteLocalAddress == true
        }
    }
}

class OkHttpLegadoTransport(
    private val client: OkHttpClient = defaultClient(),
    private val allowedUrl: (String) -> Boolean = { url ->
        val uri = runCatching { URI(url) }.getOrNull()
        val scheme = uri?.scheme?.lowercase(Locale.ROOT)
        scheme in setOf("http", "https") &&
            uri?.userInfo == null &&
            uri?.host?.isNotBlank() == true &&
            !LegadoHostPolicy.looksPrivateOrIp(uri!!.host)
    }
) : LegadoTransport {
    override suspend fun get(
        url: String,
        headers: Map<String, String>
    ): LegadoHttpResponse {
        var current = url.trim()
        if (!allowedUrl(current)) throw IOException("已阻止访问 Legado 书源白名单之外的地址")
        var hop = 0
        while (true) {
            val response = executeOnce(current, headers)
            if (response.code in 300..399) {
                val location = response.headers.entries
                    .firstOrNull { it.key.equals("location", ignoreCase = true) }?.value
                    ?: return response
                if (hop >= MAX_REDIRECTS) throw IOException("Legado 书源重定向过多")
                val next = runCatching { URI(current).resolve(location).toString() }.getOrNull()
                    ?: throw IOException("Legado 书源重定向地址无效")
                if (!allowedUrl(next)) {
                    throw IOException("已阻止 Legado 书源跳转到白名单之外的地址")
                }
                current = next
                hop++
                continue
            }
            return response
        }
    }

    private suspend fun executeOnce(
        url: String,
        headers: Map<String, String>
    ): LegadoHttpResponse = suspendCancellableCoroutine { continuation ->
        val requestBuilder = try {
            Request.Builder().url(url).get()
        } catch (_: IllegalArgumentException) {
            continuation.resumeWithException(IOException("Legado 请求地址无效"))
            return@suspendCancellableCoroutine
        }
        requestBuilder.header("User-Agent", BROWSER_USER_AGENT)
            .header("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
        headers.forEach { (name, value) ->
            val lower = name.lowercase(Locale.ROOT)
            if (lower !in FORBIDDEN_HEADERS && name.isNotBlank() && value.isNotBlank()) {
                requestBuilder.header(name, value)
            }
        }
        val call = client.newCall(requestBuilder.build())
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
                            continuation.resumeWithException(IOException("Legado 响应超出大小限制"))
                        }
                        return
                    }
                    val body = try {
                        res.body?.string().orEmpty()
                    } catch (e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                        return
                    }
                    if (body.toByteArray().size > MAX_BODY_BYTES) {
                        if (continuation.isActive) {
                            continuation.resumeWithException(IOException("Legado 响应超出大小限制"))
                        }
                        return
                    }
                    val headers = res.headers.names().associate {
                        it.lowercase(Locale.ROOT) to res.header(it).orEmpty()
                    }
                    if (continuation.isActive) {
                        continuation.resume(
                            LegadoHttpResponse(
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
        private const val MAX_BODY_BYTES = 4 * 1024 * 1024
        private const val MAX_REDIRECTS = 3
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"
        private val FORBIDDEN_HEADERS = setOf(
            "cookie", "authorization", "proxy-authorization", "host", "content-length"
        )

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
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
