package com.dsh.vbz.plugin.shuqi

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

/** 书旗小说的统一来源适配器，只读取匿名公开免费章节。 */
class ShuqiSource(
    private val client: ShuqiClient = ShuqiClient()
) : SearchSource, DetailSource, ChapterSource, TextContentSource, WebEntrySource {
    override val metadata: SourceMetadata = SourceMetadata(
        id = ID,
        name = "书旗小说",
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
        val results = client.search(query).valueOrThrow("搜索失败，请稍后重试")
        return SourcePage(
            items = results.map { item ->
                WorkSummary(
                    ref = WorkRef(ID, item.id.toString()),
                    title = item.title,
                    mediaKind = MediaKind.TEXT,
                    author = item.author.takeIf { it.isNotBlank() },
                    coverUrl = item.coverUrl,
                    description = item.description.takeIf { it.isNotBlank() },
                    status = item.status.takeIf { it.isNotBlank() },
                    tags = listOfNotNull(item.category.takeIf { it.isNotBlank() })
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
            tags = detail.tags + listOfNotNull(detail.category.takeIf { it.isNotBlank() }),
            chapterCount = detail.chapterCount.takeIf { it > 0 }
        )
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> {
        val bookId = requireBookId(ref)
        val catalog = client.chapters(bookId).valueOrThrow("目录加载失败，请稍后重试")
        var index = 0
        val chapters = catalog.volumes.flatMap { volume ->
            volume.chapters.map { chapter ->
                ChapterSummary(
                    ref = ref.chapterRef(chapter.id.toString()),
                    title = chapter.title,
                    index = index++,
                    locked = chapter.locked,
                    lockReason = if (chapter.locked) {
                        "本章需要登录、购买或会员权限，请在书旗官方页面阅读。"
                    } else {
                        null
                    }
                )
            }
        }
        return SourcePage(items = chapters)
    }

    override suspend fun content(ref: ChapterRef): SourceTextContent {
        val bookId = requireBookId(ref.workRef)
        val chapterId = ref.chapterId.toLongOrNull()
            ?: throw SourceException(
                message = "章节编号无效。",
                kind = SourceErrorKind.PARSE,
                sourceId = ID
            )
        val catalog = client.chapters(bookId).valueOrThrow("目录加载失败，请稍后重试")
        val chapter = catalog.volumes
            .asSequence()
            .flatMap { it.chapters.asSequence() }
            .firstOrNull { it.id == chapterId }
            ?: throw SourceException(
                message = "未在官方目录中找到本章。",
                kind = SourceErrorKind.NOT_FOUND,
                sourceId = ID
            )
        if (chapter.locked) {
            throw SourceException(
                message = "本章需要登录、购买或会员权限，请在书旗官方页面阅读。",
                kind = SourceErrorKind.AUTH_REQUIRED,
                sourceId = ID
            )
        }
        val content = client.chapterContent(bookId, chapter)
            .valueOrThrow("正文加载失败，请稍后重试")
        return SourceTextContent(
            title = content.title,
            blocks = content.paragraphs.map(SourceTextBlock::Paragraph),
            sourceUrl = content.sourceUrl
        )
    }

    override fun homeEntry(): SourceWebEntry = webEntry(ShuqiUrls.homeUrl())

    override fun searchEntry(query: String): SourceWebEntry =
        webEntry(ShuqiUrls.searchPageUrl(query))

    override fun workEntry(ref: WorkRef): SourceWebEntry? =
        ref.remoteId.toLongOrNull()?.let { webEntry(ShuqiUrls.coverPageUrl(it)) }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        val bookId = ref.remoteId.toLongOrNull() ?: return null
        val chapterId = ref.chapterId.toLongOrNull()
        return webEntry(ShuqiUrls.readerPageUrl(bookId, chapterId))
    }

    private fun requireBookId(ref: WorkRef): Long {
        require(ref.sourceId == ID) { "作品不属于 $ID" }
        return ref.remoteId.toLongOrNull()
            ?: throw SourceException(
                message = "作品编号无效。",
                kind = SourceErrorKind.PARSE,
                sourceId = ID
            )
    }

    private fun webEntry(url: String): SourceWebEntry =
        ShuqiUrls.webEntry(url) ?: SourceWebEntry(
            url = ShuqiUrls.homeUrl(),
            allowedHosts = setOf(HOST),
            label = "书旗小说官方页面"
        )

    private fun <T> ShuqiFetchResult<T>.valueOrThrow(fallback: String): T = when (this) {
        is ShuqiFetchResult.Success -> data
        is ShuqiFetchResult.Failure -> throw SourceException(
            message = message.takeIf { it.isNotBlank() } ?: fallback,
            kind = when (reason) {
                ShuqiFailureReason.NETWORK_ERROR -> SourceErrorKind.NETWORK
                ShuqiFailureReason.RATE_LIMITED -> SourceErrorKind.RATE_LIMITED
                ShuqiFailureReason.LOGIN_REQUIRED,
                ShuqiFailureReason.LOCKED -> SourceErrorKind.AUTH_REQUIRED
                ShuqiFailureReason.PARSE_ERROR -> SourceErrorKind.PARSE
                ShuqiFailureReason.ACCESS_BLOCKED -> SourceErrorKind.UNSUPPORTED
                ShuqiFailureReason.SERVER_ERROR -> SourceErrorKind.UNKNOWN
            },
            sourceId = ID
        )
    }

    companion object {
        const val ID = "shuqi"
        private const val HOST = "shuqi.com"
    }
}
