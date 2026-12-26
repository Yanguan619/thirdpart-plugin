package com.dsh.vbz.plugin.fanqie

import com.dsh.vbz.plugin.fanqie.native.FanqieNativeApi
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
import kotlinx.coroutines.CancellationException

/**
 * 番茄小说的统一来源适配器。
 *
 * 搜索/详情/目录优先走番茄官方匿名 App 接口（设备端公开签名，不携带登录态），
 * 匿名即可返回公开书籍，避免 H5 检索接口的人机滑块；失败时回退匿名 H5 客户端。
 * 正文仍只读取官方公开页面，字体混淆/锁定/付费章节由 WebEntry 转到应用内官方网页；
 * 正文只在内存中交给通用阅读页，不写缓存或书架。
 */
class FanqieSource(
    private val client: FanqieClient = FanqieClient(),
    private val nativeApi: FanqieNativeApi = FanqieNativeApi()
) : SearchSource, DetailSource, ChapterSource, TextContentSource, WebEntrySource {
    override val metadata: SourceMetadata = SourceMetadata(
        id = ID,
        name = "番茄小说",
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
        val keyword = query.trim()
        if (keyword.isNotEmpty()) {
            val offset = cursor?.value ?: "0"
            val native = try {
                nativeApi.search(keyword, NATIVE_SEARCH_TAB, offset)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (native != null) {
                return SourcePage(
                    items = native.items.map { item ->
                        WorkSummary(
                            ref = WorkRef(ID, item.id),
                            title = item.title,
                            mediaKind = MediaKind.TEXT,
                            author = item.author.takeIf { it.isNotBlank() },
                            coverUrl = item.coverUrl,
                            description = item.intro.takeIf { it.isNotBlank() },
                            status = item.status.takeIf { it.isNotBlank() },
                            tags = item.tags
                        )
                    },
                    nextCursor = native.nextOffset?.let(::SourceCursor)
                )
            }
        }
        val results = client.search(query).valueOrThrow("搜索失败，请稍后重试")
        return SourcePage(
            items = results.map { item ->
                WorkSummary(
                    ref = WorkRef(ID, item.id),
                    title = item.title,
                    mediaKind = MediaKind.TEXT,
                    author = item.author.takeIf { it.isNotBlank() },
                    coverUrl = item.coverUrl,
                    description = item.intro.takeIf { it.isNotBlank() },
                    status = item.status.takeIf { it.isNotBlank() },
                    tags = listOfNotNull(
                        item.category.takeIf { it.isNotBlank() },
                        item.lastChapterTitle.takeIf { it.isNotBlank() }
                    )
                )
            }
        )
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        requireSourceRef(ref)
        val native = try {
            nativeApi.detail(ref.remoteId, NATIVE_DETAIL_CHANNEL)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (native != null) {
            return WorkDetail(
                ref = ref,
                title = native.title,
                mediaKind = MediaKind.TEXT,
                author = native.author.takeIf { it.isNotBlank() },
                coverUrl = native.coverUrl,
                description = native.intro,
                status = native.status.takeIf { it.isNotBlank() },
                tags = native.tags
            )
        }
        val detail = client.bookDetail(ref.remoteId).valueOrThrow("作品详情加载失败，请稍后重试")
        return WorkDetail(
            ref = ref,
            title = detail.title,
            mediaKind = MediaKind.TEXT,
            author = detail.author.takeIf { it.isNotBlank() },
            coverUrl = detail.coverUrl,
            description = detail.intro,
            status = detail.status.takeIf { it.isNotBlank() },
            tags = detail.tags + listOfNotNull(detail.category.takeIf { it.isNotBlank() })
        )
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> {
        requireSourceRef(ref)
        val native = try {
            nativeApi.chapters(ref.remoteId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (!native.isNullOrEmpty()) {
            return SourcePage(
                items = native.mapIndexed { index, chapter ->
                    ChapterSummary(
                        ref = ref.chapterRef(chapter.id),
                        title = chapter.title,
                        index = index,
                        locked = chapter.locked,
                        lockReason = chapter.lockReason
                    )
                }
            )
        }
        val volumes = client.chapters(ref.remoteId).valueOrThrow("目录加载失败，请稍后重试")
        var index = 0
        val chapters = volumes.flatMap { volume ->
            volume.chapters.map { chapter ->
                ChapterSummary(
                    ref = ref.chapterRef(chapter.id),
                    title = chapter.title,
                    index = index++,
                    locked = chapter.locked || chapter.paid,
                    lockReason = when {
                        chapter.paid -> "本章需要购买或订阅，请在番茄小说官方页面处理。"
                        chapter.locked -> "本章需要登录或完成站点验证，请在番茄小说官方页面处理。"
                        else -> null
                    }
                )
            }
        }
        return SourcePage(items = chapters)
    }

    override suspend fun content(ref: ChapterRef): SourceTextContent {
        requireSourceRef(ref)
        val content = client.chapterContent(ref.chapterId)
            .valueOrThrow("正文加载失败，请稍后重试")
        if (content.obfuscated) {
            throw SourceException(
                message = "本章包含站点字体混淆，不能在原生阅读器展示；请在番茄小说官方页面阅读。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = ID
            )
        }
        val blocks = content.blocks.map { block ->
            when (block) {
                is FanqieContentBlock.Paragraph -> SourceTextBlock.Paragraph(block.text)
                is FanqieContentBlock.Image -> SourceTextBlock.Image(block.url)
            }
        }
        return SourceTextContent(
            title = content.title,
            blocks = blocks,
            sourceUrl = content.sourceUrl
        )
    }

    override fun homeEntry(): SourceWebEntry = webEntry(FanqieUrls.homeUrl())

    override fun searchEntry(query: String): SourceWebEntry =
        webEntry(FanqieUrls.searchPageUrl(query))

    override fun workEntry(ref: WorkRef): SourceWebEntry? =
        ref.remoteId.takeIf(FanqieUrls::isValidId)?.let {
            webEntry(FanqieUrls.bookPageUrl(it))
        }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? =
        ref.chapterId.takeIf(FanqieUrls::isValidId)?.let {
            webEntry(FanqieUrls.readerUrl(it))
        }

    private fun requireSourceRef(ref: WorkRef) {
        require(ref.sourceId == ID) { "作品不属于 $ID" }
    }

    private fun requireSourceRef(ref: ChapterRef) {
        require(ref.sourceId == ID) { "章节不属于 $ID" }
    }

    private fun webEntry(url: String): SourceWebEntry = SourceWebEntry(
        url = url,
        allowedHosts = setOf(HOST),
        label = "番茄小说官方页面"
    )

    private fun <T> FanqieFetchResult<T>.valueOrThrow(fallback: String): T = when (this) {
        is FanqieFetchResult.Success -> data
        is FanqieFetchResult.Failure -> throw SourceException(
            message = message.takeIf { it.isNotBlank() } ?: fallback,
            kind = when (reason) {
                FanqieFailureReason.NETWORK_ERROR -> SourceErrorKind.NETWORK
                FanqieFailureReason.RATE_LIMITED -> SourceErrorKind.RATE_LIMITED
                FanqieFailureReason.LOGIN_REQUIRED,
                FanqieFailureReason.CAPTCHA_REQUIRED,
                FanqieFailureReason.PAYWALL -> SourceErrorKind.AUTH_REQUIRED
                FanqieFailureReason.PARSE_ERROR,
                FanqieFailureReason.CONTENT_OBFUSCATED -> SourceErrorKind.PARSE
                FanqieFailureReason.ACCESS_BLOCKED -> SourceErrorKind.UNSUPPORTED
                FanqieFailureReason.SERVER_ERROR -> SourceErrorKind.UNKNOWN
            },
            sourceId = ID
        )
    }

    companion object {
        const val ID = "fanqie"
        private const val HOST = "fanqienovel.com"
        // 官方 App 搜索 tab_type=3 为书籍；详情走 legacy 书籍接口（非 audio/短剧分支）。
        private const val NATIVE_SEARCH_TAB = "3"
        private const val NATIVE_DETAIL_CHANNEL = "novel"
    }
}
