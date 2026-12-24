package com.dsh.vbz.plugin.rawkuma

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

private val defaultRawkumaClient: RawkumaClient by lazy { RawkumaClient() }

class RawkumaSource(
    private val client: RawkumaClient = defaultRawkumaClient,
    private val readerSourceFactory: (String) -> ComicReaderSource = { slug ->
        RawkumaReaderSource(remote = client, slug = slug)
    },
    private val clock: () -> Long = System::currentTimeMillis,
    private val detailCacheTtlMillis: Long = DETAIL_CACHE_TTL_MILLIS
) : BrowseSource, SearchSource, DetailSource, ChapterSource, PageSource, WebEntrySource {
    override val metadata: SourceMetadata = SourceMetadata(
        id = RawkumaSite.SOURCE_ID,
        name = RawkumaSite.SOURCE_NAME,
        capabilities = setOf(
            SourceCapability.BROWSE,
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PAGES
        )
    )

    private data class CachedDetail(
        val detail: RawkumaDetail,
        val loadedAtMillis: Long
    )

    private val detailLock = Mutex()
    private val detailCache = object : LinkedHashMap<String, CachedDetail>(8, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, CachedDetail>?
        ): Boolean = size > MAX_DETAIL_CACHE_ENTRIES
    }

    override val supportedBrowseSections: Set<SourceBrowseSection> =
        setOf(SourceBrowseSection.POPULAR)

    override suspend fun browse(cursor: SourceCursor?): SourcePage<WorkSummary> {
        val page = parsePage(cursor)
        return try {
            val result = client.browse(page)
            SourcePage(
                items = result.items.map(::toSummary),
                nextCursor = nextCursor(page, result.hasNextPage)
            )
        } catch (e: Throwable) {
            throw mapError(e, "Rawkuma 浏览目录加载失败")
        }
    }

    override suspend fun search(
        query: String,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        val keyword = RawkumaSite.normalizeQuery(query)
        if (keyword.isBlank()) {
            throw SourceException(
                message = "请输入作品名或关键词",
                kind = SourceErrorKind.UNKNOWN,
                sourceId = RawkumaSite.SOURCE_ID
            )
        }
        val page = parsePage(cursor)
        return try {
            val result = client.search(keyword, page)
            SourcePage(
                items = result.items.map(::toSummary),
                nextCursor = nextCursor(page, result.hasNextPage)
            )
        } catch (e: Throwable) {
            throw mapError(e, "Rawkuma 搜索失败")
        }
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        val slug = requireSlug(ref)
        val detail = try {
            loadDetail(slug)
        } catch (e: Throwable) {
            throw mapError(e, "Rawkuma 作品详情加载失败")
        }
        return WorkDetail(
            ref = WorkRef(RawkumaSite.SOURCE_ID, detail.slug),
            title = detail.title,
            author = detail.author,
            coverUrl = detail.coverUrl,
            description = detail.description,
            status = detail.status,
            tags = detail.tags,
            chapterCount = detail.chapters.size,
            coverHeaders = RawkumaSite.COVER_HEADERS
        )
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> {
        if (cursor != null) {
            throw SourceException(
                message = "Rawkuma 章节列表一次返回完整目录，不支持翻页",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = RawkumaSite.SOURCE_ID
            )
        }
        val slug = requireSlug(ref)
        val detail = try {
            loadDetail(slug)
        } catch (e: Throwable) {
            throw mapError(e, "Rawkuma 章节目录加载失败")
        }
        return SourcePage(
            items = detail.chapters.mapIndexed { index, chapter ->
                ChapterSummary(
                    ref = ChapterRef(
                        sourceId = RawkumaSite.SOURCE_ID,
                        remoteId = detail.slug,
                        chapterId = chapter.id
                    ),
                    title = chapter.title,
                    index = index,
                    locked = chapter.locked,
                    lockReason = chapter.lockReason,
                    publishedAt = chapter.publishedAt
                )
            }
        )
    }

    override suspend fun readerSource(ref: WorkRef): ComicReaderSource {
        val slug = requireSlug(ref)
        return readerSourceFactory(slug)
    }

    override fun homeEntry(): SourceWebEntry? = RawkumaSite.webEntry(RawkumaSite.HOME_URL)

    override fun searchEntry(query: String): SourceWebEntry? =
        RawkumaSite.webEntry(RawkumaSite.librarySearchUrl(RawkumaSite.normalizeQuery(query)))

    override fun workEntry(ref: WorkRef): SourceWebEntry? {
        val slug = RawkumaSite.normalizeSlug(ref.remoteId) ?: return null
        return RawkumaSite.webEntry(RawkumaSite.detailUrl(slug))
    }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        val slug = RawkumaSite.normalizeSlug(ref.remoteId) ?: return null
        val chapterId = RawkumaSite.normalizeChapterId(ref.chapterId) ?: return null
        return RawkumaSite.webEntry(RawkumaSite.chapterUrl(slug, chapterId))
    }

    private suspend fun loadDetail(slug: String): RawkumaDetail {
        val now = clock()
        synchronized(detailCache) {
            detailCache[slug]?.takeIf { now - it.loadedAtMillis in 0..detailCacheTtlMillis }?.let {
                return it.detail
            }
        }
        return detailLock.withLock {
            val refreshedNow = clock()
            synchronized(detailCache) {
                detailCache[slug]?.takeIf {
                    refreshedNow - it.loadedAtMillis in 0..detailCacheTtlMillis
                }?.let {
                    return@withLock it.detail
                }
            }
            val loaded = client.detail(slug)
            synchronized(detailCache) {
                detailCache[slug] = CachedDetail(loaded, refreshedNow)
            }
            loaded
        }
    }

    private fun toSummary(work: RawkumaWork): WorkSummary = WorkSummary(
        ref = WorkRef(RawkumaSite.SOURCE_ID, work.slug),
        title = work.title,
        author = null,
        coverUrl = work.coverUrl,
        description = work.description.takeIf { it.isNotBlank() },
        status = work.status,
        tags = emptyList(),
        coverHeaders = if (work.coverUrl == null) emptyMap() else RawkumaSite.COVER_HEADERS
    )

    private fun requireSlug(ref: WorkRef): String {
        if (ref.sourceId != RawkumaSite.SOURCE_ID) {
            throw SourceException(
                message = "作品不属于 Rawkuma",
                kind = SourceErrorKind.PARSE,
                sourceId = RawkumaSite.SOURCE_ID
            )
        }
        return RawkumaSite.normalizeSlug(ref.remoteId)
            ?: throw SourceException(
                message = "Rawkuma 作品编号无效",
                kind = SourceErrorKind.PARSE,
                sourceId = RawkumaSite.SOURCE_ID
            )
    }

    private fun parsePage(cursor: SourceCursor?): Int {
        if (cursor == null) return 1
        val page = cursor.value.trim().toIntOrNull()
        if (page == null || page !in 1..MAX_PAGE) {
            throw SourceException(
                message = "Rawkuma 页码无效，请重新搜索",
                kind = SourceErrorKind.PARSE,
                sourceId = RawkumaSite.SOURCE_ID
            )
        }
        return page
    }

    private fun nextCursor(page: Int, hasNext: Boolean): SourceCursor? =
        if (hasNext && page < MAX_PAGE) SourceCursor((page + 1).toString()) else null

    private fun mapError(error: Throwable, fallback: String): SourceException {
        if (error is CancellationException && error !is TimeoutCancellationException) throw error
        if (error is SourceException) {
            return if (error.sourceId == RawkumaSite.SOURCE_ID) error else SourceException(
                message = error.message ?: fallback,
                kind = error.kind,
                sourceId = RawkumaSite.SOURCE_ID,
                cause = error
            )
        }
        if (error is RawkumaException) {
            val kind = when (error.httpStatus) {
                401, 403 -> SourceErrorKind.AUTH_REQUIRED
                404, 410 -> SourceErrorKind.NOT_FOUND
                429 -> SourceErrorKind.RATE_LIMITED
                else -> if (error.message?.contains("解析") == true ||
                    error.message?.contains("格式") == true ||
                    error.message?.contains("编号") == true
                ) SourceErrorKind.PARSE else SourceErrorKind.UNKNOWN
            }
            return SourceException(
                message = error.message?.ifBlank { fallback } ?: fallback,
                kind = kind,
                sourceId = RawkumaSite.SOURCE_ID,
                cause = error
            )
        }
        if (error is TimeoutCancellationException || error is SocketTimeoutException) {
            return SourceTimeoutException(sourceId = RawkumaSite.SOURCE_ID, cause = error)
        }
        val mappedKind = when (error) {
            is UnknownHostException, is ConnectException, is IOException -> SourceErrorKind.NETWORK
            else -> SourceErrorKind.UNKNOWN
        }
        return SourceException(
            message = SourceErrorMapper.message(error, fallback),
            kind = mappedKind,
            sourceId = RawkumaSite.SOURCE_ID,
            cause = error
        )
    }

    companion object {
        const val MAX_PAGE = 10_000
        const val DETAIL_CACHE_TTL_MILLIS = 60_000L
        const val MAX_DETAIL_CACHE_ENTRIES = 8
    }
}
