package com.dsh.vbz.plugin.tencentcomic

import com.dsh.vbz.plugin.comic.ComicReaderSource
import com.dsh.vbz.source.api.ChapterRef
import com.dsh.vbz.source.api.ChapterSource
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.DetailSource
import com.dsh.vbz.source.api.PageSource
import com.dsh.vbz.source.api.SearchSource
import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.SourceWebEntryPolicy
import com.dsh.vbz.source.api.SourceCapability
import com.dsh.vbz.source.api.SourceCursor
import com.dsh.vbz.source.api.SourceErrorKind
import com.dsh.vbz.source.api.SourceErrorMapper
import com.dsh.vbz.source.api.SourceException
import com.dsh.vbz.source.api.SourceMetadata
import com.dsh.vbz.source.api.SourcePage
import com.dsh.vbz.source.api.WorkDetail
import com.dsh.vbz.source.api.WorkRef
import com.dsh.vbz.source.api.WorkSummary
import com.dsh.vbz.source.api.WebEntrySource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 腾讯动漫（tencent_comic）对 2.34 Source SPI 的适配器。
 *
 * 仅做“现有数据层 → SPI 模型”的映射，不重写任何解析/签名/图片逻辑：
 * - 搜索：包 [TencentComicClient.search]；`cursor` 为页码字符串（缺省第 1 页），
 *   是否还有下一页按 `results.size < total` 与页码上限保守判断；
 * - 详情/目录：包 [TencentComicClient.detail]；详情与目录共享同一次请求
 *   （短 TTL 缓存 + in-flight 合并，见 [loadDetail]）；腾讯目录 SSR 一次返回全量，
 *   目录不支持翻页，首屏 `nextCursor = null`；
 * - 章节 id：`ChapterSummary.ref.chapterId` 采用 `TencentComicReaderSource` 约定的
 *   `comicId:chapterId` 复合 id（复用 [TencentComicChapter.toComicChapter] 的映射与
 *   锁定文案）；`ChapterSummary.toComicChapter()` 后可直接交给共享阅读器；
 * - 阅读：`readerSource(ref)` 返回 [TencentComicReaderSource]（默认构造），
 *   章节页 nonce/去噪/图片域白名单/12 MB 上限/锁定校验全部复用；锁定章由
 *   阅读器与 ReaderSource 拦截，不请求章节页/图片；
 * - 错误：网络/超时/解析/锁定等统一映射为带中文文案的 [SourceException]
 *   （`sourceId = tencent_comic`），协程取消原样重抛；
 * - 官方网页入口（[WebEntrySource]，2.35）：只构造腾讯官方页面 URL 并应用
 *   [TencentComicWebPolicy] 同源的 host 白名单，用于登录/付费/验证码/已锁/已购章节
 *   与官方兜底；不承载公开免费章阅读预览。所有返回 entry 均经
 *   [SourceWebEntryPolicy.validate] 校验，非法/不一致的 ref 安全回退到 work/home；
 * - 无 Cookie/账号态、无新依赖；不改变现有 UI/Client/Nonce/Reader/SPI/注册表。
 *
 * 不声明 BROWSE：腾讯动漫当前没有接入公开热门/分类列表。
 */
class TencentComicSource(
    private val client: TencentComicClient = TencentComicClient(),
    private val searchLoader: suspend (query: String, page: Int) -> TencentComicSearchPage = { query, page ->
        client.search(query, page)
    },
    private val detailLoader: suspend (id: String) -> TencentComicDetail = { id ->
        client.detail(id)
    },
    private val readerSourceFactory: (WorkRef) -> ComicReaderSource = { _ ->
        TencentComicReaderSource(client)
    },
    private val detailCacheTtlMillis: Long = DEFAULT_DETAIL_CACHE_TTL_MILLIS,
    private val nowMillis: () -> Long = { System.currentTimeMillis() }
) : SearchSource, DetailSource, ChapterSource, PageSource, WebEntrySource {

    init {
        require(detailCacheTtlMillis >= 0L) { "detailCacheTtlMillis 不能为负数" }
    }

    override val metadata: SourceMetadata = SourceMetadata(
        id = SOURCE_ID,
        name = SOURCE_NAME,
        capabilities = setOf(
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PAGES
        )
    )

    // ------------------------------------------------------------------
    // SearchSource
    // ------------------------------------------------------------------

    override suspend fun search(
        query: String,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> = guard("搜索失败，请稍后重试") {
        val page = parseSearchPage(cursor)
        val keyword = query.trim()
        if (keyword.isEmpty()) {
            // 用例层会拦截空 query；直接调用适配器时空关键词也不应发请求。
            return@guard SourcePage(emptyList())
        }
        val result = searchLoader(keyword, page)
        val items = result.results.mapNotNull { summary ->
            val id = summary.id.trim()
            if (id.isEmpty() || summary.title.isBlank()) return@mapNotNull null
            WorkSummary(
                ref = WorkRef(sourceId = SOURCE_ID, remoteId = id),
                title = summary.title.trim(),
                coverUrl = summary.coverUrl?.trim()?.takeIf { it.isNotEmpty() },
                tags = summary.tags.map { it.trim() }.filter { it.isNotEmpty() }
            )
        }
        // 保守翻页：本页为空、或本页数量已达到 total、或已达页码上限时不给下一页。
        // 与现有插件 ViewModel 的“results.size < total 才加载更多”保持一致；
        // 不跨页累计，因此不保证最后一页后还能继续（宁可不翻，不去猜）。
        val hasNext = result.results.isNotEmpty() &&
            result.results.size < result.total &&
            page < MAX_SEARCH_PAGE
        SourcePage(
            items = items,
            nextCursor = if (hasNext) SourceCursor((page + 1).toString()) else null
        )
    }

    // ------------------------------------------------------------------
    // DetailSource
    // ------------------------------------------------------------------

    override suspend fun workDetail(ref: WorkRef): WorkDetail = guard("加载作品详情失败，请稍后重试") {
        requireTencentWorkRef(ref)
        val detail = loadDetail(ref.remoteId)
        val category = detail.category.trim()
        val latest = detail.latestChapter.trim()
        val updateTime = detail.updateTime.trim()
        val extra = buildMap {
            put(EXTRA_OFFICIAL_URL, TencentComicUrls.detail(ref.remoteId))
            if (latest.isNotEmpty()) put(EXTRA_LATEST_CHAPTER, latest)
            if (updateTime.isNotEmpty()) put(EXTRA_UPDATE_TIME, updateTime)
            if (category.isNotEmpty()) put(EXTRA_CATEGORY, category)
        }
        WorkDetail(
            ref = ref,
            title = detail.title.trim(),
            author = detail.author.trim().takeIf { it.isNotEmpty() },
            coverUrl = detail.coverUrl?.trim()?.takeIf { it.isNotEmpty() },
            description = detail.description,
            status = detail.status.trim().takeIf { it.isNotEmpty() },
            tags = if (category.isEmpty()) emptyList() else listOf(category),
            chapterCount = detail.chapters.size,
            extra = extra
        )
    }

    // ------------------------------------------------------------------
    // ChapterSource
    // ------------------------------------------------------------------

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> = guard("加载章节目录失败，请稍后重试") {
        requireTencentWorkRef(ref)
        // 腾讯公开目录一次 SSR 返回全部章节，首屏 nextCursor=null；不接受续页游标。
        if (cursor != null) {
            return@guard SourcePage(emptyList())
        }
        val detail = loadDetail(ref.remoteId)
        val items = detail.chapters.mapIndexed { index, chapter ->
            val chapterId = chapter.id.trim()
            if (!NUMERIC_ID.matches(chapterId)) {
                throw SourceException(
                    message = "章节目录格式异常，请稍后重试",
                    kind = SourceErrorKind.PARSE,
                    sourceId = SOURCE_ID
                )
            }
            val mapped = chapter.toComicChapter(ref.remoteId)
            ChapterSummary(
                ref = ChapterRef(
                    sourceId = SOURCE_ID,
                    remoteId = ref.remoteId,
                    chapterId = mapped.id
                ),
                title = chapter.title.trim(),
                index = index,
                locked = mapped.locked,
                lockReason = mapped.lockReason
            )
        }
        SourcePage(items = items, nextCursor = null)
    }

    // ------------------------------------------------------------------
    // PageSource
    // ------------------------------------------------------------------

    override suspend fun readerSource(ref: WorkRef): ComicReaderSource =
        guard("初始化阅读数据源失败，请稍后重试") {
            requireTencentWorkRef(ref)
            readerSourceFactory(ref)
        }

    // ------------------------------------------------------------------
    // WebEntrySource（2.35 官方网页入口；不承载公开免费章阅读预览）
    // ------------------------------------------------------------------

    /**
     * 官方首页：`https://ac.qq.com/`。
     * 所有 entry 共用同一腾讯官方主框架白名单（见 [WEB_ENTRY_ALLOWED_HOSTS]）。
     */
    override fun homeEntry(): SourceWebEntry? =
        buildWebEntry(TencentComicUrls.SITE, WEB_ENTRY_LABEL_HOME)

    /**
     * 官方搜索页：`https://ac.qq.com/Comic/searchList/search/<URLEncoded(query)>`（第 1 页）。
     * `query` 先 trim；空白 query 安全回退 [homeEntry]（不构造空搜索路径）。
     */
    override fun searchEntry(query: String): SourceWebEntry? {
        val keyword = query.trim()
        if (keyword.isEmpty()) return homeEntry()
        return buildWebEntry(TencentComicUrls.search(keyword), WEB_ENTRY_LABEL_SEARCH)
            ?: homeEntry()
    }

    /**
     * 官方作品页：`https://ac.qq.com/Comic/comicInfo/id/{remoteId}`。
     * 来源不匹配或 remoteId 非纯数字时安全回退 [homeEntry]。
     */
    override fun workEntry(ref: WorkRef): SourceWebEntry? {
        if (!isTencentWebWorkRef(ref)) return homeEntry()
        return buildWebEntry(TencentComicUrls.detail(ref.remoteId), WEB_ENTRY_LABEL_WORK)
            ?: homeEntry()
    }

    /**
     * 官方章节页：`https://ac.qq.com/ComicView/index/id/{comicId}/cid/{cid}`。
     *
     * `ref.chapterId` 约定为阅读器复合 id `comicId:chapterId`（与
     * [TencentComicSource.chapters] / [TencentComicReaderSource] 一致）：
     * - 先 `parseReaderChapterId` 拆分并校验数字格式；
     * - 再要求 `comicId == ref.workRef.remoteId`，防止把任意章节/作品拼进 URL；
     * - 非法或不一致时安全回退到该 ref 的作品页；作品 ref 本身无效时回退首页。
     */
    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        if (ref.sourceId != SOURCE_ID) return homeEntry()
        val workRef = ref.workRef
        if (!isTencentWebWorkRef(workRef)) return homeEntry()
        val parsed = TencentComicUrls.parseReaderChapterId(ref.chapterId)
            ?: return workEntry(workRef)
        val (comicId, chapterId) = parsed
        if (comicId != workRef.remoteId) return workEntry(workRef)
        return buildWebEntry(
            TencentComicUrls.chapter(comicId, chapterId),
            WEB_ENTRY_LABEL_CHAPTER
        ) ?: workEntry(workRef)
    }

    private fun isTencentWebWorkRef(ref: WorkRef): Boolean =
        ref.sourceId == SOURCE_ID && NUMERIC_ID.matches(ref.remoteId)

    /**
     * 构造 entry 并强制经 [SourceWebEntryPolicy.validate]：
     * - `allowedHosts` = [WEB_ENTRY_ALLOWED_HOSTS]（`ac.qq.com` 子域 + 精确 QQ/微信/支付域）；
     * - `allowHttpHosts` 为空（全部 https）；
     * - 校验失败返回 null，由调用方回退 work/home（不会返回未校验 entry）。
     */
    private fun buildWebEntry(url: String, label: String): SourceWebEntry? {
        val entry = SourceWebEntry(
            url = url,
            allowedHosts = WEB_ENTRY_ALLOWED_HOSTS,
            allowHttpHosts = emptySet(),
            label = label
        )
        return entry.takeIf { SourceWebEntryPolicy.validate(it) }
    }

    // ------------------------------------------------------------------
    // 详情短缓存 + in-flight 合并
    // ------------------------------------------------------------------

    /**
     * 读取详情（详情页与目录共用）。
     *
     * - 同一作品在 [detailCacheTtlMillis] 内复用；
     * - 并发请求合并为一次 [detailLoader]：后到者等待先到者的结果；
     * - 先到者被取消时，等待者会重新尝试成为加载者，而不会跟着被取消；
     * - 失败不缓存，但并发等待者共享同一次失败，不会自动重试（避免 403/429 二次请求）；
     * - 缓存只保存公开元数据（标题/目录等），不保存图片，最多 [MAX_CACHED_WORKS] 个作品。
     */
    private suspend fun loadDetail(remoteId: String): TencentComicDetail {
        while (true) {
            var cached: TencentComicDetail? = null
            var waiter: CompletableDeferred<DetailOutcome>? = null
            var owner: CompletableDeferred<DetailOutcome>? = null
            cacheLock.withLock {
                val entry = detailCache[remoteId]
                if (entry != null && nowMillis() - entry.loadedAtMillis < detailCacheTtlMillis) {
                    cached = entry.detail
                }
                if (cached == null) {
                    val existing = detailInFlight[remoteId]
                    if (existing != null) {
                        waiter = existing
                    } else {
                        val created = CompletableDeferred<DetailOutcome>()
                        detailInFlight[remoteId] = created
                        owner = created
                    }
                }
            }
            cached?.let { return it }
            waiter?.let { pending ->
                when (val outcome = pending.await()) {
                    is DetailOutcome.Success -> return outcome.detail
                    is DetailOutcome.Failure -> throw outcome.error
                    DetailOutcome.Retry -> return@let
                }
            }
            val mine = owner ?: continue
            try {
                val detail = detailLoader(remoteId)
                cacheLock.withLock {
                    detailInFlight.remove(remoteId)
                    detailCache[remoteId] = CachedDetail(detail, nowMillis())
                    trimCacheLocked()
                }
                mine.complete(DetailOutcome.Success(detail))
                return detail
            } catch (e: CancellationException) {
                cacheLock.withLock { detailInFlight.remove(remoteId) }
                mine.complete(DetailOutcome.Retry)
                throw e
            } catch (e: Throwable) {
                cacheLock.withLock { detailInFlight.remove(remoteId) }
                mine.complete(DetailOutcome.Failure(e))
                throw e
            }
        }
    }

    private fun trimCacheLocked() {
        while (detailCache.size > MAX_CACHED_WORKS) {
            val oldest = detailCache.entries.minByOrNull { it.value.loadedAtMillis }?.key ?: break
            detailCache.remove(oldest)
        }
    }

    // ------------------------------------------------------------------
    // 校验 / 错误映射
    // ------------------------------------------------------------------

    private fun requireTencentWorkRef(ref: WorkRef) {
        if (ref.sourceId != SOURCE_ID) {
            throw SourceException(
                message = "作品不属于腾讯动漫来源",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        if (!NUMERIC_ID.matches(ref.remoteId)) {
            throw SourceException(
                message = "作品标识无效，请重新搜索或打开作品",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
    }

    private fun parseSearchPage(cursor: SourceCursor?): Int {
        if (cursor == null) return 1
        val raw = cursor.value.trim()
        val page = if (CURSOR_PAGE.matches(raw)) raw.toIntOrNull() else null
        if (page == null || page < 1 || page > MAX_SEARCH_PAGE) {
            throw SourceException(
                message = "搜索页码无效，请重新搜索",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
        return page
    }

    private suspend fun <T> guard(fallback: String, block: suspend () -> T): T {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw mapError(e, fallback)
        }
    }

    private fun mapError(error: Throwable, fallback: String): SourceException {
        if (error is SourceException) return error
        if (error is TencentComicException) {
            val text = error.message?.trim().orEmpty().ifEmpty { fallback }
            return SourceException(
                message = text,
                kind = kindOfTencentMessage(text),
                sourceId = SOURCE_ID,
                cause = error
            )
        }
        return SourceErrorMapper.map(
            error = error,
            sourceId = SOURCE_ID,
            fallback = fallback
        )
    }

    private fun kindOfTencentMessage(message: String): SourceErrorKind = when {
        message.contains("超时") -> SourceErrorKind.TIMEOUT
        message.contains("429") || message.contains("频繁") -> SourceErrorKind.RATE_LIMITED
        message.contains("403") || message.contains("被拒绝") ||
            message.contains("登录") || message.contains("购买") ||
            message.contains("解锁") -> SourceErrorKind.AUTH_REQUIRED
        message.contains("不存在") || message.contains("下架") -> SourceErrorKind.NOT_FOUND
        message.contains("网络") || message.contains("连接") ||
            message.contains("服务器") -> SourceErrorKind.NETWORK
        message.contains("解析") || message.contains("解码") ||
            message.contains("校验") || message.contains("格式") ||
            message.contains("无法识别") || message.contains("缺少") ||
            message.contains("不完整") || message.contains("过大") -> SourceErrorKind.PARSE
        else -> SourceErrorKind.UNKNOWN
    }

    private data class CachedDetail(
        val detail: TencentComicDetail,
        val loadedAtMillis: Long
    )

    private sealed interface DetailOutcome {
        data class Success(val detail: TencentComicDetail) : DetailOutcome
        data class Failure(val error: Throwable) : DetailOutcome
        data object Retry : DetailOutcome
    }

    companion object {
        const val SOURCE_ID = "tencent_comic"
        const val SOURCE_NAME = "腾讯动漫"
        const val DEFAULT_DETAIL_CACHE_TTL_MILLIS = 60_000L
        const val MAX_SEARCH_PAGE = 50
        const val MAX_CACHED_WORKS = 32
        const val EXTRA_OFFICIAL_URL = "officialUrl"
        const val EXTRA_LATEST_CHAPTER = "latestChapter"
        const val EXTRA_UPDATE_TIME = "updateTime"
        const val EXTRA_CATEGORY = "category"
        const val WEB_ENTRY_LABEL_HOME = "腾讯动漫官网"
        const val WEB_ENTRY_LABEL_SEARCH = "腾讯动漫搜索"
        const val WEB_ENTRY_LABEL_WORK = "腾讯动漫作品页"
        const val WEB_ENTRY_LABEL_CHAPTER = "腾讯动漫官方章节页"

        /**
         * WebEntry 主框架白名单，与 [TencentComicWebPolicy.isAllowedWebHost] 保持同一集合：
         * - `ac.qq.com` 及子域（覆盖 `m.ac.qq.com` 等；首页/搜索/详情/章节/登录回跳）；
         * - 精确 QQ/微信/支付域：`graph.qq.com`（QQ OAuth）、`open.weixin.qq.com`（微信 OAuth）、
         *   `pay.qq.com`、`qpay.qq.com`、`wx.tenpay.com`、`ptlogin2.qq.com`、
         *   `xui.ptlogin2.qq.com`、`ssl.ptlogin2.qq.com`、`tenpay.com`（含子域）。
         *
         * 刻意**不含** `qq.com` / `weixin.qq.com` 通配，不放行其它第三方 OAuth/支付域；
         * 如真机发现白名单外腾讯官方域，需产品确认后同步更新本集合与 WebPolicy。
         */
        val WEB_ENTRY_ALLOWED_HOSTS: Set<String> = setOf(
            TencentComicWebPolicy.PAGE_HOST,
            "graph.qq.com",
            "open.weixin.qq.com",
            "pay.qq.com",
            "qpay.qq.com",
            "wx.tenpay.com",
            "ptlogin2.qq.com",
            "xui.ptlogin2.qq.com",
            "ssl.ptlogin2.qq.com",
            "tenpay.com"
        )

        private val NUMERIC_ID = Regex("""^\d+$""")
        private val CURSOR_PAGE = Regex("""^[1-9]\d*$""")
    }

    private val cacheLock = Mutex()
    private val detailCache = HashMap<String, CachedDetail>()
    private val detailInFlight = HashMap<String, CompletableDeferred<DetailOutcome>>()
}
