package com.dsh.vbz.plugin

import com.dsh.vbz.source.api.ChapterRef
import com.dsh.vbz.source.api.ChapterSource
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.DetailSource
import com.dsh.vbz.source.api.MediaKind
import com.dsh.vbz.source.api.SearchSource
import com.dsh.vbz.source.api.SourceCapability
import com.dsh.vbz.source.api.SourceCursor
import com.dsh.vbz.source.api.SourceErrorKind
import com.dsh.vbz.source.api.SourceException
import com.dsh.vbz.source.api.SourceMetadata
import com.dsh.vbz.source.api.SourcePage
import com.dsh.vbz.source.api.SourceRef
import com.dsh.vbz.source.api.SourceTextBlock
import com.dsh.vbz.source.api.SourceTextContent
import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.TextContentSource
import com.dsh.vbz.source.api.WebEntrySource
import com.dsh.vbz.source.api.WorkDetail
import com.dsh.vbz.source.api.WorkRef
import com.dsh.vbz.source.api.WorkSummary

/** 轻小说文库的统一来源适配器，只读取公开网页且不携带登录态。 */
class Wenku8Source(
    private val client: Wenku8Client = Wenku8Client()
) : SearchSource, DetailSource, ChapterSource, TextContentSource, WebEntrySource {
    override val metadata: SourceMetadata = SourceMetadata(
        id = ID,
        name = "轻小说文库",
        capabilities = setOf(
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.TEXT_CONTENT
        ),
        mediaKinds = setOf(MediaKind.TEXT)
    )

    override val ref: SourceRef = SourceRef(ID)

    override suspend fun search(
        query: String,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        val results = client.search(query, Wenku8SearchType.TITLE)
            .valueOrThrow("搜索失败，请稍后重试")
        return SourcePage(
            items = results.map { item ->
                WorkSummary(
                    ref = WorkRef(ID, item.id.toString()),
                    title = item.title,
                    mediaKind = MediaKind.TEXT,
                    coverUrl = item.coverUrl
                )
            }
        )
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        val bookId = requireBookId(ref)
        val detail = client.bookDetail(bookId).valueOrThrow("作品详情加载失败，请稍后重试")
        return WorkDetail(
            ref = ref,
            title = detail.title,
            mediaKind = MediaKind.TEXT,
            author = detail.author.takeIf { it.isNotBlank() },
            coverUrl = detail.coverUrl,
            description = detail.intro,
            status = detail.status.takeIf { it.isNotBlank() },
            tags = listOfNotNull(detail.category.takeIf { it.isNotBlank() })
        )
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> {
        val bookId = requireBookId(ref)
        val detail = client.bookDetail(bookId).valueOrThrow("作品详情加载失败，请稍后重试")
        val groupId = detail.groupId
            ?: throw SourceException(
                message = "官网详情没有提供目录分组，暂时无法读取目录。",
                kind = SourceErrorKind.PARSE,
                sourceId = ID
            )
        val volumes = client.chapters(bookId, groupId).valueOrThrow("目录加载失败，请稍后重试")
        var index = 0
        val chapters = volumes.flatMap { volume ->
            volume.chapters.map { chapter ->
                ChapterSummary(
                    ref = ref.chapterRef(chapter.url),
                    title = chapter.title,
                    index = index++
                )
            }
        }
        return SourcePage(items = chapters)
    }

    override suspend fun content(ref: ChapterRef): SourceTextContent {
        if (ref.sourceId != ID) error("章节不属于 $ID")
        val content = client.chapterContent(ref.chapterId)
            .valueOrThrow("正文加载失败，请稍后重试")
        return SourceTextContent(
            title = content.title,
            blocks = content.paragraphs.map(SourceTextBlock::Paragraph),
            sourceUrl = content.sourceUrl
        )
    }

    override fun homeEntry(): SourceWebEntry = webEntry(Wenku8Urls.homeUrl())

    override fun searchEntry(query: String): SourceWebEntry =
        webEntry(Wenku8Urls.searchUrl(Wenku8SearchType.TITLE, query))

    override fun workEntry(ref: WorkRef): SourceWebEntry? =
        ref.remoteId.toIntOrNull()?.let { webEntry(Wenku8Urls.bookUrl(it)) }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        val url = ref.chapterId.trim()
        if (!url.startsWith("https://", ignoreCase = true)) return null
        return webEntry(url)
    }

    private fun requireBookId(ref: WorkRef): Int {
        require(ref.sourceId == ID) { "作品不属于 $ID" }
        return ref.remoteId.toIntOrNull()
            ?: throw SourceException(
                message = "作品编号无效。",
                kind = SourceErrorKind.PARSE,
                sourceId = ID
            )
    }

    private fun webEntry(url: String): SourceWebEntry = SourceWebEntry(
        url = url,
        allowedHosts = ALLOWED_HOSTS,
        label = "轻小说文库官方页面"
    )

    private fun <T> Wenku8FetchResult<T>.valueOrThrow(fallback: String): T = when (this) {
        is Wenku8FetchResult.Success -> data
        is Wenku8FetchResult.Failure -> throw SourceException(
            message = message.takeIf { it.isNotBlank() } ?: fallback,
            kind = when (reason) {
                Wenku8FailureReason.NETWORK_ERROR -> SourceErrorKind.NETWORK
                Wenku8FailureReason.RATE_LIMITED -> SourceErrorKind.RATE_LIMITED
                Wenku8FailureReason.LOGIN_REQUIRED -> SourceErrorKind.AUTH_REQUIRED
                Wenku8FailureReason.PARSE_ERROR -> SourceErrorKind.PARSE
                Wenku8FailureReason.ACCESS_BLOCKED -> SourceErrorKind.UNSUPPORTED
                Wenku8FailureReason.SERVER_ERROR -> SourceErrorKind.UNKNOWN
            },
            sourceId = ID
        )
    }

    companion object {
        const val ID = "wenku8"
        private val ALLOWED_HOSTS = setOf("wenku8.net", "wenku8.com")
    }
}
