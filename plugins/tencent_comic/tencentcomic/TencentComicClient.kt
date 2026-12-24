package com.dsh.vbz.plugin.tencentcomic

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

class TencentComicException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Reads the public pages and public chapter images of ac.qq.com.
 *
 * - 不携带 Cookie / Authorization / WebView 登录态：OkHttp 显式使用
 *   [CookieJar.NO_COOKIES]，与 WebView 的 CookieManager 完全隔离；
 * - 元数据与章节页只请求桌面 UA 的公开 PC 页面；
 * - 章节页解析见 [TencentComicReaderParser]（nonce 受限求值 + 去噪 + Base64）；
 * - 图片只从官方 `manhua.acimg.cn` 拉取，不跟随跳转、限制大小、校验图片魔数；
 * - 登录/付费/验证码仍由应用内官方 WebView 处理，本客户端不处理账号态。
 */
class TencentComicClient {
    private val pageClient: OkHttpClient = newPageHttpClient()
    private val imageClient: OkHttpClient = newImageHttpClient()

    suspend fun search(query: String, page: Int = 1): TencentComicSearchPage =
        withContext(Dispatchers.IO) {
            val html = get(TencentComicUrls.search(query, page), NOT_FOUND_WORK)
            TencentComicParser.parseSearch(html)
        }

    suspend fun detail(id: String): TencentComicDetail = withContext(Dispatchers.IO) {
        val url = TencentComicUrls.detail(id)
        if (!TencentComicWebPolicy.isAllowedPageUrl(url)) {
            throw TencentComicException("作品地址不在腾讯动漫官方域名内")
        }
        val html = get(url, NOT_FOUND_WORK)
        TencentComicParser.parseDetail(html, id)
    }

    /** 拉取桌面章节页 HTML；传给 [TencentComicReaderParser] 解析，不在此处求值/解码。 */
    suspend fun chapterHtml(url: String): String = withContext(Dispatchers.IO) {
        if (!TencentComicWebPolicy.isAllowedPageUrl(url)) {
            throw TencentComicException("章节地址不在腾讯动漫官方域名内，已停止加载。")
        }
        get(url, NOT_FOUND_CHAPTER)
    }

    /**
     * 拉取一章中的一页公开图片。调用方（阅读器）只在用户进入免费章节后按需调用。
     *
     * 安全边界：官方图片域白名单、https、不跟随 3xx、不发送 Cookie/Authorization、
     * 单张大小上限 [maxBytes]、响应必须是 JPEG/PNG/WebP/GIF。
     */
    suspend fun imageBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxBytes: Long = MAX_IMAGE_BYTES
    ): ByteArray = withContext(Dispatchers.IO) {
        require(maxBytes > 0L) { "maxBytes 必须大于 0" }
        if (!TencentComicWebPolicy.isAllowedImageUrl(url)) {
            throw TencentComicException("章节图片地址不在腾讯动漫官方图片域名内，已停止加载。")
        }
        val builder = Request.Builder().url(url).get()
        var hasUserAgent = false
        headers.forEach { (name, value) ->
            val lower = name.trim().lowercase()
            if (lower == "cookie" || lower == "authorization" || lower == "proxy-authorization") {
                return@forEach
            }
            if (name.isNotBlank() && value.isNotBlank()) {
                if (lower == "user-agent") hasUserAgent = true
                builder.header(name, value)
            }
        }
        if (!hasUserAgent) builder.header("User-Agent", TencentComicWebPolicy.DESKTOP_USER_AGENT)

        val response = try {
            imageClient.newCall(builder.build()).execute()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw TencentComicException("图片加载失败，请检查网络后重试。", e)
        }
        response.use { result ->
            val code = result.code
            when {
                code in 300..399 -> throw TencentComicException("图片地址发生跳转，已停止加载。")
                code == 403 -> throw TencentComicException("图片访问被拒绝（HTTP 403），请在腾讯动漫官方页面查看。")
                code == 429 -> throw TencentComicException("图片请求过于频繁（HTTP 429），请稍后重试。")
                code in 500..599 -> throw TencentComicException("图片服务器暂时不可用（HTTP $code），请稍后重试。")
                !result.isSuccessful -> throw TencentComicException("图片请求失败（HTTP $code），请稍后重试。")
            }
            val body = result.body ?: throw TencentComicException("图片内容为空，请稍后重试。")
            val declared = body.contentLength()
            if (declared > maxBytes) {
                throw TencentComicException("图片文件过大，已停止加载。")
            }
            val source = body.source()
            val hasMore = try {
                source.request(maxBytes + 1)
            } catch (e: IOException) {
                throw TencentComicException("图片加载失败，请检查网络后重试。", e)
            }
            if (hasMore || source.buffer.size > maxBytes) {
                throw TencentComicException("图片文件过大，已停止加载。")
            }
            val bytes = try {
                source.readByteArray()
            } catch (e: IOException) {
                throw TencentComicException("图片加载失败，请检查网络后重试。", e)
            }
            if (bytes.isEmpty()) {
                throw TencentComicException("图片内容为空，请稍后重试。")
            }
            if (bytes.size.toLong() > maxBytes) {
                throw TencentComicException("图片文件过大，已停止加载。")
            }
            if (!TencentComicWebPolicy.looksLikeImage(bytes)) {
                throw TencentComicException("图片内容无法识别，可能已失效，请稍后重试。")
            }
            bytes
        }
    }

    private fun get(url: String, notFoundMessage: String): String {
        var current = url
        var redirects = 0
        while (true) {
            if (!TencentComicWebPolicy.isAllowedPageUrl(current)) {
                throw TencentComicException("请求地址不在腾讯动漫官方域名内，已停止加载。")
            }
            val request = Request.Builder()
                .url(current)
                .header("User-Agent", TencentComicWebPolicy.DESKTOP_USER_AGENT)
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .header(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
                )
                .get()
                .build()
            val response = try {
                pageClient.newCall(request).execute()
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                throw TencentComicException("无法连接腾讯动漫，请检查网络后重试", e)
            }
            val redirectTarget: String? = response.use { result ->
                val code = result.code
                if (code in 300..399) {
                    val location = result.header("Location")
                        ?: throw TencentComicException("页面发生异常跳转，已停止加载。")
                    val resolved = result.request.url.resolve(location)
                        ?: throw TencentComicException("页面发生异常跳转，已停止加载。")
                    val next = resolved.toString()
                    if (!TencentComicWebPolicy.isAllowedPageUrl(next)) {
                        throw TencentComicException("页面发生站外跳转，已停止加载。")
                    }
                    return@use next
                }
                when {
                    code == 403 -> throw TencentComicException("访问被拒绝（HTTP 403），请稍后在腾讯动漫官方页面查看。")
                    code == 429 -> throw TencentComicException("请求过于频繁（HTTP 429），请稍后重试。")
                    code in 500..599 -> throw TencentComicException("腾讯动漫服务器暂时不可用（HTTP $code），请稍后重试。")
                    !result.isSuccessful -> throw TencentComicException("腾讯动漫返回 $code，请稍后重试。")
                }
                val body = result.body?.string()
                    ?: throw TencentComicException("腾讯动漫返回了空页面")
                if (body.contains("<title>错误提示 - 腾讯动漫</title>")) {
                    throw TencentComicException(notFoundMessage)
                }
                return body
            }
            redirects += 1
            if (redirects > MAX_PAGE_REDIRECTS) {
                throw TencentComicException("页面跳转次数过多，已停止加载。")
            }
            current = redirectTarget ?: throw TencentComicException("页面发生异常跳转，已停止加载。")
        }
    }

    companion object {
        const val MAX_IMAGE_BYTES = 12L * 1024 * 1024
        private const val MAX_PAGE_REDIRECTS = 3
        private const val NOT_FOUND_WORK = "作品不存在或已下架"
        private const val NOT_FOUND_CHAPTER = "章节不存在或已下架，请稍后重试。"

        /** 页面请求客户端：显式不保存 Cookie、无登录态；不自动跟随跳转（由 get() 白名单校验后手动跟随）。 */
        internal fun newPageHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        /**
         * 图片请求客户端：不保存 Cookie、不自动跟随跳转，防止 CDN 把请求带到站外。
         * 不自动重试 403/429/5xx。
         */
        internal fun newImageHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }
}
