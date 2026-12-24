package com.dsh.vbz.plugin.iqiyicomic

import com.dsh.vbz.plugin.comic.ComicReaderSource
import com.dsh.vbz.source.api.BrowseSource
import com.dsh.vbz.source.api.ChapterSource
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.ChapterRef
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
import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.SourceWebEntryPolicy
import com.dsh.vbz.source.api.WorkDetail
import com.dsh.vbz.source.api.WorkRef
import com.dsh.vbz.source.api.WorkSummary
import com.dsh.vbz.source.api.WebEntrySource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 适配器使用的最小后端能力。
 *
 * 生产环境由 [ClientBackend] 包装现有 [IqiyiComicClient]；离线单测可注入假实现，
 * 不访问网络、不改变现有签名/解析/图片校验逻辑。
 */
interface IqiyiComicSourceBackend {
    suspend fun search(query: String, page: Int): IqiyiComicSearchPage
    suspend fun popular(): List<IqiyiComicSummary>
    suspend fun detail(comicId: Long): IqiyiComicDetail
}

private class ClientBackend(
    private val client: IqiyiComicClient
) : IqiyiComicSourceBackend {
    override suspend fun search(query: String, page: Int): IqiyiComicSearchPage =
        client.search(query, page)

    override suspend fun popular(): List<IqiyiComicSummary> = client.popular()

    override suspend fun detail(comicId: Long): IqiyiComicDetail = client.detail(comicId)
}

/**
 * 爱奇艺漫画的 Source SPI 适配器。
 *
 * 只做现有 Client/Parser/ReadingSource 的模型映射与桥接：
 * - 不重写签名、解析、图片校验/锁定逻辑；
 * - 不新增依赖、不携带 Cookie/账号 token；
 * - 登录/付费/验证码/已购章节仍由站点应用内 WebView 处理。
 *
 * 详情与目录合并：`workDetail` 与 `chapters` 共享一次短缓存/in-flight 合并的
 * 频道内 detail 结果，避免 LoadWorkDetailUseCase 并发调用时重复请求详情+目录。
 */
class IqiyiComicSource(
    private val backend: IqiyiComicSourceBackend = ClientBackend(IqiyiComicClient()),
    private val readerSourceFactory: () -> ComicReaderSource = { IqiyiComicReadingSource() },
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val detailCacheTtlMillis: Long = DETAIL_CACHE_TTL_MILLIS
) : BrowseSource, SearchSource, DetailSource, ChapterSource, PageSource, WebEntrySource {
    private data class CachedDetail(
        val detail: IqiyiComicDetail,
        val expiresAtMillis: Long
    )

    override val metadata = SourceMetadata(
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

    /** 所有详情读取共用一个互斥锁，保证并发 detail/chapters 只触发一次后端请求。 */
    private val detailLoadMutex = Mutex()
    private val detailCache = object : LinkedHashMap<Long, CachedDetail>(16, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<Long, CachedDetail>?
        ): Boolean = size > DETAIL_CACHE_MAX_ENTRIES
    }

    init {
        require(detailCacheTtlMillis > 0L) { "detailCacheTtlMillis 必须大于 0" }
    }

    override val ref = com.dsh.vbz.source.api.SourceRef(SOURCE_ID)

    override val supportedBrowseSections: Set<SourceBrowseSection> =
        setOf(SourceBrowseSection.POPULAR)

    override suspend fun browse(cursor: SourceCursor?): SourcePage<WorkSummary> {
        // 热门接口固定 pageNo=1/pageSize=100；没有下一页，不伪造翻页。
        if (cursor != null) {
            return SourcePage(
                items = emptyList(),
                nextCursor = null,
                note = "热门榜单仅提供第 1 页"
            )
        }
        val items = try {
            backend.popular()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw mapError(e, "热门榜单加载失败，请稍后重试")
        }
        return SourcePage(
            items = items.map { it.toWorkSummary() },
            nextCursor = null
        )
    }

    override suspend fun search(
        query: String,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        val keyword = query.trim()
        if (keyword.isEmpty()) return SourcePage(emptyList(), nextCursor = null)
        val page = parsePageCursor(cursor)
        val result = try {
            backend.search(keyword, page)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw mapError(e, "搜索失败，请稍后重试")
        }
        val items = result.items.map { it.toWorkSummary() }
        // 按 total / 本页数量保守估算下一页；结果为空时不用空页续读造成循环。
        val next = if (items.isNotEmpty() && result.total > page * items.size) {
            SourceCursor((page + 1).toString())
        } else {
            null
        }
        val note = if (items.isEmpty() && result.total > 0) {
            "公开搜索接口未返回可展示的漫画，可尝试其他关键词或在官网搜索。"
        } else {
            null
        }
        return SourcePage(items = items, nextCursor = next, note = note)
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        val comicId = requireComicId(ref)
        val detail = loadDetail(comicId)
        return detail.toWorkDetail(ref)
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> {
        val comicId = requireComicId(ref)
        if (cursor != null) {
            // 目录接口一次返回全量章节；没有更多页，不把第一页重复当成下一页。
            return SourcePage(
                items = emptyList(),
                nextCursor = null,
                note = "章节目录已一次返回完整列表"
            )
        }
        val detail = loadDetail(comicId)
        if (detail.chapters.isEmpty()) {
            throw SourceException(
                message = "章节目录缺少必要字段，可能站点接口已更新。请稍后重试，或在爱奇艺漫画官网页面查看。",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
        val items = detail.chapters.mapIndexed { listIndex, chapter ->
            ChapterSummary(
                ref = ref.chapterRef(chapter.episodeId.toString()),
                title = chapter.title,
                // SPI 约定 index 为 0 基展示序号；站点 episodeOrder 从 1 开始。
                index = if (chapter.order > 0) chapter.order - 1 else listIndex,
                locked = chapter.locked,
                lockReason = if (chapter.locked) {
                    chapter.lockReason?.takeIf { it.isNotBlank() }
                        ?: IqiyiComicErrors.locked(chapter.title)
                } else {
                    null
                }
            )
        }
        return SourcePage(items = items, nextCursor = null)
    }

    override suspend fun readerSource(ref: WorkRef): ComicReaderSource {
        requireComicId(ref)
        // 章节 id=episodeId，由现有 IqiyiComicReadingSource 对齐 ChapterSummary.chapterId；
        // 不重写 md5/图片校验/锁定判断逻辑。
        return readerSourceFactory()
    }

    // ---- WebEntrySource：只生成应用内官方 WebView 的登录/付费/验证码/锁定/兜底入口 ----

    override fun homeEntry(): SourceWebEntry? =
        entryOrNull(IqiyiComicSite.HOME_URL, LABEL_HOME)

    override fun searchEntry(query: String): SourceWebEntry? {
        val keyword = query.trim()
        if (keyword.isEmpty()) return homeEntry()
        return entryOrNull(IqiyiComicSite.searchUrl(keyword), LABEL_SEARCH) ?: homeEntry()
    }

    override fun workEntry(ref: WorkRef): SourceWebEntry? {
        if (ref.sourceId != SOURCE_ID) return homeEntry()
        val comicId = parseOfficialId(ref.remoteId) ?: return homeEntry()
        return entryOrNull(IqiyiComicSite.detailUrl(comicId), LABEL_WORK) ?: homeEntry()
    }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        if (ref.sourceId != SOURCE_ID) return homeEntry()
        val comicId = parseOfficialId(ref.remoteId)
        val episodeId = parseOfficialId(ref.chapterId)
        if (comicId == null) return homeEntry()
        if (episodeId == null) {
            return entryOrNull(IqiyiComicSite.detailUrl(comicId), LABEL_WORK) ?: homeEntry()
        }
        return entryOrNull(
            IqiyiComicSite.readerUrl(comicId, episodeId),
            LABEL_CHAPTER
        ) ?: entryOrNull(IqiyiComicSite.detailUrl(comicId), LABEL_WORK) ?: homeEntry()
    }

    override fun toString(): String = "IqiyiComicSource(id=$SOURCE_ID)"

    private fun parseOfficialId(raw: String): Long? =
        raw.trim().toLongOrNull()?.takeIf { it > 0L }

    private fun entryOrNull(url: String, label: String): SourceWebEntry? {
        val entry = SourceWebEntry(
            url = url,
            allowedHosts = setOf(OFFICIAL_HOST),
            allowHttpHosts = emptySet(),
            label = label
        )
        return entry.takeIf { SourceWebEntryPolicy.validate(it) }
    }

    private suspend fun loadDetail(comicId: Long): IqiyiComicDetail {
        readCachedDetail(comicId)?.let { return it }
        return detailLoadMutex.withLock {
            readCachedDetail(comicId)?.let { return@withLock it }
            val detail = try {
                backend.detail(comicId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw mapError(e, "作品详情加载失败，请稍后重试")
            }
            if (detail.chapters.isEmpty()) {
                throw SourceException(
                    message = "章节目录缺少必要字段，可能站点接口已更新。请稍后重试，或在爱奇艺漫画官网页面查看。",
                    kind = SourceErrorKind.PARSE,
                    sourceId = SOURCE_ID
                )
            }
            writeCachedDetail(comicId, detail)
            detail
        }
    }

    private fun readCachedDetail(comicId: Long): IqiyiComicDetail? = synchronized(detailCache) {
        val entry = detailCache[comicId] ?: return@synchronized null
        if (entry.expiresAtMillis <= nowMillis()) {
            detailCache.remove(comicId)
            null
        } else {
            entry.detail
        }
    }

    private fun writeCachedDetail(comicId: Long, detail: IqiyiComicDetail) {
        synchronized(detailCache) {
            detailCache[comicId] = CachedDetail(
                detail = detail,
                expiresAtMillis = nowMillis() + detailCacheTtlMillis
            )
        }
    }

    private fun requireComicId(ref: WorkRef): Long {
        if (ref.sourceId != SOURCE_ID) {
            throw SourceException(
                message = "作品来源不匹配：${ref.sourceId}",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        val comicId = ref.remoteId.trim().toLongOrNull()
        if (comicId == null || comicId <= 0L) {
            throw SourceException(
                message = "作品 ID 无效，请返回重新选择。",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
        return comicId
    }

    private fun parsePageCursor(cursor: SourceCursor?): Int {
        if (cursor == null) return 1
        val page = cursor.value.trim().toIntOrNull()
        if (page == null || page < 1) {
            throw SourceException(
                message = "搜索页码游标无效",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
        return page
    }

    private fun IqiyiComicSummary.toWorkSummary(): WorkSummary = WorkSummary(
        ref = WorkRef(sourceId = SOURCE_ID, remoteId = comicId.toString()),
        title = title,
        author = author?.trim()?.takeIf { it.isNotEmpty() },
        coverUrl = coverUrl,
        description = description.trim().takeIf { it.isNotEmpty() },
        status = statusLabel.takeIf { it.isNotBlank() },
        tags = tags
    )

    private fun IqiyiComicDetail.toWorkDetail(ref: WorkRef): WorkDetail {
        val extra = LinkedHashMap<String, String>()
        extra["officialUrl"] = officialUrl
        rating?.trim()?.takeIf { it.isNotEmpty() }?.let { extra["rating"] = it }
        latestChapterTitle?.trim()?.takeIf { it.isNotEmpty() }?.let {
            extra["latestChapterTitle"] = it
        }
        return WorkDetail(
            ref = ref,
            title = title,
            author = author.trim().takeIf { it.isNotEmpty() },
            coverUrl = coverUrl,
            description = description,
            status = statusLabel.takeIf { it.isNotBlank() },
            tags = tags,
            chapterCount = chapterCount,
            extra = extra
        )
    }

    private fun mapError(error: Throwable, fallback: String): SourceException {
        if (error is CancellationException) throw error
        if (error is SourceException) {
            if (error.sourceId == SOURCE_ID) return error
            return SourceException(
                message = error.message?.takeIf { it.isNotBlank() } ?: fallback,
                kind = error.kind,
                sourceId = SOURCE_ID,
                cause = error
            )
        }
        if (error is IqiyiComicParseException) {
            return SourceException(
                message = error.message?.takeIf { it.isNotBlank() } ?: fallback,
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID,
                cause = error
            )
        }
        if (error is IqiyiComicLockedException) {
            return SourceException(
                message = error.message?.takeIf { it.isNotBlank() } ?: fallback,
                kind = SourceErrorKind.AUTH_REQUIRED,
                sourceId = SOURCE_ID,
                cause = error
            )
        }
        if (error is IqiyiComicException) {
            val message = error.message?.takeIf { it.isNotBlank() } ?: fallback
            val kind = when {
                message.contains("HTTP 401") || message.contains("HTTP 403") ->
                    SourceErrorKind.AUTH_REQUIRED
                message.contains("HTTP 429") || message.contains("频繁") ->
                    SourceErrorKind.RATE_LIMITED
                message.contains("超时") -> SourceErrorKind.TIMEOUT
                message.contains("网络") || message.contains("无法连接") ||
                    message.contains("连接中断") -> SourceErrorKind.NETWORK
                else -> SourceErrorKind.UNKNOWN
            }
            return SourceException(message = message, kind = kind, sourceId = SOURCE_ID, cause = error)
        }
        return SourceErrorMapper.map(error, sourceId = SOURCE_ID, fallback = fallback)
    }

    companion object {
        const val SOURCE_ID = "iqiyi_comic"
        const val SOURCE_NAME = "爱奇艺漫画"
        const val OFFICIAL_HOST = "iqiyi.com"
        const val DETAIL_CACHE_TTL_MILLIS = 2 * 60 * 1000L
        const val DETAIL_CACHE_MAX_ENTRIES = 8
        private const val LABEL_HOME = "爱奇艺漫画首页"
        private const val LABEL_SEARCH = "爱奇艺漫画搜索"
        private const val LABEL_WORK = "爱奇艺漫画作品"
        private const val LABEL_CHAPTER = "爱奇艺漫画章节"
    }
}
