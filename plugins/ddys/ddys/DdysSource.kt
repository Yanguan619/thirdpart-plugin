package com.dsh.vbz.plugin.ddys

import com.dsh.vbz.plugins.DdysSite
import com.dsh.vbz.source.api.ChapterRef
import com.dsh.vbz.source.api.ChapterSource
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.DetailSource
import com.dsh.vbz.source.api.MediaKind
import com.dsh.vbz.source.api.PlaybackKind
import com.dsh.vbz.source.api.PlaybackSource
import com.dsh.vbz.source.api.SearchSource
import com.dsh.vbz.source.api.SourceCapability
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

/**
 * 低调影视的统一视频来源适配器。
 *
 * 调用方只在用户完成应用内官网访客验证/登录后提供官方域 Cookie；Cookie 不存入
 * 本对象或来源元数据，每次请求从调用方读取。锁定、门禁或提取不到公开直链时
 * 只返回官方 WebEntry，不尝试绕过。
 */
class DdysSource(
    private val cookieProvider: () -> String? = { null },
    private val client: DdysClient = DdysClient()
) : SearchSource, DetailSource, ChapterSource, PlaybackSource, WebEntrySource {
    override val metadata: SourceMetadata = SourceMetadata(
        id = ID,
        name = DdysSite.LABEL,
        capabilities = setOf(
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PLAYBACK
        ),
        mediaKinds = setOf(MediaKind.VIDEO)
    )

    override val ref: SourceRef = SourceRef(ID)

    override suspend fun search(
        query: String,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        val results = call("搜索失败，请稍后重试") {
            client.search(query, cookieProvider())
        }
        return SourcePage(
            items = results.map { item ->
                WorkSummary(
                    ref = WorkRef(ID, item.url),
                    title = item.title,
                    mediaKind = MediaKind.VIDEO,
                    coverUrl = null,
                    description = item.subtitle?.takeIf { it.isNotBlank() },
                    tags = listOf("影视")
                )
            },
            note = "低调影视需先在插件页完成官网访客验证/登录，仅展示公开可提取内容。"
        )
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        requireSourceRef(ref)
        val detail = call("作品详情加载失败，请稍后重试") {
            client.detail(null, ref.remoteId, cookieProvider())
        }
        return WorkDetail(
            ref = ref,
            title = detail.title,
            mediaKind = MediaKind.VIDEO,
            coverUrl = detail.cover,
            description = detail.description.orEmpty(),
            tags = listOf("影视"),
            chapterCount = detail.episodes.size.takeIf { it > 0 }
        )
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> {
        requireSourceRef(ref)
        val detail = call("选集加载失败，请稍后重试") {
            client.detail(null, ref.remoteId, cookieProvider())
        }
        val chapters = detail.episodes.mapIndexed { index, episode ->
            ChapterSummary(
                ref = ref.chapterRef(index.toString()),
                title = episode.title.takeIf { it.isNotBlank() } ?: "第 ${index + 1} 集",
                index = index,
                locked = episode.locked,
                lockReason = if (episode.locked) {
                    episode.note ?: "该集可能需要登录或会员权限，请在低调影视官方页面查看。"
                } else {
                    null
                }
            )
        }
        return SourcePage(
            items = chapters,
            note = detail.description.orEmpty().takeIf { it.isNotBlank() }
        )
    }

    override suspend fun playback(ref: ChapterRef): SourcePlayback {
        requireSourceRef(ref)
        val episodeIndex = ref.chapterId.toIntOrNull()
            ?: throw SourceException(
                message = "剧集编号无效。",
                kind = SourceErrorKind.PARSE,
                sourceId = ID
            )
        val detail = call("选集加载失败，请稍后重试") {
            client.detail(null, ref.remoteId, cookieProvider())
        }
        val episode = detail.episodes.getOrNull(episodeIndex)
            ?: throw SourceException(
                message = "未在官方详情中找到该剧集。",
                kind = SourceErrorKind.NOT_FOUND,
                sourceId = ID
            )
        if (episode.locked) {
            throw SourceException(
                message = episode.note ?: "该集可能需要登录或会员权限，请在官方页面查看。",
                kind = SourceErrorKind.AUTH_REQUIRED,
                sourceId = ID
            )
        }
        val resolution = call("播放地址解析失败，请稍后重试") {
            client.resolveEpisode(episode, ref.remoteId, cookieProvider())
        }
        val mediaUrl = resolution.mediaUrl
            ?.takeIf(DdysUrls::isDirectMedia)
            ?: throw SourceException(
                message = resolution.message ?: "未提取到公开播放地址，请在官方页面查看。",
                kind = if (resolution.locked) {
                    SourceErrorKind.AUTH_REQUIRED
                } else {
                    SourceErrorKind.UNSUPPORTED
                },
                sourceId = ID
            )
        return SourcePlayback(
            title = episode.title.takeIf { it.isNotBlank() } ?: "第 ${episodeIndex + 1} 集",
            uri = mediaUrl,
            kind = PlaybackKind.VIDEO
        )
    }

    override fun homeEntry(): SourceWebEntry = DdysSite.webEntry(DdysSite.HOME_URL)

    override fun searchEntry(query: String): SourceWebEntry =
        DdysSite.webEntry(DdysSite.searchUrl(query))

    override fun workEntry(ref: WorkRef): SourceWebEntry? =
        ref.remoteId.takeIf(DdysSite::isOfficialUrl)?.let(DdysSite::webEntry)

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        // WebEntry 必须保持纯函数；没有把选集页持久化到模型前，只回退到官方作品页。
        return workEntry(ref.workRef)
    }

    private fun requireSourceRef(ref: WorkRef) {
        require(ref.sourceId == ID) { "作品不属于 $ID" }
    }

    private fun requireSourceRef(ref: ChapterRef) {
        require(ref.sourceId == ID) { "章节不属于 $ID" }
    }

    private suspend fun <T> call(fallback: String, block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: DdysAuthRequiredException) {
        throw SourceException(
            message = e.message ?: "官网验证已失效，请先在低调影视插件页重新完成验证。",
            kind = SourceErrorKind.AUTH_REQUIRED,
            sourceId = ID,
            cause = e
        )
    } catch (e: SourceException) {
        throw e
    } catch (e: Exception) {
        throw SourceException(
            message = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallback,
            kind = SourceErrorKind.UNKNOWN,
            sourceId = ID,
            cause = e
        )
    }

    companion object {
        const val ID = "ddys"
    }
}
