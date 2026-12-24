package com.dsh.vbz.plugin.ddys

import com.dsh.vbz.plugins.DdysSite
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** 一次 HTTP GET 的结果；`location` 用于手动跟随重定向（每一步重新应用 Cookie 域名策略）。 */
data class DdysHttpResponse(
    val code: Int,
    val body: String,
    val finalUrl: String,
    val location: String? = null
)

/** 可注入的 HTTP 传输层，测试用假实现提供夹具，不联网。 */
interface DdysTransport {
    suspend fun get(url: String, cookieHeader: String?): DdysHttpResponse
}

/**
 * Cookie 域名策略：只有 `https://ddys.app`（含子域）的官方请求才带会话 Cookie；
 * http、站外域、userinfo 地址、非网页协议一律不带。Cookie 只在内存中传递，
 * 不写日志、不落盘、不跨站发送。
 */
object DdysCookiePolicy {
    fun cookieHeaderFor(url: String?, cookie: String?): String? {
        val value = cookie?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (!DdysSite.isOfficialUrl(url)) return null
        return value
    }
}

/**
 * 默认 OkHttp 传输：显式 [CookieJar.NO_COOKIES]、无磁盘缓存、不自动跟随重定向、
 * 不重试；每跳重定向都按 [DdysCookiePolicy] 重新决定是否附加 Cookie。
 */
class OkHttpDdysTransport(
    private val client: OkHttpClient = defaultClient()
) : DdysTransport {
    override suspend fun get(url: String, cookieHeader: String?): DdysHttpResponse {
        var current = url.trim()
        if (!DdysUrls.isHttpOrHttps(current)) {
            throw DdysException("请求地址无效，已停止加载。")
        }
        var hop = 0
        while (true) {
            val safeCookie = DdysCookiePolicy.cookieHeaderFor(current, cookieHeader)
            val response = executeOnce(current, safeCookie)
            if (response.code in 300..399) {
                val location = response.location?.takeIf { it.isNotBlank() }
                    ?: return response
                if (hop >= MAX_REDIRECTS) throw DdysException("官方页面重定向过多，已停止加载。")
                val next = DdysUrls.resolve(current, location)
                    ?: throw DdysException("已阻止跳转到不支持的地址。")
                current = next
                hop++
                continue
            }
            return response
        }
    }

    private suspend fun executeOnce(url: String, cookieHeader: String?): DdysHttpResponse =
        suspendCancellableCoroutine { continuation ->
            val request = try {
                Request.Builder()
                    .url(url)
                    .get()
                    .header("User-Agent", USER_AGENT)
                    .header("Accept", "application/json, text/html;q=0.9, */*;q=0.8")
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                    .apply {
                        if (!cookieHeader.isNullOrBlank()) header("Cookie", cookieHeader)
                    }
                    .build()
            } catch (e: IllegalArgumentException) {
                continuation.resumeWithException(DdysException("请求地址无效，已停止加载。", e))
                return@suspendCancellableCoroutine
            }
            val call = client.newCall(request)
            continuation.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(
                            DdysException("网络请求失败，请检查网络后重试。", e)
                        )
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use { r ->
                        val body = try {
                            r.body?.string().orEmpty()
                        } catch (e: IOException) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(
                                    DdysException("读取官方页面失败，请稍后重试。", e)
                                )
                            }
                            return
                        }
                        if (continuation.isActive) {
                            continuation.resume(
                                DdysHttpResponse(
                                    code = r.code,
                                    body = body,
                                    finalUrl = r.request.url.toString(),
                                    location = r.header("Location")
                                )
                            )
                        }
                    }
                }
            })
        }

    companion object {
        private const val MAX_REDIRECTS = 3
        const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(30, TimeUnit.SECONDS)
            .cookieJar(CookieJar.NO_COOKIES)
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }
}

/**
 * 低调影视原生客户端。
 *
 * 调用方必须先完成应用内官网验证，并把从 WebView CookieManager 读到的官方域
 * 会话 Cookie（仅内存）传到本客户端。所有请求为 GET：
 * - 搜索优先 `/wp-json/wp/v2/search`，不可用则回退官方 `/?s=` HTML；
 * - 详情优先 `/wp-json/wp/v2/posts/{id}?_embed=1`，不可用/缺选集则回退官方详情 HTML；
 * - 详情/内容 HTML 里提取选集链接与 `m3u8`/`mp4` 直链，必要时抓取 iframe 页面继续提取；
 * - Cookie 只通过 [DdysCookiePolicy] 发给官方 `ddys.app` 请求；不自动填验证码、
 *   不绕过登录/付费/DRM；无 Cookie 或官方返回门禁/401/403 时抛
 *   [DdysAuthRequiredException]，界面提示重新验证。
 */
class DdysClient(
    private val transport: DdysTransport = OkHttpDdysTransport(),
    private val parser: DdysParser = DdysParser
) {
    suspend fun search(rawQuery: String, cookie: String?): List<DdysSearchResult> {
        val session = requireSession(cookie)
        val query = rawQuery.trim()
        if (query.isEmpty()) throw DdysException("请输入搜索关键词。")

        // 1) 官方 WordPress REST 搜索。
        val restUrl = DdysSite.restSearchUrl(query)
        val rest = fetch(restUrl, session)
        if (rest.code == 401 || rest.code == 403) throw DdysAuthRequiredException()
        if (rest.code in 200..299 && DdysSite.isOfficialUrl(rest.finalUrl)) {
            if (parser.isGatePage(rest.body)) throw DdysAuthRequiredException()
            val parsed = runCatching { parser.parseRestSearch(rest.body) }.getOrNull()
            if (parsed != null) return parsed
        }

        // 2) REST 不可用/解析失败：官方站内搜索 HTML 回退。
        val htmlUrl = DdysSite.searchUrl(query)
        val html = fetch(htmlUrl, session)
        if (html.code == 401 || html.code == 403) throw DdysAuthRequiredException()
        if (!DdysSite.isOfficialUrl(html.finalUrl)) {
            throw DdysException("已阻止跳转到非官方页面。")
        }
        if (html.code !in 200..299) {
            throw DdysException("官网搜索失败（HTTP ${html.code}），请稍后重试。")
        }
        if (parser.isGatePage(html.body)) throw DdysAuthRequiredException()
        return parser.parseHtmlSearch(html.body, html.finalUrl)
    }

    suspend fun detail(postId: String?, detailUrl: String, cookie: String?): DdysDetail {
        val session = requireSession(cookie)
        val officialDetailUrl = detailUrl.trim().takeIf { DdysSite.isOfficialUrl(it) }
            ?: throw DdysException("详情地址不在低调影视官方域名内。")
        val numericId = postId?.trim()?.takeIf { it.all { c -> c.isDigit() } }
            ?: DdysUrls.idFromUrl(officialDetailUrl)

        // 1) 官方 WordPress REST 详情。
        var restPost: DdysRestPost? = null
        if (numericId != null) {
            val restUrl = DdysSite.restPostUrl(numericId)
            if (restUrl != null) {
                val response = fetch(restUrl, session)
                if (response.code == 401 || response.code == 403) {
                    throw DdysAuthRequiredException()
                }
                if (response.code in 200..299 && DdysSite.isOfficialUrl(response.finalUrl)) {
                    if (parser.isGatePage(response.body)) throw DdysAuthRequiredException()
                    restPost = runCatching {
                        parser.parseRestPost(response.body, officialDetailUrl)
                    }.getOrNull()
                }
            }
        }

        // 2) REST 不可用，或 REST 内容没有选集/直链/iframe 时抓官方详情 HTML。
        val restEpisodes = restPost?.let {
            parser.parseEpisodesFromHtml(it.contentHtml, officialDetailUrl)
        }
        val needHtml = restPost == null ||
            restEpisodes?.let { it.episodes.isEmpty() && it.mediaUrls.isEmpty() && it.iframes.isEmpty() } == true
        var htmlDetail: DdysHtmlDetail? = null
        if (needHtml) {
            val response = fetch(officialDetailUrl, session)
            if (response.code == 401 || response.code == 403) {
                throw DdysAuthRequiredException()
            }
            if (!DdysSite.isOfficialUrl(response.finalUrl)) {
                throw DdysException("已阻止跳转到非官方页面。")
            }
            if (response.code !in 200..299) {
                if (restPost == null) {
                    throw DdysException("官网详情加载失败（HTTP ${response.code}），请稍后重试。")
                }
            } else {
                if (parser.isGatePage(response.body)) throw DdysAuthRequiredException()
                htmlDetail = parser.parseHtmlDetail(response.body, response.finalUrl)
            }
        }
        if (restPost == null && htmlDetail == null) {
            throw DdysException("未能解析官方详情页，请稍后重试。")
        }

        val title = restPost?.title?.takeIf { it.isNotBlank() }
            ?: htmlDetail?.title?.takeIf { it.isNotBlank() }
            ?: "低调影视"
        val cover = restPost?.cover ?: htmlDetail?.cover
        val description = restPost?.description ?: htmlDetail?.description
        val htmlEpisodes = htmlDetail?.let {
            DdysHtmlEpisodes(it.episodes, it.mediaUrls, it.iframes, it.locked)
        }
        val episodes = LinkedHashMap<String, DdysEpisode>()
        fun addEpisodes(list: List<DdysEpisode>) {
            list.forEach { episode ->
                val key = episode.mediaUrl ?: episode.pageUrl ?: episode.title
                episodes.putIfAbsent(key, episode)
            }
        }
        addEpisodes(restEpisodes?.episodes.orEmpty())
        addEpisodes(htmlEpisodes?.episodes.orEmpty())

        // 3) 抓取 iframe 页面继续提取直链；官方 iframe 才能带 Cookie，站外 iframe 不带。
        val iframeUrls = LinkedHashSet<String>()
        iframeUrls.addAll(restEpisodes?.iframes.orEmpty())
        iframeUrls.addAll(htmlEpisodes?.iframes.orEmpty())
        val extractedMedia = LinkedHashSet<String>()
        iframeUrls.take(MAX_IFRAMES).forEach { iframeUrl ->
            val response = try {
                fetch(iframeUrl, session)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@forEach
            val official = DdysSite.isOfficialUrl(iframeUrl)
            if (response.code == 401 || response.code == 403) {
                if (official) throw DdysAuthRequiredException()
                return@forEach
            }
            if (response.code !in 200..299) return@forEach
            if (official && parser.isGatePage(response.body)) throw DdysAuthRequiredException()
            parser.parseDirectMediaUrls(response.body, response.finalUrl)
                .forEach { extractedMedia.add(it) }
        }
        extractedMedia.forEachIndexed { index, mediaUrl ->
            if (episodes.values.none { it.mediaUrl == mediaUrl }) {
                episodes.putIfAbsent(
                    mediaUrl,
                    DdysEpisode(
                        title = if (extractedMedia.size == 1) "播放" else "播放地址 ${index + 1}",
                        pageUrl = officialDetailUrl,
                        mediaUrl = mediaUrl
                    )
                )
            }
        }

        val locked = restEpisodes?.locked == true || htmlEpisodes?.locked == true
        val finalEpisodes = episodes.values.toList()
        val unavailableReason = if (finalEpisodes.isEmpty()) {
            "未能在官方页面提取到选集或播放地址（可能仅限登录/会员、DRM 或站点改版），请在应用内官网打开。"
        } else {
            null
        }
        val finalUrl = restPost?.link?.takeIf { DdysSite.isOfficialUrl(it) } ?: officialDetailUrl
        return DdysDetail(
            title = title,
            cover = cover,
            description = description,
            episodes = finalEpisodes,
            url = finalUrl,
            locked = locked,
            unavailableReason = unavailableReason
        )
    }

    /**
     * 点击某集：已有直链直接返回；否则抓官方选集页/详情页及其 iframe 提取直链。
     * 提不到或疑似锁定/DRM 时代码不绕过，返回 pageUrl 给界面走“在应用内官网打开”。
     */
    suspend fun resolveEpisode(
        episode: DdysEpisode,
        detailUrl: String,
        cookie: String?
    ): DdysMediaResolution {
        val session = requireSession(cookie)
        episode.mediaUrl?.takeIf { !episode.locked && DdysUrls.isDirectMedia(it) }?.let {
            return DdysMediaResolution(mediaUrl = it)
        }
        val officialFallback = detailUrl.takeIf { DdysSite.isOfficialUrl(it) }
            ?: DdysSite.HOME_URL
        if (episode.locked) {
            return DdysMediaResolution(
                pageUrl = episode.pageUrl?.takeIf { DdysUrls.isHttpOrHttps(it) } ?: officialFallback,
                locked = true,
                message = "该集可能需登录/会员，请在应用内官网查看。"
            )
        }
        val target = episode.pageUrl?.takeIf { DdysUrls.isHttpOrHttps(it) }
            ?: detailUrl.takeIf { DdysUrls.isHttpOrHttps(it) }
            ?: throw DdysException("剧集地址无效。")
        val response = fetch(target, session)
        if (response.code == 401 || response.code == 403) throw DdysAuthRequiredException()
        if (DdysSite.isOfficialUrl(target) && !DdysSite.isOfficialUrl(response.finalUrl)) {
            throw DdysException("已阻止跳转到非官方页面。")
        }
        if (response.code !in 200..299) {
            throw DdysException("选集页面加载失败（HTTP ${response.code}），请稍后重试。")
        }
        if (DdysSite.isOfficialUrl(response.finalUrl) && parser.isGatePage(response.body)) {
            throw DdysAuthRequiredException()
        }
        parser.parseDirectMediaUrls(response.body, response.finalUrl).firstOrNull()?.let {
            return DdysMediaResolution(mediaUrl = it)
        }
        val iframes = parser.parseIframes(response.body, response.finalUrl)
        iframes.take(MAX_IFRAMES).forEach { iframeUrl ->
            val iframeResponse = try {
                fetch(iframeUrl, session)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } ?: return@forEach
            val official = DdysSite.isOfficialUrl(iframeUrl)
            if (iframeResponse.code == 401 || iframeResponse.code == 403) {
                if (official) throw DdysAuthRequiredException()
                return@forEach
            }
            if (iframeResponse.code !in 200..299) return@forEach
            if (official && parser.isGatePage(iframeResponse.body)) throw DdysAuthRequiredException()
            parser.parseDirectMediaUrls(iframeResponse.body, iframeResponse.finalUrl)
                .firstOrNull()?.let { media ->
                    return DdysMediaResolution(mediaUrl = media)
                }
        }
        val pageLocked = parser.parseEpisodesFromHtml(response.body, response.finalUrl).locked
        return DdysMediaResolution(
            pageUrl = target.takeIf { DdysSite.isOfficialUrl(it) } ?: officialFallback,
            locked = pageLocked,
            message = if (pageLocked) {
                "该内容可能需登录/会员，请在应用内官网查看。"
            } else {
                "未能提取到播放地址，请在应用内官网查看。"
            }
        )
    }

    private fun requireSession(cookie: String?): String {
        val value = cookie?.trim().orEmpty()
        if (value.isEmpty()) throw DdysAuthRequiredException()
        return value
    }

    /** 只发送官方域 Cookie；返回原始响应，由调用方判断状态/门禁/回退。 */
    private suspend fun fetch(url: String, session: String?): DdysHttpResponse {
        if (!DdysUrls.isHttpOrHttps(url)) {
            throw DdysException("请求地址无效，已停止加载。")
        }
        return transport.get(url, DdysCookiePolicy.cookieHeaderFor(url, session))
    }

    private companion object {
        const val MAX_IFRAMES = 5
    }
}
