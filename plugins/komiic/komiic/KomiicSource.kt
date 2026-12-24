package com.dsh.vbz.plugin.komiic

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
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

private val defaultKomiicClient: KomiicClient by lazy { KomiicClient() }

class KomiicSource(
    private val client: KomiicClient = defaultKomiicClient,
    private val readerSourceFactory: (String) -> ComicReaderSource = { workId ->
        KomiicReaderSource(remote = client, workId = workId)
    },
    private val pageSize: Int = PAGE_SIZE
) : BrowseSource, SearchSource, DetailSource, ChapterSource, PageSource, WebEntrySource {
    init {
        require(pageSize in 1..MAX_PAGE_SIZE) { "Komiic 每页数量无效" }
    }

    override val metadata: SourceMetadata = SourceMetadata(
        id = KomiicSite.SOURCE_ID,
        name = KomiicSite.SOURCE_NAME,
        capabilities = setOf(
            SourceCapability.BROWSE,
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PAGES
        )
    )

    override val supportedBrowseSections: Set<SourceBrowseSection> =
        setOf(SourceBrowseSection.LATEST)

    override suspend fun browse(cursor: SourceCursor?): SourcePage<WorkSummary> =
        browse(SourceBrowseSection.LATEST, cursor)

    override suspend fun browse(
        section: SourceBrowseSection,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        if (section != SourceBrowseSection.LATEST) {
            throw SourceException(
                message = "Komiic 仅提供官方最近更新列表。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = KomiicSite.SOURCE_ID
            )
        }
        val offset = parseOffset(cursor)
        return try {
            val result = client.browse(offset, pageSize)
            val visible = result.items.filterNot { it.isRestrictedContent() }
            SourcePage(
                items = visible.map(::toSummary),
                nextCursor = if (result.hasNext && offset + pageSize <= MAX_OFFSET) {
                    SourceCursor((offset + pageSize).toString())
                } else {
                    null
                },
                note = if (visible.size != result.items.size) {
                    "仅显示 Komiic 常规站点内容，受限站点内容请在官方页面查看。"
                } else {
                    null
                }
            )
        } catch (e: Throwable) {
            throw mapError(e, "Komiic 最近更新加载失败")
        }
    }

    override suspend fun search(
        query: String,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        if (cursor != null) {
            throw SourceException(
                message = "Komiic 官方搜索最多返回 100 条结果，不支持翻页。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = KomiicSite.SOURCE_ID
            )
        }
        val keyword = KomiicSite.normalizeQuery(query)
        if (keyword.isEmpty()) {
            throw SourceException(
                message = "请输入作品名或关键词。",
                kind = SourceErrorKind.UNKNOWN,
                sourceId = KomiicSite.SOURCE_ID
            )
        }
        return try {
            val works = client.search(keyword)
            val visible = works.filterNot { it.isRestrictedContent() }
            SourcePage(
                items = visible.map(::toSummary),
                note = "官方搜索一次最多返回 100 条结果，不提供翻页。"
            )
        } catch (e: Throwable) {
            throw mapError(e, "Komiic 搜索失败")
        }
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        val workId = requireWorkId(ref)
        return try {
            val detail = client.detail(workId)
            if (detail.isRestrictedContent()) {
                throw KomiicException(
                    message = "该作品属于 Komiic 受限站点，请在官方页面查看。",
                    kind = KomiicFailureKind.BLOCKED
                )
            }
            WorkDetail(
                ref = WorkRef(KomiicSite.SOURCE_ID, detail.id),
                title = detail.title,
                author = detail.authors.joinToString(" / ").takeIf { it.isNotBlank() },
                coverUrl = detail.coverUrl,
                description = detail.description,
                status = statusLabel(detail.status),
                tags = detail.categories,
                chapterCount = null,
                extra = buildMap {
                    detail.year?.let { put("year", it.toString()) }
                    put("contentType", detail.contentType)
                },
                coverHeaders = if (detail.coverUrl == null) emptyMap() else KomiicSite.COVER_HEADERS
            )
        } catch (e: Throwable) {
            throw mapError(e, "Komiic 作品详情加载失败")
        }
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> {
        if (cursor != null) {
            throw SourceException(
                message = "Komiic 章节目录一次返回完整目录，不支持翻页。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = KomiicSite.SOURCE_ID
            )
        }
        val workId = requireWorkId(ref)
        return try {
            val chapters = client.chapters(workId)
            SourcePage(
                items = chapters.mapIndexed { index, chapter ->
                    ChapterSummary(
                        ref = ChapterRef(
                            sourceId = KomiicSite.SOURCE_ID,
                            remoteId = workId,
                            chapterId = chapter.id
                        ),
                        title = chapterTitle(chapter),
                        index = index,
                        locked = false,
                        publishedAt = chapter.publishedAt
                    )
                },
                note = "目录同时包含单话与合订卷；匿名图片读取受 Komiic 每日额度限制，受限时请在官方页面读取。"
            )
        } catch (e: Throwable) {
            throw mapError(e, "Komiic 章节目录加载失败")
        }
    }

    override suspend fun readerSource(ref: WorkRef): ComicReaderSource =
        readerSourceFactory(requireWorkId(ref))

    override fun homeEntry(): SourceWebEntry? =
        KomiicSite.webEntry(KomiicSite.HOME_URL)

    override fun searchEntry(query: String): SourceWebEntry? =
        KomiicSite.webEntry(KomiicSite.searchUrl(query))

    override fun workEntry(ref: WorkRef): SourceWebEntry? {
        val workId = KomiicSite.normalizeWorkId(ref.remoteId) ?: return null
        return KomiicSite.webEntry(KomiicSite.workUrl(workId))
    }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        val workId = KomiicSite.normalizeWorkId(ref.remoteId) ?: return null
        val chapterId = KomiicSite.normalizeChapterId(ref.chapterId) ?: return null
        return KomiicSite.webEntry(KomiicSite.chapterUrl(workId, chapterId))
    }

    private fun toSummary(work: KomiicWork): WorkSummary = WorkSummary(
        ref = WorkRef(KomiicSite.SOURCE_ID, work.id),
        title = work.title,
        author = work.authors.joinToString(" / ").takeIf { it.isNotBlank() },
        coverUrl = work.coverUrl,
        status = statusLabel(work.status),
        tags = work.categories,
        coverHeaders = if (work.coverUrl == null) emptyMap() else KomiicSite.COVER_HEADERS
    )

    private fun chapterTitle(chapter: KomiicChapter): String =
        if (chapter.type == "book") {
            "第 ${chapter.serial} 卷 · ${chapter.size} 页"
        } else {
            "第 ${chapter.serial} 话 · ${chapter.size} 页"
        }

    private fun statusLabel(status: String?): String? = when (status?.uppercase()) {
        "ONGOING" -> "连载中"
        "END" -> "已完结"
        "SHORT" -> "短篇"
        null, "" -> null
        else -> status
    }

    private fun KomiicWork.isRestrictedContent(): Boolean =
        contentType.equals("H_MANGA", ignoreCase = true)

    private fun requireWorkId(ref: WorkRef): String {
        if (ref.sourceId != KomiicSite.SOURCE_ID) {
            throw SourceException(
                message = "作品不属于 Komiic。",
                kind = SourceErrorKind.PARSE,
                sourceId = KomiicSite.SOURCE_ID
            )
        }
        return KomiicSite.normalizeWorkId(ref.remoteId)
            ?: throw SourceException(
                message = "Komiic 作品编号无效。",
                kind = SourceErrorKind.PARSE,
                sourceId = KomiicSite.SOURCE_ID
            )
    }

    private fun parseOffset(cursor: SourceCursor?): Int {
        if (cursor == null) return 0
        val offset = cursor.value.trim().toIntOrNull()
        if (offset == null || offset !in 0..MAX_OFFSET) {
            throw SourceException(
                message = "Komiic 翻页位置无效，请重新加载。",
                kind = SourceErrorKind.PARSE,
                sourceId = KomiicSite.SOURCE_ID
            )
        }
        return offset
    }

    private fun mapError(error: Throwable, fallback: String): SourceException {
        if (error is CancellationException && error !is TimeoutCancellationException) throw error
        if (error is SourceException) {
            return if (error.sourceId == KomiicSite.SOURCE_ID) error else SourceException(
                message = error.message ?: fallback,
                kind = error.kind,
                sourceId = KomiicSite.SOURCE_ID,
                cause = error
            )
        }
        if (error is KomiicException) {
            val kind = when (error.kind) {
                KomiicFailureKind.AUTH_REQUIRED,
                KomiicFailureKind.BLOCKED -> SourceErrorKind.AUTH_REQUIRED
                KomiicFailureKind.QUOTA,
                KomiicFailureKind.RATE_LIMIT -> SourceErrorKind.RATE_LIMITED
                KomiicFailureKind.NOT_FOUND -> SourceErrorKind.NOT_FOUND
                KomiicFailureKind.PARSE -> SourceErrorKind.PARSE
                KomiicFailureKind.NETWORK -> SourceErrorKind.NETWORK
                KomiicFailureKind.UNKNOWN -> SourceErrorKind.UNKNOWN
            }
            return SourceException(
                message = error.message?.ifBlank { fallback } ?: fallback,
                kind = kind,
                sourceId = KomiicSite.SOURCE_ID,
                cause = error
            )
        }
        if (error is TimeoutCancellationException || error is SocketTimeoutException) {
            return SourceTimeoutException(sourceId = KomiicSite.SOURCE_ID, cause = error)
        }
        val kind = when (error) {
            is UnknownHostException, is ConnectException, is IOException -> SourceErrorKind.NETWORK
            else -> SourceErrorKind.UNKNOWN
        }
        return SourceException(
            message = SourceErrorMapper.message(error, fallback),
            kind = kind,
            sourceId = KomiicSite.SOURCE_ID,
            cause = error
        )
    }

    companion object {
        const val PAGE_SIZE = 20
        const val MAX_PAGE_SIZE = 100
        const val MAX_OFFSET = 10_000
    }
}
