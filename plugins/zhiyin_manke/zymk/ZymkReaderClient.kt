package com.dsh.vbz.plugin.zymk

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 知音漫客 / kanman 原生阅读数据客户端（仅匿名公开/免费章节）。
 *
 * 流程：
 * 1. HEAD（失败时 GET 不跟随）zymk 章节页 -> 301 Location -> kanman `{comicId}/{file}.html`；
 * 2. 读取 kanman 作品页 `#j_chapter_list` 的 `li.item.lock` 锁定标记（内存缓存 10 分钟）；
 * 3. 锁定 -> 直接返回 locked，**不调用** chapterinfo 接口/图片；未锁定才请求
 *    `api/getchapterinfov2`（带官方章节页 Referer，无 Cookie/Authorization）；
 * 4. 图片按 `page.url` 匿名 GET；403/404/410 交给阅读数据源按需刷新图片列表后重试一次。
 *
 * 合规边界：
 * - 所有 OkHttpClient 显式 `CookieJar.NO_COOKIES`，不读取/共享 WebView Cookie/token；
 * - 不解析章节正文文字，不把章节图片写入磁盘/数据库/书架/备份；无 OkHttp 磁盘 Cache；
 * - 遇登录/验证码/付费/锁定/403/429 停止并给可读提示，不重试绕过；不批量抓取、不预取下一章。
 */
class ZymkReaderClient {
    private val noRedirectHttp = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .cookieJar(CookieJar.NO_COOKIES)
        .build()

    private val followHttp = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .cookieJar(CookieJar.NO_COOKIES)
        .build()

    private val lockMutex = Mutex()
    private val lockCache = object : LinkedHashMap<String, LockCacheEntry>(8, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, LockCacheEntry>?
        ): Boolean = size > MAX_LOCK_CACHE_ENTRIES
    }

    /** 解析 zymk 章节 301，得到 kanman comicId/file 与官方章节页 URL。 */
    suspend fun resolveChapter(zymkComicId: String, chapterId: String): ZymkKanmanRef =
        withContext(Dispatchers.IO) {
            if (!ZymkSite.isValidId(zymkComicId) || !ZymkSite.isValidId(chapterId)) {
                throw ZhiyinMankeException(ZymkErrors.invalidChapterId())
            }
            val location = redirectLocation(ZymkSite.chapter(zymkComicId, chapterId))
            ZymkReaderParser.parseKanmanRef(location)
        }

    /**
     * 获取一章图片地址：先查锁定标记；锁定章节不请求 chapterinfo 接口。
     * 返回的锁定结果 [ZymkChapterContent.imageUrls] 恒为空。
     */
    suspend fun loadChapterContent(ref: ZymkKanmanRef): ZymkChapterContent =
        withContext(Dispatchers.IO) {
            val locks = kanmanLocks(ref.comicId)
            // 锁定判定以 kanman 作品页 li.item 的 lock 标记为准；无法取得/无法确认时按锁定处理，
            // 不调用 chapterinfo，也不提供任何图片（QA：无法确认是否锁定时按锁定处理）。
            if (locks == null) throw ZhiyinMankeException(ZymkErrors.lockStateUnknown())
            val lockInfo = locks[ref.chapterFile]
                ?: throw ZhiyinMankeException(ZymkErrors.lockStateUnknown())
            if (lockInfo.locked) {
                return@withContext ZymkChapterContent(
                    chapterName = lockInfo.title.ifBlank { ref.chapterFile },
                    chapterFile = ref.chapterFile,
                    locked = true,
                    lockReason = ZymkErrors.chapterLocked()
                )
            }
            val body = fetchApiText(
                url = ZymkSite.kanmanChapterApi(ref.comicId, ref.chapterFile),
                headers = mapOf(
                    // 官方章节页 Referer；公开匿名请求，不带 Cookie/token。
                    "Referer" to ref.chapterUrl,
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "application/json, text/javascript, */*; q=0.01"
                )
            )
            val content = try {
                ZymkReaderParser.parseChapterInfo(body)
            } catch (e: ZhiyinMankeException) {
                throw e
            } catch (e: Exception) {
                throw ZhiyinMankeParseException(ZymkErrors.chapterFormat())
            }
            val fixed = content.copy(
                chapterFile = content.chapterFile.ifBlank { ref.chapterFile },
                chapterName = content.chapterName.ifBlank {
                    lockInfo?.title?.takeIf { it.isNotBlank() } ?: ref.chapterFile
                }
            )
            // 双重保险：即使锁定标记页缺失/结构变化，chapterinfo 的 price/is_vip 仍可拦截。
            if (fixed.locked) fixed.copy(imageUrls = emptyList()) else fixed
        }

    /** 匿名获取单张章节图片字节；不写盘、不带 Cookie/Referer；只做内存返回。 */
    suspend fun fetchImage(imageUrl: String): ByteArray = withContext(Dispatchers.IO) {
        val url = ZymkSite.normalizeChapterImageUrl(imageUrl)
            ?: throw ZhiyinMankeException(ZymkErrors.chapterImagesInvalid())
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .get()
            .build()
        val response = execute(request, followHttp, "图片加载")
        response.use { result ->
            val code = result.code
            if (code == 403 || code == 404 || code == 410) {
                // 仅当 auth_key 已过期（403）或链接失效（404/410）时允许按需刷新一次；
                // 新鲜 URL 的 403 直接停止，不重试绕过。
                val refreshable = code != 403 || ZymkSite.isExpiredChapterImageAuthKey(url)
                throw ZymkImageExpiredException(ZymkErrors.imageHttp(code), refreshable)
            }
            if (!result.isSuccessful) throw ZhiyinMankeException(ZymkErrors.imageHttp(code))
            val contentType = result.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
            if (contentType.isNotBlank() && !contentType.startsWith("image/")) {
                throw ZhiyinMankeException(ZymkErrors.imageFormat())
            }
            val body = result.body ?: throw ZhiyinMankeException(ZymkErrors.imageEmpty())
            if (body.contentLength() > MAX_IMAGE_BYTES) {
                throw ZhiyinMankeException(ZymkErrors.imageTooLarge())
            }
            val bytes = try {
                body.bytes()
            } catch (e: IOException) {
                throw ZhiyinMankeException(ZymkErrors.interrupted("图片加载"))
            }
            if (bytes.isEmpty()) throw ZhiyinMankeException(ZymkErrors.imageEmpty())
            if (bytes.size.toLong() > MAX_IMAGE_BYTES) {
                throw ZhiyinMankeException(ZymkErrors.imageTooLarge())
            }
            return@use bytes
        }
    }

    private fun redirectLocation(zymkUrl: String): String {
        val head = Request.Builder()
            .url(zymkUrl)
            .head()
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .build()
        execute(head, noRedirectHttp, "章节跳转解析").use { response ->
            if (response.code in 300..399) {
                val location = response.header("Location")
                if (!location.isNullOrBlank()) return location
            }
        }
        // 少数节点对 HEAD 返回 405/200；用不跟随的 GET 只读 Location，不读取/解析章节正文。
        val get = Request.Builder()
            .url(zymkUrl)
            .get()
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .build()
        execute(get, noRedirectHttp, "章节跳转解析").use { response ->
            if (response.code in 300..399) {
                val location = response.header("Location")
                if (!location.isNullOrBlank()) return location
            }
            if (!response.isSuccessful) {
                throw ZhiyinMankeException(ZymkErrors.http("章节跳转解析", response.code))
            }
        }
        throw ZhiyinMankeException(ZymkErrors.chapterRedirectFailed())
    }

    private fun fetchApiText(url: String, headers: Map<String, String>): String {
        val builder = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", USER_AGENT)
            .header("Accept-Language", "zh-CN,zh;q=0.9")
        headers.forEach { (name, value) -> builder.header(name, value) }
        execute(builder.build(), noRedirectHttp, "章节加载").use { response ->
            if (response.code in 300..399) {
                // 接口被重定向到登录/验证/风控页：停止，不跟随、不绕过。
                throw ZhiyinMankeException(ZymkErrors.chapterLoginRequired())
            }
            if (!response.isSuccessful) {
                throw ZhiyinMankeException(ZymkErrors.http("章节加载", response.code))
            }
            val body = response.body?.string()
            if (body.isNullOrBlank()) throw ZhiyinMankeException(ZymkErrors.empty("章节加载"))
            return body
        }
    }

    private fun fetchPageHtml(url: String): String {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .build()
        execute(request, followHttp, "章节页面").use { response ->
            if (!response.isSuccessful) {
                throw ZhiyinMankeException(ZymkErrors.http("章节页面", response.code))
            }
            val body = response.body?.string()
            if (body.isNullOrBlank()) throw ZhiyinMankeException(ZymkErrors.empty("章节页面"))
            return body
        }
    }

    private suspend fun kanmanLocks(comicId: String): Map<String, ZymkKanmanChapterLock>? {
        readLockCache(comicId)?.let { return it }
        return lockMutex.withLock {
            readLockCache(comicId)?.let { return@withLock it }
            val html = try {
                fetchPageHtml(ZymkSite.kanmanComicPage(comicId))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 锁定页读取失败不阻断：回退到 chapterinfo 的 price/is_vip 判定。
                return@withLock null
            }
            val locks = ZymkReaderParser.parseKanmanLocks(html)
            writeLockCache(comicId, locks)
            locks
        }
    }

    private fun readLockCache(comicId: String): Map<String, ZymkKanmanChapterLock>? =
        synchronized(lockCache) {
            val entry = lockCache[comicId] ?: return@synchronized null
            if (entry.expiresAtMillis <= System.currentTimeMillis()) {
                lockCache.remove(comicId)
                null
            } else {
                entry.locks
            }
        }

    private fun writeLockCache(comicId: String, locks: Map<String, ZymkKanmanChapterLock>) {
        synchronized(lockCache) {
            lockCache[comicId] = LockCacheEntry(
                expiresAtMillis = System.currentTimeMillis() + LOCK_CACHE_TTL_MILLIS,
                locks = locks
            )
        }
    }

    private fun execute(request: Request, client: OkHttpClient, label: String): Response {
        return try {
            client.newCall(request).execute()
        } catch (e: SocketTimeoutException) {
            throw ZhiyinMankeException(ZymkErrors.timeout(label))
        } catch (e: InterruptedIOException) {
            throw ZhiyinMankeException(ZymkErrors.timeout(label))
        } catch (e: UnknownHostException) {
            throw ZhiyinMankeException(ZymkErrors.unreachable(label))
        } catch (e: IOException) {
            throw ZhiyinMankeException(ZymkErrors.interrupted(label))
        }
    }

    private data class LockCacheEntry(
        val expiresAtMillis: Long,
        val locks: Map<String, ZymkKanmanChapterLock>
    )

    private companion object {
        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
        const val LOCK_CACHE_TTL_MILLIS = 10 * 60 * 1000L
        const val MAX_LOCK_CACHE_ENTRIES = 8
        const val MAX_IMAGE_BYTES = 12L * 1024 * 1024
    }
}
