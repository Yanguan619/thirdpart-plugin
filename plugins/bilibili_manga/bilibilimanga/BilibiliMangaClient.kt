package com.dsh.vbz.plugin.bilibilimanga

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import java.io.IOException
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.random.Random

private const val IMAGE_TOO_LARGE_MESSAGE = "图片文件过大（超过 12MB），已停止加载。"

private class ImageByteLimit(val maxBytes: Long)

data class BilibiliHttpResponse(
    val code: Int,
    val body: ByteArray,
    val finalUrl: String,
    val contentType: String? = null,
    val contentLength: Long = -1L
)

fun interface BilibiliHttpTransport {
    fun execute(request: Request): BilibiliHttpResponse
}

private class OkHttpBilibiliTransport : BilibiliHttpTransport {
    private val http = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .followRedirects(false)
        .build()

    override fun execute(request: Request): BilibiliHttpResponse {
        http.newCall(request).execute().use { response ->
            val responseBody = response.body
            val contentLength = responseBody?.contentLength() ?: -1L
            val maxBytes = request.tag(ImageByteLimit::class.java)?.maxBytes
            if (maxBytes != null && contentLength > maxBytes) {
                throw BilibiliMangaException(IMAGE_TOO_LARGE_MESSAGE)
            }
            val body = if (maxBytes != null && responseBody != null) {
                val buffer = Buffer()
                val source = responseBody.source()
                while (true) {
                    val read = source.read(buffer, 8192L)
                    if (read == -1L) break
                    if (buffer.size > maxBytes) throw BilibiliMangaException(IMAGE_TOO_LARGE_MESSAGE)
                }
                buffer.readByteArray()
            } else {
                responseBody?.bytes() ?: ByteArray(0)
            }
            return BilibiliHttpResponse(
                code = response.code,
                body = body,
                finalUrl = response.request.url.toString(),
                contentType = response.header("Content-Type"),
                contentLength = contentLength
            )
        }
    }
}

/**
 * 哔哩哔哩漫画匿名数据层：twirp 公开接口 + H5 签名/解密 + 图片解密。
 *
 * Cookie 边界：请求中的 Cookie 仅含由官方匿名指纹接口
 * `https://api.bilibili.com/x/frontend/finger/spi` 获取的 buvid3/buvid4（匿名设备指纹），
 * 只在内存保存、随匿名公开请求发送、不落盘；不读取/注入用户账号 Cookie 或 WebView 登录态，
 * 不调用账号/付费/验证码接口。登录、付费与验证码仍在应用内 WebView 完成。
 * 锁定章节在请求图片前直接拒绝，不实现 DRM/付费绕过。
 */
class BilibiliMangaClient(
    private val transport: BilibiliHttpTransport = OkHttpBilibiliTransport(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val timeZone: () -> String = { TimeZone.getDefault().id },
    private val minRequestIntervalMs: Long = 500L
) {
    private val m2Seed: Long = Random.nextLong().let { if (it == 0L) 1L else it }
    private val keyPair by lazy {
        KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
    }
    private val m1: String by lazy {
        Base64.getEncoder().encodeToString(Ece.publicKeyToRaw(keyPair.public as ECPublicKey))
    }
    private val m2: String by lazy {
        val fingerprint = M2.fingerprint(DESKTOP_UA, ACCEPT_LANGUAGE, timeZone(), m2Seed)
        M2.fromBase64(Base64.getEncoder().encodeToString(fingerprint.encodeToByteArray()))
    }

    private val buvidLock = Mutex()
    @Volatile
    private var buvid: Pair<String, String>? = null

    private val rateLock = Mutex()
    private var lastRequestAt = 0L

    suspend fun search(query: String, page: Int = 1): BilibiliMangaSearchPage {
        val keyword = query.trim().replace(Regex("\\s+"), " ")
        if (keyword.isEmpty()) throw BilibiliMangaException("请输入作品名或作者")
        if (page < 1) throw BilibiliMangaException("页码无效")
        val body = buildJsonObject {
            put("key_word", keyword)
            put("page_num", page)
            put("page_size", PAGE_SIZE)
        }.toString()
        val payload = twirp("Search", body, BilibiliMangaSite.searchUrl(keyword))
        return BilibiliMangaParser.parseSearch(payload)
    }

    suspend fun detail(comicId: String): BilibiliMangaDetail {
        val id = comicId.trim().toIntOrNull() ?: throw BilibiliMangaException("无效的作品编号")
        val body = buildJsonObject { put("comic_id", id) }.toString()
        val payload = twirp(
            method = "ComicDetail",
            body = body,
            from = BilibiliMangaSite.detailUrl(id.toString()),
            idField = id.toString()
        )
        return BilibiliMangaParser.parseDetail(payload)
    }

    /** 锁定章节在请求 GetImageIndex 前就拒绝；只允许公开免费章节走原生阅读。 */
    suspend fun pages(chapter: BilibiliMangaChapter): List<BilibiliMangaPage> {
        // isPaywalled 对锁定字段缺失/异常也返回 true：未知锁定状态先拒绝，不请求图片。
        if (chapter.isPaywalled) {
            throw BilibiliMangaException("该章节需要登录或付费，请在应用内官方页面阅读。")
        }
        val epId = chapter.id.trim().toIntOrNull() ?: throw BilibiliMangaException("无效的章节编号")
        val body = buildJsonObject {
            put("ep_id", epId)
            put("m2", m2)
        }.toString()
        val payload = twirp(
            method = "GetImageIndex",
            body = body,
            from = BilibiliMangaSite.chapterUrl(chapter.comicId, chapter.id),
            idField = epId.toString()
        )
        return BilibiliMangaParser.parseImageIndex(payload)
    }

    /** 为单页向 ImageToken 换取短时效图片地址；内部完成 UltraSign 与 bytesData 解密。 */
    suspend fun imageUrl(chapter: BilibiliMangaChapter, page: BilibiliMangaPage): String =
        imageUrl(
            chapterUrl = BilibiliMangaSite.chapterUrl(chapter.comicId, chapter.id),
            pagePath = page.path
        )

    private suspend fun imageUrl(chapterUrl: String, pagePath: String): String {
        val urls = buildJsonArray { add(JsonPrimitive(pagePath + IMAGE_QUALITY)) }.toString()
        val body = buildJsonObject {
            put("urls", urls)
            put("m1", m1)
        }.toString()
        val payload = twirp(
            method = "ImageToken",
            body = body,
            from = chapterUrl,
            idField = urls
        )
        val token = BilibiliMangaParser.parseImageTokens(payload).singleOrNull()
            ?: throw BilibiliMangaException("官方未返回该页的图片令牌")
        return token.toHttpUrl().newBuilder().addQueryParameter("code", "DanmakuInfo").build().toString()
    }

    /**
     * 读取一页图片并在内存中解密 `cpx`；不写文件、不提供下载。
     * `page.url` 约定为 `<chapterUrl>#<imagePath>`，与共享阅读器的 Page URL 兼容。
     */
    suspend fun loadPageImage(pageUrl: String): ByteArray = withContext(Dispatchers.IO) {
        val parsed = pageUrl.toHttpUrl()
        val chapterUrl = parsed.newBuilder().fragment(null).build().toString()
        val pagePath = parsed.fragment ?: throw BilibiliMangaException("图片页地址缺少图片路径")
        loadPageImage(chapterUrl, pagePath)
    }

    suspend fun loadPageImage(chapterUrl: String, pagePath: String): ByteArray = withContext(Dispatchers.IO) {
        // 图片字节只交给共享 ComicPageCache 做内存 LRU；本客户端不保留引用、不落盘。
        val url = imageUrl(chapterUrl, pagePath)
        loadImageUrl(url)
    }

    internal suspend fun loadImageUrl(url: String): ByteArray {
        val parsedImageUrl = try {
            url.toHttpUrl()
        } catch (e: IllegalArgumentException) {
            throw BilibiliMangaException("图片地址无效，已停止加载。")
        }
        if (!BilibiliMangaSite.isAllowedImageHost(parsedImageUrl.host)) {
            throw BilibiliMangaException("图片地址不在官方 CDN 域名内，已停止加载。")
        }
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", DESKTOP_UA)
            .header("Accept-Language", ACCEPT_LANGUAGE)
            .header("Accept", "image/avif,image/webp,image/png,image/*,*/*;q=0.8")
            .header("Referer", BilibiliMangaSite.HOME)
            .tag(ImageByteLimit::class.java, ImageByteLimit(MAX_IMAGE_BYTES))
            .get()
            .build()
        val response = execute(request, "无法连接哔哩哔哩漫画图片服务器，请检查网络后重试")
        if (response.code == 403 || response.code == 429) {
            throw BilibiliMangaException("图片服务器限制了请求（HTTP ${response.code}），请稍后重试。")
        }
        if (response.code !in 200..299) {
            throw BilibiliMangaException("图片返回 HTTP ${response.code}，可能已失效，请重试。")
        }
        if (response.contentLength > MAX_IMAGE_BYTES || response.body.size.toLong() > MAX_IMAGE_BYTES) {
            throw BilibiliMangaException(IMAGE_TOO_LARGE_MESSAGE)
        }
        if (response.body.isEmpty()) throw BilibiliMangaException("图片返回了空内容")
        val finalUrl = response.finalUrl.toHttpUrl()
        if (!BilibiliMangaSite.isAllowedImageHost(finalUrl.host)) {
            throw BilibiliMangaException("图片地址不在官方 CDN 域名内，已停止加载。")
        }
        val cpx = finalUrl.queryParameter("cpx")
        val imageBytes = if (cpx == null) {
            response.body
        } else {
            val ts = finalUrl.queryParameter("ts")?.let { runCatching { it.toLong(16) }.getOrNull() }
                ?: throw BilibiliMangaException("图片地址缺少有效的时间戳")
            try {
                ImageCipher.decrypt(response.body, decodeBase64(cpx), ts, keyPair.private)
            } catch (e: Exception) {
                throw BilibiliMangaException("图片解密失败，请重试或在应用内官网阅读。")
            }
        }
        if (imageBytes.size.toLong() > MAX_IMAGE_BYTES) {
            throw BilibiliMangaException(IMAGE_TOO_LARGE_MESSAGE)
        }
        return imageBytes
    }

    private suspend fun twirp(
        method: String,
        body: String,
        from: String,
        idField: String? = null
    ): String {
        val (buvid3, buvid4) = ensureBuvid()
        awaitApiSlot()
        val signed = idField != null
        val url = "https://manga.bilibili.com/twirp/comic.v1.Comic/$method".toHttpUrl().newBuilder()
            .addQueryParameter("device", "pc")
            .addQueryParameter("platform", "web")
            .apply {
                if (signed) addQueryParameter("ultra_sign", UltraSign.sign(body, clock()))
            }
            .addQueryParameter("nov", "27")
            .addQueryParameter("a", "810")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", DESKTOP_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", ACCEPT_LANGUAGE)
            .header("Referer", from)
            .header("Origin", "https://manga.bilibili.com")
            .header("X-Requested-With", "XMLHttpRequest")
            // 仅匿名设备指纹；不来自 WebView/账号态，也不读取用户 Cookie。
            .header("Cookie", "buvid3=$buvid3; buvid4=$buvid4")
            .apply { if (signed) header("x-bili-data-sn", DATA_SN) }
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val response = execute(request, "无法连接哔哩哔哩漫画，请检查网络后重试")
        if (response.code == 403 || response.code == 429) {
            throw BilibiliMangaException("哔哩哔哩漫画限制了请求（HTTP ${response.code}），请稍后重试或在应用内官网完成验证。")
        }
        if (response.code !in 200..299) {
            throw BilibiliMangaException("哔哩哔哩漫画返回 HTTP ${response.code}，请稍后重试。")
        }
        val envelope = BilibiliMangaParser.parseEnvelope(response.body.decodeToString())
        if (envelope.code != 0) throw apiError(envelope.code, envelope.msg)
        val encrypted = envelope.bytesData
        if (!encrypted.isNullOrBlank()) {
            val field = idField ?: throw BilibiliMangaParseException("官方响应缺少解密字段")
            return try {
                BytesData.decrypt(decodeBase64(encrypted), buvid3, field)
            } catch (e: Exception) {
                throw BilibiliMangaParseException("无法解密官方接口数据")
            }
        }
        return envelope.data?.toString()
            ?: throw BilibiliMangaParseException("官方接口未返回数据")
    }

    /**
     * 匿名设备指纹：仅从官方 spi 获取，仅内存缓存，不读取 WebView/用户账号 Cookie，
     * 不落盘、不用于任何账号接口。请求本身也不携带 Cookie。
     */
    private suspend fun ensureBuvid(): Pair<String, String> {
        buvid?.let { return it }
        return buvidLock.withLock {
            buvid?.let { return@withLock it }
            awaitApiSlot()
            val request = Request.Builder()
                .url(BUVID_URL)
                .header("User-Agent", DESKTOP_UA)
                .header("Accept", "application/json, text/plain, */*")
                .header("Accept-Language", ACCEPT_LANGUAGE)
                .header("Referer", BilibiliMangaSite.HOME)
                .get()
                .build()
            val response = execute(request, "无法获取哔哩哔哩漫画匿名指纹，请检查网络后重试")
            if (response.code !in 200..299) {
                throw BilibiliMangaException("匿名指纹接口返回 HTTP ${response.code}，请稍后重试。")
            }
            BilibiliMangaParser.parseBuvid(response.body.decodeToString()).also { buvid = it }
        }
    }

    private suspend fun awaitApiSlot() {
        if (minRequestIntervalMs <= 0L) return
        rateLock.withLock {
            val now = clock()
            if (lastRequestAt != 0L) {
                val wait = minRequestIntervalMs - (now - lastRequestAt)
                if (wait > 0L) delay(wait)
            }
            lastRequestAt = clock()
        }
    }

    private fun execute(request: Request, networkMessage: String): BilibiliHttpResponse =
        try {
            transport.execute(request)
        } catch (e: IOException) {
            throw BilibiliMangaException(networkMessage)
        }

    private fun apiError(code: Int, msg: String): BilibiliMangaException {
        val text = when (code) {
            99 -> "哔哩哔哩漫画接口暂时不可用（code=99），请稍后重试或在应用内打开官网。"
            1401, 1410, 1411 -> "哔哩哔哩漫画要求完成站点验证，请稍后重试或在应用内打开官网完成验证。"
            else -> msg.takeIf { it.isNotBlank() }
                ?: "哔哩哔哩漫画返回错误（代码 $code），请稍后重试。"
        }
        return BilibiliMangaException(text)
    }

    private fun decodeBase64(raw: String): ByteArray {
        val compact = raw.filterNot { it.isWhitespace() }
        val padded = compact + "=".repeat((4 - compact.length % 4) % 4)
        return Base64.getDecoder().decode(padded)
    }

    companion object {
        private const val PAGE_SIZE = 15
        private const val BUVID_URL = "https://api.bilibili.com/x/frontend/finger/spi"
        private const val DATA_SN = "1E74C20E5720FBF3BB351965D7A9DFC1"
        private const val IMAGE_QUALITY = "@1100w.webp"
        internal const val MAX_IMAGE_BYTES = 12L * 1024 * 1024
        private const val DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        private const val ACCEPT_LANGUAGE = "zh-CN,zh;q=0.9"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
