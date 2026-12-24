package com.dsh.vbz.plugin.zymk

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * 知音漫客公开元数据客户端。
 *
 * 合规边界：
 * - 只请求用户主动触发的公开搜索接口与作品详情 SSR 页面；
 * - 显式禁用 Cookie（`CookieJar.NO_COOKIES`），不发送 Referer / Authorization，不读写登录态；
 * - 不请求章节页、章节图片或正文，不自动翻页、不后台轮询、不落盘缓存；
 * - 阅读、登录、验证码与付费全部交给应用内 WebView 的官网页面。
 */
class ZymkClient {
    private val http = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        // 公开元数据请求不携带也不保存任何用户会话。
        .cookieJar(CookieJar.NO_COOKIES)
        .build()

    suspend fun search(query: String, page: Int = 1): ZymkSearchPage = withContext(Dispatchers.IO) {
        val keyword = ZymkInput.normalizeQuery(query)
        if (keyword.isBlank()) throw ZhiyinMankeException("请输入作品名或作者")
        val fetched = fetch(
            url = ZymkSite.searchApi(keyword, page),
            accept = "application/json, text/javascript, */*; q=0.01",
            label = "搜索"
        )
        try {
            ZymkParser.parseSearch(fetched.body)
        } catch (e: ZhiyinMankeException) {
            throw e
        } catch (e: Exception) {
            throw ZhiyinMankeParseException(ZymkErrors.searchFormat())
        }
    }

    suspend fun detail(id: String): ZymkDetail = withContext(Dispatchers.IO) {
        if (!ZymkSite.isValidId(id)) throw ZhiyinMankeException(ZymkErrors.invalidId())
        val requested = ZymkSite.detail(id)
        val fetched = fetch(
            url = requested,
            accept = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            label = "作品详情"
        )
        // 已下架/不可用的作品在官网会 301 回首页；直接把可读提示交给界面，不把首页当详情解析。
        // 典型真实案例：搜索「喜欢你的春夏秋冬」命中 2809，但 /2809/ 301 -> 官网首页。
        if (isDetailHomeRedirect(requested, fetched.finalUrl)) {
            throw ZhiyinMankeUnavailableException(ZymkErrors.detailUnavailable())
        }
        try {
            ZymkParser.parseDetail(fetched.body, id)
        } catch (e: ZhiyinMankeException) {
            throw e
        } catch (e: Exception) {
            throw ZhiyinMankeParseException(ZymkErrors.detailFormat())
        }
    }

    private data class Fetched(val body: String, val finalUrl: String)

    private fun fetch(url: String, accept: String, label: String): Fetched {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", accept)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
            .build()
        val response = try {
            http.newCall(request).execute()
        } catch (e: SocketTimeoutException) {
            throw ZhiyinMankeException(ZymkErrors.timeout(label))
        } catch (e: InterruptedIOException) {
            // OkHttp callTimeout / 连接或读取被中断，按超时处理，提示检查网络后重试。
            throw ZhiyinMankeException(ZymkErrors.timeout(label))
        } catch (e: UnknownHostException) {
            throw ZhiyinMankeException(ZymkErrors.unreachable(label))
        } catch (e: IOException) {
            throw ZhiyinMankeException(ZymkErrors.interrupted(label))
        }
        response.use { result ->
            if (!result.isSuccessful) {
                throw ZhiyinMankeException(ZymkErrors.http(label, result.code))
            }
            val body = result.body?.string()
            if (body.isNullOrBlank()) {
                throw ZhiyinMankeException(ZymkErrors.empty(label))
            }
            return Fetched(body, result.request.url.toString())
        }
    }

    private companion object {
        // 公开 PC 页面与 /apinew/ 接口按桌面 UA 返回服务端渲染内容；不伪造移动端登录态。
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    }
}

/**
 * 判断作品详情请求是否被官网 301/302 回首页（作品不可用/已下架/仅保留搜索条目）。
 * 纯函数，便于离线回归测试；请求路径 `/` 本身不算回首页。
 */
internal fun isDetailHomeRedirect(requestedUrl: String, finalUrl: String): Boolean {
    val requestedPath = runCatching { URI(requestedUrl).path }.getOrNull().orEmpty()
    val finalPath = runCatching { URI(finalUrl).path }.getOrNull().orEmpty()
    if (requestedPath.isBlank() || requestedPath == "/") return false
    return finalPath == "/" || finalPath.isBlank()
}
