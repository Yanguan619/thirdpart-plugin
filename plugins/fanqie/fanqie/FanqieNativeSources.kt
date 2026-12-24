package com.dsh.vbz.plugin.fanqie

import com.dsh.vbz.plugin.comic.ComicPage
import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.comic.ComicReaderSource
import com.dsh.vbz.plugin.fanqie.native.FanqieAudioStream
import com.dsh.vbz.plugin.fanqie.native.FanqieMediaProtectedException
import com.dsh.vbz.plugin.fanqie.native.FanqieCenc
import com.dsh.vbz.plugin.fanqie.native.FanqieMediaProxy
import com.dsh.vbz.plugin.fanqie.native.FanqieNativeApi
import com.dsh.vbz.plugin.fanqie.native.FanqieNativeException
import com.dsh.vbz.plugin.fanqie.protocol.FanqieCrypto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.dsh.vbz.source.api.ChapterRef
import com.dsh.vbz.source.api.CategorySource
import com.dsh.vbz.source.api.ChapterSource
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.DetailSource
import com.dsh.vbz.source.api.MediaKind
import com.dsh.vbz.source.api.PageSource
import com.dsh.vbz.source.api.PlaybackKind
import com.dsh.vbz.source.api.PlaybackSource
import com.dsh.vbz.source.api.SearchSource
import com.dsh.vbz.source.api.SourceCapability
import com.dsh.vbz.source.api.SourceCategory
import com.dsh.vbz.source.api.SourceCursor
import com.dsh.vbz.source.api.SourceErrorKind
import com.dsh.vbz.source.api.SourceException
import com.dsh.vbz.source.api.SourceMetadata
import com.dsh.vbz.source.api.SourcePage
import com.dsh.vbz.source.api.SourcePlayback
import com.dsh.vbz.source.api.SourceRef
import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.WebEntrySource
import com.dsh.vbz.source.api.WorkDetail
import com.dsh.vbz.source.api.WorkRef
import com.dsh.vbz.source.api.WorkSummary
import kotlinx.coroutines.CancellationException

internal const val FANQIE_IMAGE_KEY_HEADER = "X-Fanqie-Image-Key"

private fun FanqieNativeException.toSource(id: String, fallback: String): SourceException =
    SourceException(message = message?.takeIf { it.isNotBlank() } ?: fallback, kind = SourceErrorKind.NETWORK, sourceId = id)

private suspend fun <T> fanqieComicReaderCall(
    fallback: String,
    block: suspend () -> T
): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: ComicReaderException) {
    throw e
} catch (e: FanqieMediaProtectedException) {
    throw ComicReaderException(e.message?.takeIf { it.isNotBlank() } ?: fallback, e)
} catch (e: FanqieNativeException) {
    throw ComicReaderException(e.message?.takeIf { it.isNotBlank() } ?: fallback, e)
} catch (e: Exception) {
    throw ComicReaderException(e.message?.takeIf { it.isNotBlank() } ?: fallback, e)
}

private suspend fun <T> fanqieChannelCall(
    sourceId: String,
    fallback: String,
    block: suspend () -> T
): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (e: SourceException) {
    throw e
} catch (e: FanqieMediaProtectedException) {
    throw SourceException(
        message = e.message ?: fallback,
        kind = SourceErrorKind.UNSUPPORTED,
        sourceId = sourceId,
        cause = e
    )
} catch (e: FanqieNativeException) {
    throw e.toSource(sourceId, fallback)
} catch (e: Exception) {
    throw SourceException(
        message = e.message?.takeIf { it.isNotBlank() } ?: fallback,
        kind = SourceErrorKind.NETWORK,
        sourceId = sourceId,
        cause = e
    )
}

/** 四个频道共用的搜索/详情/目录/官方网页入口逻辑。 */
abstract class FanqieNativeChannelBase(
    protected val channel: FanqieChannel,
    protected val api: FanqieNativeApi
) : SearchSource, CategorySource, DetailSource, ChapterSource, WebEntrySource {
    protected abstract val mediaKind: MediaKind

    protected open val searchTabType: String = when (channel) {
        FanqieChannel.AUDIO -> "2"
        FanqieChannel.COMIC -> "8"
        FanqieChannel.SHORT_DRAMA -> "11"
        FanqieChannel.MOTION_COMIC -> "11"
    }

    private val categoryTab: String = when (channel) {
        FanqieChannel.AUDIO -> "3"
        FanqieChannel.COMIC -> "5"
        FanqieChannel.SHORT_DRAMA -> "6"
        FanqieChannel.MOTION_COMIC -> "6"
    }

    override suspend fun categories(): List<SourceCategory> =
        fanqieChannelCall(metadata.id, "分类加载失败，请稍后重试") {
            api.categories(categoryTab).map { category ->
                SourceCategory(category.id, category.name, category.group)
            }
        }

    override suspend fun browseCategory(
        category: SourceCategory,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> = search(category.name, cursor)

    override fun homeEntry(): SourceWebEntry = webEntry(FanqieUrls.homeUrl())

    override fun searchEntry(query: String): SourceWebEntry =
        webEntry(FanqieUrls.searchPageUrl(query))

    override fun workEntry(ref: WorkRef): SourceWebEntry? =
        ref.remoteId.takeIf(FanqieUrls::isValidId)?.let { webEntry(FanqieUrls.bookPageUrl(it)) }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? =
        ref.chapterId.takeIf(FanqieUrls::isValidId)?.let { webEntry(FanqieUrls.readerUrl(it)) }

    private fun webEntry(url: String): SourceWebEntry = SourceWebEntry(
        url = url,
        allowedHosts = setOf("fanqienovel.com"),
        label = "番茄小说官方页面"
    )

    override suspend fun search(query: String, cursor: SourceCursor?): SourcePage<WorkSummary> =
        fanqieChannelCall(metadata.id, "搜索失败，请稍后重试") {
            val offset = cursor?.value ?: "0"
            val page = api.search(query, searchTabType, offset)
            SourcePage(
                items = page.items.map { item -> item.toWorkSummary() },
                nextCursor = page.nextOffset?.let(::SourceCursor)
            )
        }

    private fun com.dsh.vbz.plugin.fanqie.native.FanqieNativeSearchItem.toWorkSummary(): WorkSummary =
        WorkSummary(
            ref = WorkRef(metadata.id, id),
            title = title,
            author = author.takeIf { it.isNotBlank() },
            coverUrl = coverUrl,
            description = intro.takeIf { it.isNotBlank() },
            status = status.takeIf { it.isNotBlank() },
            tags = tags,
            mediaKind = mediaKind
        )

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        requireSourceRef(ref)
        return fanqieChannelCall(metadata.id, "作品详情加载失败，请稍后重试") {
            val detail = api.detail(ref.remoteId, channel.key)
            WorkDetail(
                ref = ref,
                title = detail.title,
                author = detail.author.takeIf { it.isNotBlank() },
                coverUrl = detail.coverUrl,
                description = detail.intro,
                status = detail.status.takeIf { it.isNotBlank() },
                tags = detail.tags,
                mediaKind = mediaKind
            )
        }
    }

    override suspend fun chapters(ref: WorkRef, cursor: SourceCursor?): SourcePage<ChapterSummary> {
        requireSourceRef(ref)
        return fanqieChannelCall(metadata.id, "目录加载失败，请稍后重试") {
            val chapters = api.chapters(ref.remoteId)
            SourcePage(
                items = chapters.mapIndexed { index, chapter ->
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
    }

    protected fun requireSourceRef(ref: WorkRef) {
        require(ref.sourceId == metadata.id) { "作品不属于 ${metadata.id}" }
    }

    protected fun requireSourceRef(ref: ChapterRef) {
        require(ref.sourceId == metadata.id) { "章节不属于 ${metadata.id}" }
    }
}

/** 番茄漫画：原生搜索/详情/目录/图片阅读（只在内存解密图片，不落盘）。 */
class FanqieComicSource(
    api: FanqieNativeApi = FanqieNativeApi()
) : FanqieNativeChannelBase(FanqieChannel.COMIC, api), PageSource {
    override val metadata = SourceMetadata(
        id = ID,
        name = "番茄漫画",
        capabilities = setOf(
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PAGES
        ),
        mediaKinds = setOf(MediaKind.IMAGE)
    )

    override val ref = SourceRef(ID)
    override val mediaKind: MediaKind = MediaKind.IMAGE

    override suspend fun readerSource(ref: WorkRef): ComicReaderSource {
        requireSourceRef(ref)
        return object : ComicReaderSource {
            override suspend fun loadPages(chapter: com.dsh.vbz.plugin.comic.ComicChapter): List<ComicPage> =
                fanqieComicReaderCall("漫画章节加载失败，请稍后重试") {
                    api.mangaPages(chapter.id, ref.remoteId).map { page ->
                        ComicPage(
                            index = page.index,
                            url = page.url,
                            headers = page.keyHex?.let { mapOf(FANQIE_IMAGE_KEY_HEADER to it) }
                                .orEmpty()
                        )
                    }
                }

            override suspend fun loadPageImage(page: ComicPage): ByteArray =
                fanqieComicReaderCall("漫画图片加载失败，请稍后重试") {
                    api.mangaImage(page.url, page.headers[FANQIE_IMAGE_KEY_HEADER])
                }
        }
    }

    companion object {
        const val ID = "fanqie_comic"
    }
}

/** 番茄听书：原生搜索/详情/目录/公开音频流。 */
class FanqieAudioSource(
    api: FanqieNativeApi = FanqieNativeApi()
) : FanqieNativeChannelBase(FanqieChannel.AUDIO, api), PlaybackSource {
    override val metadata = SourceMetadata(
        id = ID,
        name = "番茄听书",
        capabilities = setOf(
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PLAYBACK
        ),
        mediaKinds = setOf(MediaKind.AUDIO)
    )

    override val ref = SourceRef(ID)
    override val mediaKind: MediaKind = MediaKind.AUDIO

    override suspend fun playback(ref: ChapterRef): SourcePlayback {
        requireSourceRef(ref)
        return fanqieChannelCall(ID, "音频地址解析失败，请稍后重试") {
            val stream: FanqieAudioStream = api.audioStream(ref.remoteId, ref.chapterId)
            val uri = if (stream.keyHex != null) {
                prepareEncryptedMedia(api, stream.url, stream.keyHex, "audio/mp4", "音频")
            } else {
                if (!stream.url.startsWith("https://", ignoreCase = true) &&
                    !stream.url.startsWith("http://", ignoreCase = true)
                ) {
                    throw FanqieNativeException("音频地址格式无效")
                }
                stream.url
            }
            SourcePlayback(
                title = "番茄听书",
                uri = uri,
                kind = PlaybackKind.AUDIO
            )
        }
    }

    companion object {
        const val ID = "fanqie_audio"
    }
}

/** 番茄短剧 / 漫剧：原生搜索/详情/目录/公开视频流。 */
class FanqieVideoSource(
    channel: FanqieChannel,
    api: FanqieNativeApi = FanqieNativeApi()
) : FanqieNativeChannelBase(channel, api), PlaybackSource {
    init {
        require(channel == FanqieChannel.SHORT_DRAMA || channel == FanqieChannel.MOTION_COMIC) {
            "视频来源只支持短剧或漫剧频道"
        }
    }

    override val metadata = SourceMetadata(
        id = if (channel == FanqieChannel.SHORT_DRAMA) SHORT_DRAMA_ID else MOTION_COMIC_ID,
        name = if (channel == FanqieChannel.SHORT_DRAMA) "番茄短剧" else "番茄漫剧",
        capabilities = setOf(
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PLAYBACK
        ),
        mediaKinds = setOf(MediaKind.VIDEO)
    )

    override val ref = SourceRef(metadata.id)
    override val mediaKind: MediaKind = MediaKind.VIDEO

    override suspend fun playback(ref: ChapterRef): SourcePlayback {
        requireSourceRef(ref)
        return fanqieChannelCall(metadata.id, "视频地址解析失败，请稍后重试") {
            val stream = api.videoStream(ref.chapterId)
            val uri = if (stream.encrypted) {
                val keyHex = stream.keyHex
                    ?: throw FanqieMediaProtectedException("该视频流受内容加密保护，但未取得解密密钥。")
                prepareEncryptedMedia(api, stream.url, keyHex, "video/mp4", "视频")
            } else {
                stream.url
            }
            SourcePlayback(
                title = metadata.name,
                uri = uri,
                kind = PlaybackKind.VIDEO
            )
        }
    }

    companion object {
        const val SHORT_DRAMA_ID = "fanqie_short_drama"
        const val MOTION_COMIC_ID = "fanqie_motion_comic"
    }
}

private suspend fun prepareEncryptedMedia(
    api: FanqieNativeApi,
    url: String,
    keyHex: String,
    contentType: String,
    label: String
): String {
    val bytes = api.mediaBytes(url)
    val clear = withContext(Dispatchers.Default) {
        try {
            if (FanqieCenc.needsDecrypt(bytes)) {
                FanqieCenc.decrypt(bytes, FanqieCrypto.hexToBytes(keyHex))
            } else {
                bytes
            }
        } catch (_: IllegalArgumentException) {
            throw FanqieMediaProtectedException("该${label}流加密格式不受支持，未用 WebView 代替。")
        }
    }
    return FanqieMediaProxy.publish(clear, contentType)
}
