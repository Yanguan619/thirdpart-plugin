package com.dsh.vbz.plugin.samanhua

import com.dsh.vbz.plugin.comic.ComicReaderSource
import com.dsh.vbz.source.api.BrowseSource
import com.dsh.vbz.source.api.ChapterRef
import com.dsh.vbz.source.api.ChapterSource
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.DetailSource
import com.dsh.vbz.source.api.PageSource
import com.dsh.vbz.source.api.SearchSource
import com.dsh.vbz.source.api.SourceBrowseSection
import com.dsh.vbz.source.api.SourceCapability
import com.dsh.vbz.source.api.SourceCursor
import com.dsh.vbz.source.api.SourceErrorKind
import com.dsh.vbz.source.api.SourceErrorMapper
import com.dsh.vbz.source.api.SourceException
import com.dsh.vbz.source.api.SourceMetadata
import com.dsh.vbz.source.api.SourcePage
import com.dsh.vbz.source.api.SourceTimeoutException
import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.SourceWebEntryPolicy
import com.dsh.vbz.source.api.WebEntrySource
import com.dsh.vbz.source.api.WorkDetail
import com.dsh.vbz.source.api.WorkRef
import com.dsh.vbz.source.api.WorkSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** 默认的后端客户端：匿名、无 Cookie、无登录态；仅进程内复用推荐/详情缓存，不落盘。 */
private val defaultSaMangaClient: SaMangaClient by lazy { SaMangaClient() }

/**
 * 飒漫画的自有插件 Source SPI 适配器（2.34 第一阶段）。
 *
 * 只做「现有 Client/Parser/ReaderSource → Source SPI」的映射与桥接，不重写解析/签名/白名单：
 * - BROWSE：`SaMangaClient.discover()` 映射为推荐列表；当前无翻页，`nextCursor=null`；
 * - SEARCH：固定 `pageSize=20`，`SourceCursor` 为可重放的页码 `pageNum`（`"2"` 即第 2 页）；
 *   搜索接口 404/410 或搜索 JSON 解析失败时，按现有 VM 逻辑降级为公开推荐目录本地匹配
 *   （`SaMangaParser.matchCatalog`），通过 `SourcePage.note` 明确标注，降级结果不可翻页；
 *   403/429/5xx/网络错误不降级、不绕过；
 * - DETAIL：`SaMangaClient.detail(rawId)`；详情 500/错误页/解析失败映射为可读 `SourceException`；
 * - CHAPTERS：复用 `SaMangaDetail.chapters`（阅读顺序与 `locked/lockReason/price` 均来自现有解析，
 *   `islock/isbuy/price/download_price` 缺失时既有解析已保守判锁）；`nextCursor=null`；
 * - PAGES：`readerSource(ref)` 返回 `SaMangaReaderSource(remote=client, comicId=ref.remoteId)`，
 *   章节 id 与 `ChapterSummary.ref.chapterId`（urlid）一致；锁定章节由阅读器/ReaderSource 拦截，
 *   不请求章节页/图片。
 * - WEB ENTRY（2.35 可选 `WebEntrySource`，不加入 `SourceCapability`）：`homeEntry` 官网首页、
 *   `workEntry` 作品页、`chapterEntry` 章节页；官网无可用 HTML 搜索页（`/search-result` 404），
 *   `searchEntry` 回退 `homeEntry`，不伪造搜索 URL。主框架只允许 `samanhua.com` 及其子域，
 *   且**仅本源**把 `samanhua.com` 列入 `allowHttpHosts`（https 握手失败；不在共享宿主全局放宽
 *   cleartext）。WebEntry 只服务登录/付费/验证码/已锁/已购章节与官网兜底，不承载公开章阅读。
 *
 * 详情与目录在真实用例 `LoadWorkDetailUseCase` 中会并发调用；适配器内做 60 秒进程内短缓存 +
 * 互斥合并，避免同一作品同时打两次详情 SSR。缓存只存公开元数据，不存图片/正文，不落盘。
 *
 * 登录、付费、验证码、已购/锁定章节仍由应用内官方 WebView 承担；本适配器不携带/不共享 Cookie。
 */
class SaMangaSource(
    private val searchLoader: suspend (keyword: String, pageSize: Int, pageNum: Int) -> SaMangaSearchPage = { keyword, pageSize, pageNum ->
        defaultSaMangaClient.search(keyword, pageSize, pageNum)
    },
    private val discoverLoader: suspend (force: Boolean) -> List<SaMangaSearchResult> = { force ->
        defaultSaMangaClient.discover(force)
    },
    private val detailLoader: suspend (rawId: String) -> SaMangaDetail = { rawId ->
        defaultSaMangaClient.detail(rawId)
    },
    private val readerSourceFactory: (comicId: String) -> ComicReaderSource = { comicId ->
        SaMangaReaderSource(remote = defaultSaMangaClient, comicId = comicId)
    },
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val detailCacheTtlMillis: Long = DETAIL_CACHE_TTL_MILLIS
) : BrowseSource, SearchSource, DetailSource, ChapterSource, PageSource, WebEntrySource {

    override val metadata: SourceMetadata = SourceMetadata(
        id = SOURCE_ID,
        name = SOURCE_NAME,
        capabilities = setOf(
            SourceCapability.BROWSE,
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PAGES
        )
    )

    private data class CachedDetail(val detail: SaMangaDetail, val atMillis: Long)

    private val detailLock = Mutex()
    private val detailCache = object : LinkedHashMap<String, CachedDetail>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedDetail>?): Boolean =
            size > MAX_DETAIL_CACHE_ENTRIES
    }

    override val supportedBrowseSections: Set<SourceBrowseSection> =
        setOf(SourceBrowseSection.POPULAR)

    // ---------- BROWSE ----------

    override suspend fun browse(cursor: SourceCursor?): SourcePage<WorkSummary> {
        if (cursor != null) {
            // 当前只映射官网首页推荐（首页 + 固定栏目第 0 页合并），没有可重放的下一页，不伪造游标。
            throw SourceException(
                message = "推荐列表暂不支持翻页（当前只提供官网首页推荐）",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        val items = try {
            discoverLoader(false)
        } catch (e: Throwable) {
            throw mapSourceError(e, "官网推荐列表加载失败，请稍后重试")
        }
        return SourcePage(
            items = items.map { it.toSummary() },
            nextCursor = null,
            note = "当前展示官网公开推荐，并非实时热度排名。"
        )
    }

    // ---------- SEARCH ----------

    override suspend fun search(query: String, cursor: SourceCursor?): SourcePage<WorkSummary> {
        val keyword = SaMangaInput.normalizeQuery(query)
        if (keyword.isBlank()) {
            throw SourceException(
                message = "请输入作品名、作者或作品链接",
                kind = SourceErrorKind.UNKNOWN,
                sourceId = SOURCE_ID
            )
        }
        val pageNum = parsePageNum(cursor)
        val page = try {
            searchLoader(keyword, FIXED_PAGE_SIZE, pageNum)
        } catch (e: SaMangaParseException) {
            // 与现有 VM 一致：搜索 JSON 解析失败视为搜索服务不可用，降级到公开推荐目录本地匹配。
            return degradedSearch(keyword, e)
        } catch (e: SaMangaException) {
            if (e.httpStatus == 404 || e.httpStatus == 410) {
                return degradedSearch(keyword, e)
            }
            // 403/429/5xx/网络错误不降级、不绕过、不自动重试。
            throw mapSourceError(e, "搜索失败，请稍后重试")
        } catch (e: Throwable) {
            throw mapSourceError(e, "搜索失败，请稍后重试")
        }
        val hasMore = page.hasMore || page.results.size >= FIXED_PAGE_SIZE
        val nextCursor = if (hasMore && pageNum < MAX_PAGE_NUM) {
            // 页码游标稳定、可重放：同一 cursor 永远请求同一 pageNum。
            SourceCursor((pageNum + 1).toString())
        } else {
            null
        }
        return SourcePage(
            items = page.results.map { it.toSummary() },
            nextCursor = nextCursor,
            note = null
        )
    }

    private fun parsePageNum(cursor: SourceCursor?): Int {
        if (cursor == null) return 1
        val value = cursor.value.trim()
        val pageNum = value.toIntOrNull()
        if (pageNum == null || pageNum < 1 || pageNum > MAX_PAGE_NUM) {
            throw SourceException(
                message = "搜索页码无效（${cursor.value.take(16)}），请重新搜索",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
        return pageNum
    }

    /**
     * 搜索降级：与 `SaMangaPluginViewModel.degradeSearch` 一致的触发条件（404/410/解析失败）和
     * 本地匹配（`SaMangaParser.matchCatalog`），结果通过 `note` 明示来源；降级结果 `nextCursor=null`。
     * 若公开推荐目录也加载失败，则抛出带原因的 `SourceException`（不伪造空结果）。
     */
    private suspend fun degradedSearch(keyword: String, cause: Throwable): SourcePage<WorkSummary> {
        val catalog = try {
            discoverLoader(false)
        } catch (e: Throwable) {
            val mapped = mapSourceError(e, "公开推荐目录加载失败，请稍后重试")
            throw SourceException(
                message = "${searchUnavailableReason(cause)}，公开推荐目录也暂时无法加载（${mapped.message}）；请稍后重试或打开官方页面。",
                kind = mapped.kind,
                sourceId = SOURCE_ID,
                cause = mapped
            )
        }
        val hits = SaMangaParser.matchCatalog(catalog, keyword)
        return SourcePage(
            items = hits.map { it.toSummary() },
            nextCursor = null,
            note = degradedNote(hitCount = hits.size, catalogSize = catalog.size)
        )
    }

    private fun searchUnavailableReason(cause: Throwable): String = when {
        cause is SaMangaException && cause.httpStatus != null ->
            "官网搜索接口当前不可用（HTTP ${cause.httpStatus}）"
        else -> "官网搜索接口当前不可用或返回异常"
    }

    private fun degradedNote(hitCount: Int, catalogSize: Int): String =
        "$DEGRADED_NOTE（来自官网公开推荐目录 $catalogSize 部中的 $hitCount 部匹配；并非官网完整搜索结果，且不可翻页）。"

    // ---------- DETAIL ----------

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        val comicId = requireComicId(ref)
        val detail = loadDetail(comicId)
        return WorkDetail(
            ref = WorkRef(SOURCE_ID, detail.id),
            title = detail.title,
            author = detail.author.takeIf { it.isNotBlank() },
            coverUrl = detail.coverUrl?.takeIf { SaMangaSite.isAllowedCoverUrl(it) },
            description = detail.description,
            status = detail.status.takeIf { it.isNotBlank() },
            tags = detail.tags,
            chapterCount = detail.chapters.size,
            extra = buildDetailExtra(detail)
        )
    }

    // ---------- CHAPTERS ----------

    override suspend fun chapters(ref: WorkRef, cursor: SourceCursor?): SourcePage<ChapterSummary> {
        if (cursor != null) {
            // 官网详情 SSR 一次返回完整目录；没有服务器游标，不伪造下一页。
            throw SourceException(
                message = "章节目录暂不支持翻页（官网详情页一次返回完整目录）",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        val comicId = requireComicId(ref)
        val detail = loadDetail(comicId)
        val items = detail.chapters.mapIndexed { index, chapter ->
            ChapterSummary(
                ref = ChapterRef(
                    sourceId = SOURCE_ID,
                    remoteId = detail.id,
                    chapterId = chapter.id
                ),
                title = chapter.title,
                index = index,
                locked = chapter.locked,
                lockReason = chapter.lockReason,
                publishedAt = null
            )
        }
        return SourcePage(
            items = items,
            nextCursor = null,
            note = null
        )
    }

    // ---------- PAGES ----------

    override suspend fun readerSource(ref: WorkRef): ComicReaderSource {
        val comicId = requireComicId(ref)
        return try {
            readerSourceFactory(comicId)
        } catch (e: Throwable) {
            throw mapSourceError(e, "阅读数据源创建失败，请稍后重试")
        }
    }

    // ---------- WEB ENTRY（2.35 可选能力：官方 WebView 入口，不承载公开章阅读预览） ----------

    /**
     * 官网首页：`http://www.samanhua.com/`（https 当前握手失败，保持 http，不强制升级）。
     */
    override fun homeEntry(): SourceWebEntry =
        webEntry(SaMangaWebPolicy.HOME_URL, WEB_LABEL_HOME)

    /**
     * 搜索入口：官网当前没有可用 HTML 搜索页（`/search-result?keyword=` 实测 404、搜索 API 404），
     * 因此回退 `homeEntry()`，不伪造 `/search-result` 或任何 query 拼接。
     */
    override fun searchEntry(query: String): SourceWebEntry = homeEntry()

    /**
     * 作品页：`http://www.samanhua.com/cartoon/{id}`；来源不匹配/非法/空 ID 安全回退官网首页。
     */
    override fun workEntry(ref: WorkRef): SourceWebEntry {
        if (ref.sourceId != SOURCE_ID) return homeEntry()
        val comicId = SaMangaSite.normalizeComicId(ref.remoteId) ?: return homeEntry()
        return webEntry(SaMangaSite.detailUrl(comicId), WEB_LABEL_WORK)
    }

    /**
     * 章节页（锁定/付费/已购章节的官方入口）：`http://www.samanhua.com/cartoon/{comicId}/{chapterId}`。
     * 章节 ID 非法/空 → 回退作品页（workEntry）；作品 ID 非法/来源不匹配 → 回退官网首页（homeEntry）。
     */
    override fun chapterEntry(ref: ChapterRef): SourceWebEntry {
        if (ref.sourceId != SOURCE_ID) return homeEntry()
        val comicId = SaMangaSite.normalizeComicId(ref.remoteId) ?: return homeEntry()
        val chapterId = SaMangaSite.normalizeChapterId(ref.chapterId)
            ?: return workEntry(WorkRef(SOURCE_ID, comicId))
        return webEntry(SaMangaSite.chapterUrl(comicId, chapterId), WEB_LABEL_CHAPTER)
    }

    private fun webEntry(url: String, label: String): SourceWebEntry {
        val entry = SourceWebEntry(
            url = url,
            allowedHosts = WEB_ALLOWED_HOSTS,
            allowHttpHosts = WEB_ALLOW_HTTP_HOSTS,
            label = label
        )
        // 自检：任何入口都必须通过共享策略（精确官方域 + 仅本源 http 例外 + 入口 URL 自身合法）。
        SourceWebEntryPolicy.validateOrThrow(entry)
        return entry
    }

    // ---------- 内部工具 ----------

    private fun requireComicId(ref: WorkRef): String {
        if (ref.sourceId != SOURCE_ID) {
            throw SourceException(
                message = "来源引用不匹配：期望 $SOURCE_ID，实际 ${ref.sourceId}",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        return SaMangaSite.normalizeComicId(ref.remoteId)
            ?: throw SourceException(
                message = "作品编号无效，请重新选择作品",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
    }

    /**
     * 进程内短缓存 + 互斥合并：`LoadWorkDetailUseCase` 会并发调用 workDetail 与 chapters，
     * 这里保证同一作品只打一次详情 SSR；只缓存公开元数据（不含章节图片/正文），不落盘。
     */
    private suspend fun loadDetail(comicId: String): SaMangaDetail {
        val now = clock()
        synchronized(detailCache) {
            val cached = detailCache[comicId]
            if (cached != null && now - cached.atMillis in 0..detailCacheTtlMillis) {
                return cached.detail
            }
            if (cached != null) detailCache.remove(comicId)
        }
        return detailLock.withLock {
            val again = clock()
            synchronized(detailCache) {
                val cached = detailCache[comicId]
                if (cached != null && again - cached.atMillis in 0..detailCacheTtlMillis) {
                    return@withLock cached.detail
                }
            }
            val detail = try {
                detailLoader(comicId)
            } catch (e: Throwable) {
                throw mapSourceError(e, "作品详情加载失败，请稍后重试")
            }
            synchronized(detailCache) {
                detailCache[comicId] = CachedDetail(detail = detail, atMillis = clock())
            }
            detail
        }
    }

    private fun buildDetailExtra(detail: SaMangaDetail): Map<String, String> {
        val extra = LinkedHashMap<String, String>()
        detail.startChapterId?.let { extra[EXTRA_START_CHAPTER_ID] = it }
        if (detail.latestChapter.isNotBlank()) extra[EXTRA_LATEST_CHAPTER] = detail.latestChapter
        if (detail.updateStatus.isNotBlank()) extra[EXTRA_UPDATE_STATUS] = detail.updateStatus
        if (detail.popularity.isNotBlank()) extra[EXTRA_POPULARITY] = detail.popularity
        if (detail.followers.isNotBlank()) extra[EXTRA_FOLLOWERS] = detail.followers
        extra[EXTRA_OFFICIAL_URL] = SaMangaSite.detailUrl(detail.id)
        return extra
    }

    private fun SaMangaSearchResult.toSummary(): WorkSummary = WorkSummary(
        ref = WorkRef(SOURCE_ID, id),
        title = title,
        author = author.takeIf { it.isNotBlank() },
        coverUrl = coverUrl?.takeIf { SaMangaSite.isAllowedCoverUrl(it) },
        description = null,
        status = null,
        tags = emptyList()
    )

    /**
     * 统一把站点/网络/解析错误映射为 `SourceException`（中文可读、带 sourceId、保留取消语义）。
     * 非超时 `CancellationException` 原样重抛；`TimeoutCancellationException` 映射为 TIMEOUT。
     */
    private fun mapSourceError(error: Throwable, fallback: String): SourceException {
        if (error is CancellationException && error !is TimeoutCancellationException) throw error
        if (error is TimeoutCancellationException) {
            return SourceTimeoutException(
                message = "请求超时，请稍后重试",
                sourceId = SOURCE_ID,
                cause = error
            )
        }
        if (error is SourceException) {
            if (error.sourceId == null || error.sourceId == SOURCE_ID) return error
            return SourceException(
                message = SourceErrorMapper.message(error, fallback),
                kind = error.kind,
                sourceId = SOURCE_ID,
                cause = error
            )
        }
        if (error is SaMangaParseException) {
            return SourceException(
                message = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallback,
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID,
                cause = error
            )
        }
        if (error is SaMangaException) {
            val kind = kindOf(error)
            val message = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
            return if (kind == SourceErrorKind.TIMEOUT) {
                SourceTimeoutException(message = message, sourceId = SOURCE_ID, cause = error)
            } else {
                SourceException(message = message, kind = kind, sourceId = SOURCE_ID, cause = error)
            }
        }
        return SourceErrorMapper.map(error, sourceId = SOURCE_ID, fallback = fallback)
    }

    private fun kindOf(error: SaMangaException): SourceErrorKind {
        val status = error.httpStatus
        return when {
            status == 401 || status == 403 -> SourceErrorKind.AUTH_REQUIRED
            status == 404 || status == 410 -> SourceErrorKind.NOT_FOUND
            status == 408 -> SourceErrorKind.TIMEOUT
            status == 429 -> SourceErrorKind.RATE_LIMITED
            status != null && status >= 500 -> SourceErrorKind.UNKNOWN
            else -> when (error.cause) {
                is SocketTimeoutException -> SourceErrorKind.TIMEOUT
                is UnknownHostException, is ConnectException, is IOException -> SourceErrorKind.NETWORK
                else -> SourceErrorKind.UNKNOWN
            }
        }
    }

    companion object {
        const val SOURCE_ID = "sa_manga"
        const val SOURCE_NAME = "飒漫画"

        /** 搜索固定页大小（与 `SaMangaClient.search` 上限一致；SPI 搜索接口不暴露 pageSize）。 */
        const val FIXED_PAGE_SIZE = 20

        /** 页码游标上限，防止溢出/滥用；超出的游标按无效处理。 */
        const val MAX_PAGE_NUM = 10_000

        /** 搜索降级提示的固定前缀（`SourcePage.note` 必须包含；全源搜索 UI 据此提示）。 */
        const val DEGRADED_NOTE = "官网搜索接口当前不可用，以下为公开推荐目录匹配结果"

        const val EXTRA_START_CHAPTER_ID = "startChapterId"
        const val EXTRA_LATEST_CHAPTER = "latestChapter"
        const val EXTRA_UPDATE_STATUS = "updateStatus"
        const val EXTRA_POPULARITY = "popularity"
        const val EXTRA_FOLLOWERS = "followers"
        const val EXTRA_OFFICIAL_URL = "officialUrl"

        /** WebEntry 主框架允许的官方根域：`samanhua.com` 本身及其子域（策略按精确 host 或 `.host` 子域语义匹配）。 */
        val WEB_ALLOWED_HOSTS: Set<String> = setOf(SaMangaWebPolicy.SITE_HOST)

        /**
         * 仅本源允许的 http 主框架主机：根域即覆盖 `samanhua.com` 与 `www.`/`m.` 等子域。
         * 飒漫画 https 当前握手失败，只有 http 入口可用；其他来源/共享宿主仍不得放宽 http。
         */
        val WEB_ALLOW_HTTP_HOSTS: Set<String> = setOf(SaMangaWebPolicy.SITE_HOST)

        private const val WEB_LABEL_HOME = "飒漫画官网"
        private const val WEB_LABEL_WORK = "飒漫画作品页"
        private const val WEB_LABEL_CHAPTER = "飒漫画章节页"

        private const val DETAIL_CACHE_TTL_MILLIS = 60_000L
        private const val MAX_DETAIL_CACHE_ENTRIES = 8
    }
}
