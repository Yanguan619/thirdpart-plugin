package com.dsh.vbz.plugin.kuaikan

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * 快看漫画公开元数据客户端。
 *
 * 合规边界：
 * - 只请求用户主动触发的公开搜索联想与作品目录第 1 页；
 * - 不携带 Cookie / Authorization / Referer，不读取或写回登录态；
 * - 不抓取章节图片或正文，不自动翻页、不后台轮询；
 * - 结果只做进程内短期缓存（有上限），不落盘。
 */
class KuaikanClient {

    private data class CacheEntry(val expiresAtMillis: Long, val body: String)

    private val jsonClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        // 显式禁用 Cookie：公开接口请求不携带也不保存任何用户会话。
        .cookieJar(CookieJar.NO_COOKIES)
        .build()

    private val requestLock = Mutex()
    private val cache = object : LinkedHashMap<String, CacheEntry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CacheEntry>?): Boolean =
            size > MAX_CACHE_ENTRIES
    }
    private var lastRequestNanos = 0L

    suspend fun search(query: String): List<KuaikanSearchHit> = withContext(Dispatchers.IO) {
        val keyword = query.trim()
        if (keyword.isBlank()) throw KuaikanException("请输入书名或作者")
        val url = KuaikanSite.SUGGEST_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("q", keyword)
            .addQueryParameter("size", SUGGEST_SIZE.toString())
            .build()
        val body = cachedBody(
            cacheKey = "suggest:$keyword",
            url = url,
            ttlMillis = SEARCH_CACHE_MILLIS,
            label = "搜索"
        )
        KuaikanParser.parseSuggest(body)
    }

    /**
     * 只请求官方目录的第 1 页。返回结果包含 total_page，界面据此提示
     * 完整目录请在官方页面查看，不在后台批量翻页。
     */
    suspend fun catalog(topicId: Long): KuaikanCatalog = withContext(Dispatchers.IO) {
        if (topicId <= 0L) throw KuaikanException("作品 ID 无效")
        val url = KuaikanSite.CATALOG_ENDPOINT.toHttpUrl().newBuilder()
            .addQueryParameter("action", "1")
            .addQueryParameter("comic_id", "0")
            .addQueryParameter("page_size", CATALOG_PAGE_SIZE.toString())
            .addQueryParameter("topic_id", topicId.toString())
            .addQueryParameter("sort", "asc")
            .build()
        val body = cachedBody(
            cacheKey = "catalog:$topicId",
            url = url,
            ttlMillis = CATALOG_CACHE_MILLIS,
            label = "作品详情"
        )
        KuaikanParser.parseCatalog(body)
    }

    private suspend fun cachedBody(
        cacheKey: String,
        url: okhttp3.HttpUrl,
        ttlMillis: Long,
        label: String
    ): String {
        readCache(cacheKey)?.let { return it }
        return requestLock.withLock {
            readCache(cacheKey)?.let { return@withLock it }
            throttle()
            val request = Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .header("User-Agent", KuaikanSite.USER_AGENT)
                .build()
            val body = try {
                jsonClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw KuaikanException(KuaikanErrors.http(label, response.code))
                    }
                    response.body?.string()
                }
            } catch (e: KuaikanException) {
                throw e
            } catch (_: SocketTimeoutException) {
                throw KuaikanException(KuaikanErrors.timeout(label))
            } catch (_: UnknownHostException) {
                throw KuaikanException(KuaikanErrors.unreachable(label))
            } catch (_: IOException) {
                throw KuaikanException(KuaikanErrors.interrupted(label))
            }
            if (body.isNullOrBlank()) {
                throw KuaikanException(KuaikanErrors.empty(label))
            }
            writeCache(cacheKey, body, ttlMillis)
            body
        }
    }

    private suspend fun throttle() {
        val gapMillis = MIN_REQUEST_INTERVAL_MILLIS -
            (System.nanoTime() - lastRequestNanos) / 1_000_000L
        if (lastRequestNanos > 0L && gapMillis > 0L) {
            delay(gapMillis)
        }
        lastRequestNanos = System.nanoTime()
    }

    private fun readCache(key: String): String? = synchronized(cache) {
        val entry = cache[key] ?: return@synchronized null
        if (entry.expiresAtMillis <= System.currentTimeMillis()) {
            cache.remove(key)
            null
        } else {
            entry.body
        }
    }

    private fun writeCache(key: String, body: String, ttlMillis: Long) {
        synchronized(cache) {
            cache[key] = CacheEntry(System.currentTimeMillis() + ttlMillis, body)
        }
    }

    private companion object {
        const val SUGGEST_SIZE = 8
        const val CATALOG_PAGE_SIZE = 40
        const val MIN_REQUEST_INTERVAL_MILLIS = 1_200L
        const val SEARCH_CACHE_MILLIS = 5 * 60 * 1000L
        const val CATALOG_CACHE_MILLIS = 10 * 60 * 1000L
        const val MAX_CACHE_ENTRIES = 32
    }
}
