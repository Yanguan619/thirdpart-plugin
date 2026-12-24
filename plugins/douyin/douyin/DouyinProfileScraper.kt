package com.dsh.vbz.plugin.douyin

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import kotlin.coroutines.resume

enum class DouyinScrapeReason {
    WebViewNotReady,
    InvalidInput,
    NoData,
    PageError,
}

class DouyinScrapeException(
    val reason: DouyinScrapeReason,
    val detail: String? = null,
) : Exception(detail ?: reason.name)

enum class DouyinScrapeStage {
    LoadingPage,
    WaitingData,
    Scrolling,
}

data class DouyinScrapeProgress(
    val stage: DouyinScrapeStage,
    val round: Int,
    val pages: Int,
    val posts: Int,
    val endSeen: Boolean,
)

data class DouyinScrapeResult(
    val accountDir: String,
    val profileUrl: String,
    val meta: DouyinProfileMeta,
    val posts: List<DouyinPost>,
    val pages: Int,
    val hasMoreFinal: Boolean?,
)

/**
 * 抖音主页 WebView 抓取器（PoC）。
 *
 * 边界（见 AGENTS.md 抖音插件例外）：
 * - 只把官方 `douyin.com` / `iesdouyin.com` 的 https 页面留在 WebView；
 * - 不注册 JavascriptInterface，不读取/导出 Cookie，只通过文档起点注入脚本采集页面自身
 *   对官方 post 接口的响应；
 * - 登录、验证码由用户在官方页面内手动完成；脚本只滚动页面并点击“加载更多”。
 */
class DouyinProfileScraper(private val context: Context) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private var webView: WebView? = null
    private var scriptHandler: ScriptHandler? = null
    private var pageLoaded = false
    private var pageError: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    fun createWebView(): WebView {
        val view = WebView(context)
        view.settings.apply {
            userAgentString = DouyinWebPolicy.WEBVIEW_USER_AGENT
            useWideViewPort = true
            loadWithOverviewMode = true
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mediaPlaybackRequiresUserGesture = true
            setGeolocationEnabled(false)
            loadsImagesAutomatically = true
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(view, false)
        view.setDownloadListener { _, _, _, _, _ -> }
        view.webChromeClient = WebChromeClient()
        view.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?,
            ): Boolean {
                val url = request?.url?.toString() ?: return true
                return !DouyinWebPolicy.isAllowedWebNavigationUrl(url)
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url.isNullOrBlank()) return true
                return !DouyinWebPolicy.isAllowedWebNavigationUrl(url)
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                pageLoaded = false
                pageError = null
                injectFallbackIfNeeded(view)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                pageLoaded = true
                injectFallbackIfNeeded(view)
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame == true) {
                    pageLoaded = false
                    pageError = error?.description?.toString() ?: "network"
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                if (request?.isForMainFrame == true) {
                    val code = errorResponse?.statusCode ?: return
                    if (code == 403 || code == 429) {
                        pageError = "HTTP $code"
                    }
                }
            }
        }
        webView = view
        installDocumentStartScript(view)
        return view
    }

    private fun injectFallbackIfNeeded(view: WebView?) {
        if (view == null) return
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        view.evaluateJavascript(DouyinCaptureScript.CAPTURE_SCRIPT, null)
    }

    private fun installDocumentStartScript(view: WebView) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        runCatching {
            scriptHandler?.remove()
            scriptHandler = WebViewCompat.addDocumentStartJavaScript(
                view,
                DouyinCaptureScript.CAPTURE_SCRIPT,
                DouyinCaptureScript.ORIGIN_RULES,
            )
        }
    }

    /** 在同一个 WebView 会话中打开官方登录入口；登录后抓取主页会复用该会话。 */
    fun openLoginPage(): Boolean {
        val view = webView ?: return false
        if (!DouyinWebPolicy.isAllowedWebNavigationUrl(DouyinWebPolicy.LOGIN_URL)) return false
        pageError = null
        pageLoaded = false
        view.loadUrl(DouyinWebPolicy.LOGIN_URL)
        return true
    }

    /** 探测官方页面当前是否已登录（只看可见 DOM，不读取 Cookie/token）。 */
    suspend fun isLoggedIn(): Boolean = withContext(Dispatchers.Main.immediate) {
        val view = webView ?: return@withContext false
        if (!pageLoaded) return@withContext false
        val raw = runCatching { eval(view, DouyinCaptureScript.LOGIN_STATE_SCRIPT) }.getOrNull()
        val text = DouyinCaptureScript.decodeEvaluateString(raw) ?: return@withContext false
        DouyinCaptureScript.parseLoginState(text)
    }

    suspend fun scrape(
        rawInput: String,
        onProgress: (DouyinScrapeProgress) -> Unit = {},
    ): DouyinScrapeResult = withContext(Dispatchers.Main.immediate) {
        val view = webView ?: throw DouyinScrapeException(DouyinScrapeReason.WebViewNotReady)
        val entryUrl = DouyinWebPolicy.profileUrlForInput(rawInput)
            ?: throw DouyinScrapeException(DouyinScrapeReason.InvalidInput)
        pageError = null
        pageLoaded = false
        view.loadUrl(entryUrl)

        val payloads = ArrayList<DouyinCapturedPage>()
        var waitedSeconds = 0
        while (waitedSeconds < 120) {
            ensureActive()
            pageError?.let { throw DouyinScrapeException(DouyinScrapeReason.PageError, it) }
            drain(view).takeIf { it.isNotEmpty() }?.let { payloads.addAll(it) }
            if (payloads.isNotEmpty()) break
            onProgress(
                DouyinScrapeProgress(
                    stage = if (pageLoaded) DouyinScrapeStage.WaitingData else DouyinScrapeStage.LoadingPage,
                    round = 0,
                    pages = 0,
                    posts = 0,
                    endSeen = false,
                )
            )
            delay(1000)
            waitedSeconds += 1
        }
        if (payloads.isEmpty()) {
            throw DouyinScrapeException(DouyinScrapeReason.NoData)
        }

        var stagnant = 0
        var endSeen = false
        for (round in 1..40) {
            ensureActive()
            pageError?.let { throw DouyinScrapeException(DouyinScrapeReason.PageError, it) }
            val before = DouyinProfileParser.parseCapturedPages(payloads).posts.size
            runCatching { eval(view, DouyinCaptureScript.SCROLL_SCRIPT) }
            delay(2500)
            drain(view).takeIf { it.isNotEmpty() }?.let { payloads.addAll(it) }
            val parsed = DouyinProfileParser.parseCapturedPages(payloads)
            val after = parsed.posts.size
            if (after == before) stagnant += 1 else stagnant = 0
            endSeen = parsed.hasMoreFinal == false
            onProgress(
                DouyinScrapeProgress(
                    stage = DouyinScrapeStage.Scrolling,
                    round = round,
                    pages = parsed.pages,
                    posts = after,
                    endSeen = endSeen,
                )
            )
            if (endSeen && stagnant >= 2) break
            if (stagnant >= 6) break
        }

        val metaText = DouyinCaptureScript.decodeEvaluateString(
            runCatching { eval(view, DouyinCaptureScript.META_SCRIPT) }.getOrNull()
        )
        val pageMeta = DouyinProfileParser.parsePageMeta(metaText)
        val parsed = DouyinProfileParser.parseCapturedPages(payloads)
        if (parsed.posts.isEmpty()) throw DouyinScrapeException(DouyinScrapeReason.NoData)
        val finalUrl = pageMeta.url.takeIf { DouyinWebPolicy.isProfilePageUrl(it) } ?: entryUrl
        val meta = DouyinProfileParser.parseProfileMeta(pageMeta, entryUrl)
        val dir = DouyinAccountStore.writeScrape(
            accountsRoot = File(context.filesDir, "douyin/accounts"),
            profileUrl = finalUrl,
            meta = meta,
            pages = payloads,
            parsed = parsed,
        )
        DouyinScrapeResult(
            accountDir = dir.absolutePath,
            profileUrl = finalUrl,
            meta = meta,
            posts = parsed.posts,
            pages = parsed.pages,
            hasMoreFinal = parsed.hasMoreFinal,
        )
    }

    private suspend fun eval(view: WebView, script: String): String? =
        suspendCancellableCoroutine { continuation ->
            view.evaluateJavascript(script) { raw ->
                if (continuation.isActive) continuation.resume(raw)
            }
        }

    private suspend fun drain(view: WebView): List<DouyinCapturedPage> {
        val raw = eval(view, DouyinCaptureScript.DRAIN_SCRIPT) ?: return emptyList()
        val text = DouyinCaptureScript.decodeEvaluateString(raw) ?: return emptyList()
        if (text.isBlank()) return emptyList()
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonArray
            ?: return emptyList()
        return root.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val url = (obj["url"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            val body = (obj["body"] as? JsonPrimitive)?.content ?: return@mapNotNull null
            if (url.isBlank() || body.isBlank()) null else DouyinCapturedPage(url, body)
        }
    }

    fun stopLoading() {
        runCatching { webView?.stopLoading() }
    }

    fun destroy() {
        runCatching { scriptHandler?.remove() }
        scriptHandler = null
        webView?.let { view ->
            runCatching { view.stopLoading() }
            runCatching { view.loadUrl("about:blank") }
            runCatching { view.clearHistory() }
            runCatching { view.removeAllViews() }
            runCatching { view.webViewClient = WebViewClient() }
            runCatching { view.destroy() }
        }
        webView = null
        // 仅保留 WebView 内会话：退出抓取页后清掉本页产生的 Cookie，不读取、不导出。
        runCatching {
            CookieManager.getInstance().removeAllCookies(null)
            CookieManager.getInstance().flush()
        }
    }
}
