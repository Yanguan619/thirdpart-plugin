package com.dsh.vbz.plugin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * 轻小说文库公开网页的最小只读客户端。
 *
 * 约束：
 * - 只请求搜索、作品详情、目录与用户主动打开的公开章节页，不请求整书下载接口；
 * - 不携带 Cookie、不导入 WebView 登录态、不调用第三方中继 API；
 * - 站点返回 403 / 429 / 验证码 / 登录页时直接结束并给出可读错误，交由交互式 WebView；
 * - 章节正文只作为内存数据返回，不写入磁盘、书架或备份。
 */
class Wenku8Client(
    private val httpClient: OkHttpClient = defaultHttpClient()
) {
    suspend fun search(
        keyword: String,
        type: Wenku8SearchType
    ): Wenku8FetchResult<List<Wenku8SearchResult>> = withContext(Dispatchers.IO) {
        val query = keyword.trim()
        val fallback = Wenku8Urls.searchUrl(type, query)
        if (query.isEmpty()) {
            return@withContext Wenku8FetchResult.Failure(
                Wenku8FailureReason.PARSE_ERROR,
                "请输入书名或作者。",
                fallback
            )
        }

        fetchAndParse(fallback) { html, finalUrl ->
            if (html.contains("两次搜索的间隔时间") || html.contains("出现错误")) {
                return@fetchAndParse Wenku8FetchResult.Failure(
                    Wenku8FailureReason.RATE_LIMITED,
                    "站点提示搜索过于频繁。请稍后再试，或在应用内网页中搜索。",
                    fallback
                )
            }

            val redirectedBookId = bookUrlPattern.find(finalUrl)
                ?.groupValues?.get(1)
                ?.toIntOrNull()
            if (redirectedBookId != null) {
                val detail = Wenku8HtmlParser.parseBookDetail(
                    html = html,
                    id = redirectedBookId,
                    baseUrl = Wenku8Urls.homeUrl()
                )
                if (detail != null) {
                    return@fetchAndParse Wenku8FetchResult.Success(
                        listOf(
                            Wenku8SearchResult(
                                id = redirectedBookId,
                                title = detail.title,
                                coverUrl = detail.coverUrl
                            )
                        )
                    )
                }
                return@fetchAndParse Wenku8FetchResult.Failure(
                    Wenku8FailureReason.PARSE_ERROR,
                    "搜索结果跳转到了作品页，但页面结构无法解析。可在应用内网页中继续查看。",
                    fallback
                )
            }

            if (!looksLikeSearchPage(html)) {
                return@fetchAndParse Wenku8FetchResult.Failure(
                    Wenku8FailureReason.PARSE_ERROR,
                    "页面结构无法解析，可能站点已改版或当前返回的不是搜索页。可在应用内网页中继续搜索。",
                    fallback
                )
            }

            Wenku8FetchResult.Success(
                Wenku8HtmlParser.parseSearchResults(html, Wenku8Urls.homeUrl())
            )
        }
    }

    suspend fun bookDetail(id: Int): Wenku8FetchResult<Wenku8BookDetail> =
        withContext(Dispatchers.IO) {
            val url = Wenku8Urls.bookUrl(id)
            fetchAndParse(url) { html, _ ->
                val detail = Wenku8HtmlParser.parseBookDetail(
                    html = html,
                    id = id,
                    baseUrl = Wenku8Urls.homeUrl()
                )
                if (detail == null) {
                    Wenku8FetchResult.Failure(
                        Wenku8FailureReason.PARSE_ERROR,
                        "作品详情页暂时无法解析，可能站点已改版。可在应用内网页中查看。",
                        url
                    )
                } else {
                    Wenku8FetchResult.Success(detail)
                }
            }
        }

    suspend fun chapters(
        bookId: Int,
        groupId: Int
    ): Wenku8FetchResult<List<Wenku8Volume>> = withContext(Dispatchers.IO) {
        val url = Wenku8Urls.catalogUrl(groupId, bookId)
        val fallback = Wenku8Urls.bookUrl(bookId)
        fetchAndParse(url) { html, _ ->
            val volumes = Wenku8HtmlParser.parseCatalog(html, url)
            if (volumes.isEmpty() && !html.contains("vcss") && !html.contains("ccss")) {
                Wenku8FetchResult.Failure(
                    Wenku8FailureReason.PARSE_ERROR,
                    "目录页暂时无法解析。可打开官网查看目录。",
                    fallback
                )
            } else {
                Wenku8FetchResult.Success(volumes)
            }
        }
    }

    /**
     * 读取用户主动打开的公开章节页正文。
     *
     * 只接受轻小说文库官方站点的普通章节页：不携带 Cookie、不附加登录态，
     * 不跟随非官方跳转，不绕过登录/付费/验证码/403/429。解析失败或错误页
     * 一律返回可读错误，不伪造正文。
     */
    suspend fun chapterContent(
        chapterUrl: String
    ): Wenku8FetchResult<Wenku8ChapterContent> = withContext(Dispatchers.IO) {
        val url = chapterUrl.trim()
        val host = Wenku8Urls.hostOf(url)
        val isHttp = url.startsWith("https://", ignoreCase = true) ||
            url.startsWith("http://", ignoreCase = true)
        if (!isHttp || !Wenku8Urls.isOfficialHost(host) || Wenku8Urls.isDownloadHost(host)) {
            return@withContext Wenku8FetchResult.Failure(
                Wenku8FailureReason.PARSE_ERROR,
                "只能读取轻小说文库官方章节页。",
                Wenku8Urls.homeUrl()
            )
        }

        fetchAndParse(url) { html, finalUrl ->
            if (!Wenku8Urls.isOfficialHost(Wenku8Urls.hostOf(finalUrl))) {
                return@fetchAndParse Wenku8FetchResult.Failure(
                    Wenku8FailureReason.ACCESS_BLOCKED,
                    "章节页跳转到了非官方页面，已停止读取。可在应用内网页中打开官网查看。",
                    url
                )
            }
            val content = Wenku8HtmlParser.parseChapterContent(html, sourceUrl = url)
            if (content == null) {
                Wenku8FetchResult.Failure(
                    Wenku8FailureReason.PARSE_ERROR,
                    "章节正文暂时无法读取：页面可能要求登录、章节已下架，或站点结构已改版。" +
                        "可在应用内网页中打开本章查看。",
                    url
                )
            } else {
                Wenku8FetchResult.Success(content)
            }
        }
    }

    private fun <T> fetchAndParse(
        url: String,
        parse: (html: String, finalUrl: String) -> Wenku8FetchResult<T>
    ): Wenku8FetchResult<T> {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.6")
            .header("User-Agent", BROWSER_USER_AGENT)
            .get()
            .build()

        val response = try {
            httpClient.newCall(request).execute()
        } catch (_: IOException) {
            return Wenku8FetchResult.Failure(
                Wenku8FailureReason.NETWORK_ERROR,
                "无法连接轻小说文库，请检查网络后重试。",
                url
            )
        }

        return response.use { res ->
            val status = res.code
            val finalUrl = res.request.url.toString()
            if (status == 403 || status == 429) {
                return Wenku8FetchResult.Failure(
                    if (status == 429) Wenku8FailureReason.RATE_LIMITED else Wenku8FailureReason.ACCESS_BLOCKED,
                    if (status == 429) {
                        "站点返回 HTTP 429，暂时限制了请求频率。请稍后重试。"
                    } else {
                        "站点拒绝了直接访问（HTTP 403，可能需要登录或人机验证）。请在应用内网页中自行处理。"
                    },
                    url
                )
            }
            if (status !in 200..299) {
                return Wenku8FetchResult.Failure(
                    Wenku8FailureReason.SERVER_ERROR,
                    "轻小说文库返回 HTTP $status，请稍后重试。",
                    url
                )
            }

            val bytes = try {
                res.body?.bytes() ?: ByteArray(0)
            } catch (_: IOException) {
                return Wenku8FetchResult.Failure(
                    Wenku8FailureReason.NETWORK_ERROR,
                    "读取轻小说文库页面失败，请检查网络后重试。",
                    url
                )
            }
            if (bytes.size > MAX_PAGE_BYTES) {
                return Wenku8FetchResult.Failure(
                    Wenku8FailureReason.PARSE_ERROR,
                    "页面体积超出只读插件限制，已停止读取。可在官网页面查看。",
                    url
                )
            }

            val html = decodeHtml(bytes, res.header("Content-Type"))
            if (looksLikeChallenge(html)) {
                return Wenku8FetchResult.Failure(
                    Wenku8FailureReason.ACCESS_BLOCKED,
                    "轻小说文库返回了人机验证页面。请在应用内网页中自行完成验证；VBZ 不会绕过验证。",
                    url
                )
            }
            if (looksLikeLoginPage(html, finalUrl)) {
                return Wenku8FetchResult.Failure(
                    Wenku8FailureReason.LOGIN_REQUIRED,
                    "轻小说文库要求登录后才能继续。请在应用内网页中使用自己的账号登录；VBZ 不会代填账号或伪造登录状态。",
                    url
                )
            }

            parse(html, finalUrl)
        }
    }

    private fun looksLikeSearchPage(html: String): Boolean {
        return html.contains("<caption", ignoreCase = true) ||
            html.contains("id=\"centerm\"", ignoreCase = true) ||
            html.contains("id='centerm'", ignoreCase = true)
    }

    private fun looksLikeChallenge(html: String): Boolean {
        return html.contains("Just a moment", ignoreCase = true) ||
            html.contains("Attention Required", ignoreCase = true) ||
            html.contains("challenge-platform", ignoreCase = true) ||
            html.contains("cf-chl-", ignoreCase = true)
    }

    private fun looksLikeLoginPage(html: String, finalUrl: String): Boolean {
        if (finalUrl.contains("/login.php", ignoreCase = true)) return true
        return html.contains("id=\"frmlogin\"", ignoreCase = true) ||
            html.contains("id='frmlogin'", ignoreCase = true) ||
            html.contains("name=\"frmlogin\"", ignoreCase = true)
    }

    private fun decodeHtml(bytes: ByteArray, contentType: String?): String {
        val charsetName = charsetPattern.find(contentType.orEmpty())
            ?.groupValues?.get(1)
        val charset: Charset = if (charsetName.equals("utf-8", ignoreCase = true)) {
            Charsets.UTF_8
        } else {
            Charset.forName("GB18030")
        }
        return String(bytes, charset)
    }

    companion object {
        private const val MAX_PAGE_BYTES = 4 * 1024 * 1024
        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private val bookUrlPattern = Regex("/book/(\\d+)\\.htm")
        private val charsetPattern = Regex(
            "charset\\s*=\\s*[\"']?([A-Za-z0-9._-]+)",
            RegexOption.IGNORE_CASE
        )

        private fun defaultHttpClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .callTimeout(35, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(true)
                .build()
        }
    }
}
