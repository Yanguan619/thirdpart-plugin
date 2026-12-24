package com.dsh.vbz.plugin

import com.dsh.vbz.plugin.comic.ComicReaderSource
import com.dsh.vbz.source.api.ChapterRef
import com.dsh.vbz.source.api.ChapterSource
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.DetailSource
import com.dsh.vbz.source.api.PageSource
import com.dsh.vbz.source.api.SearchSource
import com.dsh.vbz.source.api.SourceCapability
import com.dsh.vbz.source.api.SourceCursor
import com.dsh.vbz.source.api.SourceErrorKind
import com.dsh.vbz.source.api.SourceErrorMapper
import com.dsh.vbz.source.api.SourceException
import com.dsh.vbz.source.api.SourceMetadata
import com.dsh.vbz.source.api.SourcePage
import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.SourceWebEntryPolicy
import com.dsh.vbz.source.api.WebEntrySource
import com.dsh.vbz.source.api.WorkDetail
import com.dsh.vbz.source.api.WorkRef
import com.dsh.vbz.source.api.WorkSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 咚漫来源适配器（Source SPI 第一阶段，2.34）。
 *
 * 只做现有公开数据层到 SPI 模型的映射与桥接，不重写解析/图片/Referer/锁定逻辑：
 * - [SearchSource]：`DongmanClient.search(keyword)` 单页结果，`nextCursor = null`；
 * - [DetailSource]：`DongmanClient.work(titleNo)`（即 `workFlow.last()`，读取完整公开目录）
 *   映射为 [WorkDetail]，官网地址/更新说明等放 `extra`；
 * - [ChapterSource]：按 `DongmanWork.episodes` 的阅读顺序映射章节，复用
 *   [DongmanReaderMapping.toComicChapters] 的 `locked/lockReason` 与标题兜底；
 *   `catalogNote != null` 时通过 [SourcePage.note] 原样透传，不静默当作完整目录；
 * - [PageSource]：按 WorkRef 取作品目录（优先短 TTL 缓存，未命中回源 `work(titleNo)`），
 *   交给 `DongmanComicReaderSource.forWork(client, work)` 构造共享阅读器数据源；
 *   `chapterId` 使用 `episodeNo`，与现有 `DongmanComicReaderSource` 的 `episodeById` 对齐；
 *   锁定章节沿用 `ComicChapter.locked`，阅读器/数据源不请求页面与图片。
 * - [WebEntrySource]（2.35 可选能力）：home/search/work/chapter 四个官方页面入口；只用于
 *   登录、付费、验证码、已锁/已购章节与官网兜底，不承载公开免费章节的阅读预览。
 *   `chapterEntry` 优先使用作品目录缓存里的 `DongmanEpisode.url`（官方阅读页），
 *   未命中/非法时回退官方作品页，绝不拼 `/viewer?title_no=`（实测 400）。
 *
 * 仅匿名公开数据，无 Cookie/新依赖/持久化；登录、付费、验证码与已购章节仍走应用内官方 WebView。
 */
class DongmanSource(
    private val backend: DongmanSourceBackend = DongmanClientBackend(),
    cacheTtlMillis: Long = WORK_CACHE_TTL_MILLIS,
    nowMillis: () -> Long = { System.currentTimeMillis() }
) : SearchSource, DetailSource, ChapterSource, PageSource, WebEntrySource {

    init {
        require(cacheTtlMillis >= 0L) { "cacheTtlMillis 不能为负数" }
    }

    override val metadata: SourceMetadata = SourceMetadata(
        id = SOURCE_ID,
        name = SOURCE_NAME,
        capabilities = CAPABILITIES
    )

    private val workCache = DongmanWorkCache(cacheTtlMillis, nowMillis)

    override suspend fun search(query: String, cursor: SourceCursor?): SourcePage<WorkSummary> {
        if (cursor != null) {
            throw SourceException(
                message = "咚漫搜索为单页结果，没有更多页。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        val keyword = query.trim()
        if (keyword.isEmpty()) return SourcePage(emptyList())
        return mapSourceErrors {
            val results = backend.search(keyword)
            SourcePage(
                items = results.mapNotNull { it.toWorkSummaryOrNull() },
                nextCursor = null,
                note = null
            )
        }
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        val titleNo = requireTitleNo(ref)
        val work = loadWork(titleNo)
        return work.toWorkDetail(titleNo)
    }

    override suspend fun chapters(ref: WorkRef, cursor: SourceCursor?): SourcePage<ChapterSummary> {
        if (cursor != null) {
            throw SourceException(
                message = "咚漫公开目录一次返回全部章节，没有更多页。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        val titleNo = requireTitleNo(ref)
        val work = loadWork(titleNo)
        return work.toChapterPage(titleNo)
    }

    override suspend fun readerSource(ref: WorkRef): ComicReaderSource {
        val titleNo = requireTitleNo(ref)
        val work = loadWork(titleNo)
        return mapSourceErrors { backend.readerSource(work) }
    }

    // ---- WebEntry：官方网页入口（登录/付费/验证码/锁定章/官网兜底，不做公开章阅读预览） ----

    override fun homeEntry(): SourceWebEntry? =
        buildWebEntry(DongmanSite.HOME, WEB_LABEL_HOME)

    override fun searchEntry(query: String): SourceWebEntry? {
        val keyword = query.trim()
        if (keyword.isEmpty()) return null
        return buildWebEntry(DongmanSite.searchUrl(keyword), WEB_LABEL_SEARCH)
    }

    override fun workEntry(ref: WorkRef): SourceWebEntry? {
        val titleNo = webTitleNoOrNull(ref) ?: return null
        return buildWebEntry(DongmanSite.workUrl(titleNo), WEB_LABEL_WORK)
    }

    /**
     * 章节官方入口。
     *
     * 优先使用进程内作品目录缓存（由详情/目录/阅读源拉取公开目录时写入）中匹配
     * `chapterId == episodeNo` 的 `DongmanEpisode.url`（官方 `/viewer?...` 阅读页）；
     * 缓存未命中、目录没有该章节或 URL 不是官方 `/viewer` 页面时回退官方作品页。
     * 不构造 `https://www.dongmanmanhua.cn/viewer?title_no=…&episode_no=…`（实测 HTTP 400）。
     * 纯同步、无网络、无 Cookie：缓存未命中不会触发回源。
     */
    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        if (ref.sourceId != SOURCE_ID) return null
        val titleNo = webTitleNoOrNull(ref.workRef) ?: return null
        val chapterId = ref.chapterId.trim()
        if (chapterId.isEmpty()) return null
        val cachedEpisode = workCache.peek(titleNo)?.episodes?.firstOrNull { it.episodeNo == chapterId }
        val viewerUrl = cachedEpisode?.url?.let(DongmanSite::normalizeEpisodeUrl)
        return if (viewerUrl != null) {
            buildWebEntry(viewerUrl, WEB_LABEL_CHAPTER)
        } else {
            buildWebEntry(DongmanSite.workUrl(titleNo), WEB_LABEL_WORK)
        }
    }

    /** WebEntry 的 ref 校验：只接受本来源、纯数字作品 id（与数据接口一致）；非法返回 null。 */
    private fun webTitleNoOrNull(ref: WorkRef): String? {
        if (ref.sourceId != SOURCE_ID) return null
        val titleNo = ref.remoteId.trim()
        if (titleNo.isEmpty() || !titleNo.all { it.isDigit() }) return null
        return titleNo
    }

    /**
     * 构造并校验官方网页入口。所有入口统一：
     * - `allowedHosts = {"dongmanmanhua.cn"}`（含子域，由 [SourceWebEntryPolicy] 判定）；
     * - `allowHttpHosts = emptySet()`（统一 https，无必须 http 场景）；
     * - 再次经 [SourceWebEntryPolicy.validate] 校验，不合法时不交给宿主（由宿主回退官网首页）。
     */
    private fun buildWebEntry(url: String, label: String): SourceWebEntry? {
        val entry = SourceWebEntry(
            url = url,
            allowedHosts = WEB_ALLOWED_HOSTS,
            allowHttpHosts = emptySet(),
            label = label
        )
        return entry.takeIf { SourceWebEntryPolicy.validate(it) }
    }

    private suspend fun loadWork(titleNo: String): DongmanWork = mapSourceErrors {
        // 同一作品并发请求（LoadWorkDetailUseCase 并发加载详情+目录）只回源一次；
        // 之后 readerSource 命中缓存，避免点章节时再次拉取整份公开目录。
        workCache.load(titleNo) { backend.work(titleNo) }
    }

    private fun requireTitleNo(ref: WorkRef): String {
        if (ref.sourceId != SOURCE_ID) {
            throw SourceException(
                message = "该作品不属于咚漫来源（${ref.sourceId}）。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        val titleNo = ref.remoteId.trim()
        if (titleNo.isEmpty() || !titleNo.all { it.isDigit() }) {
            throw SourceException(
                message = DongmanErrors.INVALID_WORK_ID,
                kind = SourceErrorKind.NOT_FOUND,
                sourceId = SOURCE_ID
            )
        }
        return titleNo
    }

    private suspend fun <T> mapSourceErrors(block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        // 取消必须原样向上传播（包括用例层 withTimeoutOrNull 触发的取消）。
        throw e
    } catch (e: SourceException) {
        throw e
    } catch (e: DongmanLockedException) {
        throw SourceException(
            message = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: DongmanErrors.LOCKED_CATALOG,
            kind = SourceErrorKind.AUTH_REQUIRED,
            sourceId = SOURCE_ID,
            cause = e
        )
    } catch (e: DongmanException) {
        val message = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_ERROR_MESSAGE
        throw SourceException(
            message = message,
            kind = sourceKindForMessage(message),
            sourceId = SOURCE_ID,
            cause = e
        )
    } catch (e: Exception) {
        throw SourceErrorMapper.map(e, SOURCE_ID, DEFAULT_ERROR_MESSAGE)
    }

    companion object {
        const val SOURCE_ID = "dongman"
        const val SOURCE_NAME = "咚漫"
        const val DEFAULT_ERROR_MESSAGE = "咚漫请求失败，请稍后重试。"

        /** 作品目录缓存 TTL：详情/目录/阅读共用，减少长目录重复分页请求。 */
        const val WORK_CACHE_TTL_MILLIS = 10 * 60 * 1000L

        /** 目录未读完整（`catalogNote != null`）时的短 TTL，便于稍后重试补齐。 */
        const val PARTIAL_CACHE_TTL_MILLIS = 30 * 1000L

        /** 进程内最多缓存的公开目录作品数（LRU 淘汰）。 */
        const val MAX_CACHED_WORKS = 8

        /** `WorkDetail.extra`：官网作品页地址（`DongmanWork.url`）。 */
        const val EXTRA_OFFICIAL_URL = "url"

        /** `WorkDetail.extra`：官网更新说明（如「在周二更新」）。 */
        const val EXTRA_UPDATE_NOTE = "updateNote"

        /** `WorkDetail.extra`：官网原始分类串（如「校园 恋爱」）；`tags` 为拆分后的列表。 */
        const val EXTRA_GENRE = "genre"

        /** `WorkDetail.extra`：目录未读完整的说明；与 `ChapterSource` 的 `SourcePage.note` 同源。 */
        const val EXTRA_CATALOG_NOTE = "catalogNote"

        /** WebEntry 主框架白名单：`dongmanmanhua.cn` 及子域（`SourceWebEntryPolicy` 子域语义）。 */
        val WEB_ALLOWED_HOSTS: Set<String> = setOf("dongmanmanhua.cn")

        const val WEB_LABEL_HOME = "咚漫官网"
        const val WEB_LABEL_SEARCH = "咚漫搜索"
        const val WEB_LABEL_WORK = "咚漫作品页"
        const val WEB_LABEL_CHAPTER = "咚漫章节页"

        val CAPABILITIES: Set<SourceCapability> = setOf(
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PAGES
        )
    }
}

/**
 * 咚漫适配器后端。
 *
 * 默认 [DongmanClientBackend] 直接转发现有 [DongmanClient] 与
 * [DongmanComicReaderSource]；单测可注入假后端，不访问网络。
 */
interface DongmanSourceBackend {
    suspend fun search(keyword: String): List<DongmanSearchResult>

    suspend fun work(titleNo: String): DongmanWork

    fun readerSource(work: DongmanWork): ComicReaderSource
}

/** 生产后端：不改变现有公开数据层行为，仅转发。 */
class DongmanClientBackend(
    private val client: DongmanClient = DongmanClient()
) : DongmanSourceBackend {
    override suspend fun search(keyword: String): List<DongmanSearchResult> = client.search(keyword)

    override suspend fun work(titleNo: String): DongmanWork = client.work(titleNo)

    override fun readerSource(work: DongmanWork): ComicReaderSource =
        DongmanComicReaderSource.forWork(client, work)
}

/** 进程内目录缓存：同作品单飞（per-key Mutex）+ 短 TTL + LRU；不持久化到磁盘。 */
private class DongmanWorkCache(
    private val ttlMillis: Long,
    private val nowMillis: () -> Long
) {
    private class Entry(val work: DongmanWork, val expiresAtMillis: Long)

    private val lock = Any()
    private val entries = object : LinkedHashMap<String, Entry>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Entry>?): Boolean =
            size > DongmanSource.MAX_CACHED_WORKS
    }
    private val keyLocks = HashMap<String, Mutex>()

    suspend fun load(titleNo: String, loader: suspend () -> DongmanWork): DongmanWork {
        get(titleNo)?.let { return it }
        val keyLock = synchronized(lock) { keyLocks.getOrPut(titleNo) { Mutex() } }
        return keyLock.withLock {
            get(titleNo)?.let { return@withLock it }
            val work = loader()
            put(titleNo, work)
            work
        }
    }

    /** 只读查看缓存（不触发网络、不等待在途请求）；供同步的 WebEntry 入口使用。 */
    fun peek(titleNo: String): DongmanWork? = get(titleNo)

    private fun get(titleNo: String): DongmanWork? = synchronized(lock) {
        val entry = entries[titleNo] ?: return null
        if (nowMillis() >= entry.expiresAtMillis) {
            entries.remove(titleNo)
            null
        } else {
            entry.work
        }
    }

    private fun put(titleNo: String, work: DongmanWork) = synchronized(lock) {
        val effectiveTtl = if (work.catalogNote.isNullOrBlank()) {
            ttlMillis
        } else {
            minOf(ttlMillis, DongmanSource.PARTIAL_CACHE_TTL_MILLIS)
        }
        entries[titleNo] = Entry(work, nowMillis() + effectiveTtl)
    }
}

private fun DongmanSearchResult.toWorkSummaryOrNull(): WorkSummary? {
    val id = titleNo.trim()
    if (id.isEmpty()) return null
    return WorkSummary(
        ref = WorkRef(DongmanSource.SOURCE_ID, id),
        title = title.trim(),
        author = author.trim().takeIf { it.isNotEmpty() },
        coverUrl = coverUrl.trim().takeIf { it.isNotEmpty() },
        description = null,
        status = null,
        tags = splitGenres(genre)
    )
}

private fun DongmanWork.toWorkDetail(titleNo: String): WorkDetail {
    val updateNote = updateNote.trim()
    val extra = buildMap {
        url.trim().takeIf { it.isNotEmpty() }?.let { put(DongmanSource.EXTRA_OFFICIAL_URL, it) }
        updateNote.takeIf { it.isNotEmpty() }?.let { put(DongmanSource.EXTRA_UPDATE_NOTE, it) }
        genre.trim().takeIf { it.isNotEmpty() }?.let { put(DongmanSource.EXTRA_GENRE, it) }
        catalogNote?.trim()?.takeIf { it.isNotEmpty() }?.let {
            put(DongmanSource.EXTRA_CATALOG_NOTE, it)
        }
    }
    return WorkDetail(
        ref = WorkRef(DongmanSource.SOURCE_ID, titleNo),
        title = title.trim(),
        author = author.trim().takeIf { it.isNotEmpty() },
        coverUrl = coverUrl.trim().takeIf { it.isNotEmpty() },
        description = summary.trim(),
        status = updateNote.takeIf { it.isNotEmpty() },
        tags = splitGenres(genre),
        chapterCount = episodes.size,
        extra = extra
    )
}

private fun DongmanWork.toChapterPage(titleNo: String): SourcePage<ChapterSummary> {
    // 复用阅读器的锁定/标题兜底逻辑，保证 ChapterSummary、toComicChapter() 与
    // DongmanComicReaderSource 三者的 chapterId/locked 完全一致。
    val comicChapters = DongmanReaderMapping.toComicChapters(episodes)
    val items = episodes.zip(comicChapters).mapIndexed { index, (episode, chapter) ->
        ChapterSummary(
            ref = ChapterRef(
                sourceId = DongmanSource.SOURCE_ID,
                remoteId = titleNo,
                chapterId = chapter.id
            ),
            title = chapter.title,
            index = index,
            locked = chapter.locked,
            lockReason = chapter.lockReason,
            publishedAt = episode.date.trim().takeIf { it.isNotEmpty() }
        )
    }
    return SourcePage(
        items = items,
        nextCursor = null,
        note = catalogNote?.trim()?.takeIf { it.isNotEmpty() }
    )
}

private fun splitGenres(raw: String): List<String> =
    raw.split(Regex("[\\s,，、/]+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()

/**
 * 把咚漫可读中文错误文案归类为 SPI 错误类型；仅在适配器边界使用，不改变底层异常。
 */
private fun sourceKindForMessage(message: String): SourceErrorKind = when {
    message.contains("HTTP 403") || message.contains("访问被拒绝") -> SourceErrorKind.AUTH_REQUIRED
    message.contains("HTTP 429") || message.contains("请求过于频繁") -> SourceErrorKind.RATE_LIMITED
    message.contains("HTTP 404") ||
        message.contains("不存在或已下架") ||
        message.contains("页面不存在") ||
        message.contains("作品编号无效") -> SourceErrorKind.NOT_FOUND
    message.contains("HTTP 5") ||
        message.contains("连接咚漫失败") ||
        message.contains("读取咚漫响应失败") -> SourceErrorKind.NETWORK
    message.contains("超时") -> SourceErrorKind.TIMEOUT
    message.contains("空页面") ||
        message.contains("没有可读图片") ||
        message.contains("链接无效") ||
        message.contains("非官方") -> SourceErrorKind.PARSE
    message.contains("需要登录") ||
        message.contains("咚币") ||
        message.contains("等待免费") -> SourceErrorKind.AUTH_REQUIRED
    else -> SourceErrorKind.UNKNOWN
}
