package com.dsh.vbz.plugin.pixivic

import com.dsh.vbz.plugin.comic.ComicReaderSource
import com.dsh.vbz.source.api.BrowseSource
import com.dsh.vbz.source.api.CategorySource
import com.dsh.vbz.source.api.ChapterRef
import com.dsh.vbz.source.api.ChapterSource
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.DetailSource
import com.dsh.vbz.source.api.MediaKind
import com.dsh.vbz.source.api.PageSource
import com.dsh.vbz.source.api.SourceBrowseSection
import com.dsh.vbz.source.api.SourceCapability
import com.dsh.vbz.source.api.SourceCategory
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
import java.time.LocalDate

private val defaultPixivicClient: PixivicClient by lazy { PixivicClient() }

/**
 * 虾萌 ShareMoe（m.pixivic.com）来源：
 * - 浏览：官方日榜（POPULAR）/ 月榜（TOP）；日期从昨天起自动回退找最近有数据的一天；
 * - 分类：电脑壁纸 / 手机壁纸 / 官方专题（/spotlights）；
 * - 详情/目录/页面：用列表上下文（排行日期+页、壁纸类型+页、专题 id）匿名重建，
 *   因为 /illusts/{id}、/artists/{id}/illusts 与搜索匿名访问返回 401；
 * - 搜索不声明原生能力（需登录），在官方 WebView 使用搜索页；
 * - 只显示匿名公开内容：仅 illust/manga、非 R-18（xrestrict=0）、sanityLevel<=6；
 *   作品图片只从官方 imagePrefix（o.edcms.pw）读取并仅内存缓存。
 */
class PixivicSource(
    private val client: PixivicClient = defaultPixivicClient,
    private val pageSize: Int = PixivicSite.PAGE_SIZE,
    private val spotlightLimit: Int = PixivicSite.MAX_SPOTLIGHTS,
    private val today: () -> LocalDate = { LocalDate.now(PixivicSite.SHANGHAI_ZONE) }
) : BrowseSource, CategorySource, DetailSource, ChapterSource, PageSource, WebEntrySource {
    init {
        require(pageSize in 1..PixivicClient.MAX_PAGE_SIZE) { "虾萌每页数量无效" }
        require(spotlightLimit in 1..PixivicClient.MAX_SPOTLIGHT_LIMIT) {
            "虾萌专题数量无效"
        }
    }

    private val resolver = PixivicIllustResolver(
        client = client,
        pageSize = pageSize,
        today = today
    )

    private val readerSourceFactory: (String) -> ComicReaderSource = { remoteId ->
        PixivicReaderSource(
            remote = client,
            remoteId = remoteId,
            illustLoader = { id -> resolver.resolveRemoteId(id) }
        )
    }

    override val metadata: SourceMetadata = SourceMetadata(
        id = PixivicSite.SOURCE_ID,
        name = PixivicSite.SOURCE_NAME,
        capabilities = setOf(
            SourceCapability.BROWSE,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PAGES
        ),
        mediaKinds = setOf(MediaKind.IMAGE)
    )

    override val supportedBrowseSections: Set<SourceBrowseSection> =
        setOf(SourceBrowseSection.POPULAR, SourceBrowseSection.TOP)

    override suspend fun browse(cursor: SourceCursor?): SourcePage<WorkSummary> =
        browse(SourceBrowseSection.POPULAR, cursor)

    override suspend fun browse(
        section: SourceBrowseSection,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        val mode = when (section) {
            SourceBrowseSection.POPULAR -> "day"
            SourceBrowseSection.TOP -> "month"
            SourceBrowseSection.LATEST -> throw SourceException(
                message = "虾萌仅提供官方日榜（热门）与月榜（Top）。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = PixivicSite.SOURCE_ID
            )
        }
        val target = if (cursor == null) {
            val probe = try {
                resolver.latestRankPage(mode)
            } catch (e: Throwable) {
                throw mapError(e, "虾萌排行榜加载失败")
            } ?: throw SourceException(
                message = "虾萌暂无可用排行榜数据，请稍后重试或在官方页面查看。",
                kind = SourceErrorKind.NOT_FOUND,
                sourceId = PixivicSite.SOURCE_ID
            )
            RankTarget(date = probe.date, page = 1, prefetched = probe.page)
        } else {
            val parsed = PixivicSite.parseRankCursor(cursor.value) ?: throw SourceException(
                message = "虾萌翻页位置无效，请重新加载。",
                kind = SourceErrorKind.PARSE,
                sourceId = PixivicSite.SOURCE_ID
            )
            RankTarget(date = parsed.date, page = parsed.page, prefetched = null)
        }
        return try {
            val page = target.prefetched
                ?: client.ranks(target.date, mode, target.page, pageSize)
            val visible = page.items.filter(PixivicSite::isPubliclyVisible)
            SourcePage(
                items = visible.map { illust ->
                    toSummary(
                        illust,
                        PixivicSite.encodeRankRemoteId(mode, target.date, target.page, illust.id)
                    )
                },
                nextCursor = if (
                    page.rawWorkCount >= pageSize && target.page < PixivicSite.MAX_PAGE
                ) {
                    SourceCursor(PixivicSite.encodeRankCursor(target.date, target.page + 1))
                } else {
                    null
                },
                note = noteFor(
                    label = "${if (mode == "day") "日榜" else "月榜"} · ${target.date}",
                    hidden = (page.rawWorkCount - visible.size).coerceAtLeast(0)
                )
            )
        } catch (e: Throwable) {
            throw mapError(e, "虾萌排行榜加载失败")
        }
    }

    private data class RankTarget(
        val date: LocalDate,
        val page: Int,
        val prefetched: PixivicIllustPage?
    )

    override suspend fun categories(): List<SourceCategory> {
        val fixed = listOf(
            SourceCategory(
                id = "$WALLPAPER_PREFIX${WALLPAPER_DESKTOP}",
                name = "电脑壁纸",
                group = "壁纸"
            ),
            SourceCategory(
                id = "$WALLPAPER_PREFIX${WALLPAPER_MOBILE}",
                name = "手机壁纸",
                group = "壁纸"
            )
        )
        val spotlights = try {
            client.spotlights(spotlightLimit)
        } catch (e: Throwable) {
            throw mapError(e, "虾萌分类加载失败")
        }
        return fixed + spotlights.map { spotlight ->
            SourceCategory(
                id = "$SPOTLIGHT_PREFIX${spotlight.id}",
                name = PixivicSite.spotlightName(spotlight),
                group = "专题"
            )
        }
    }

    override suspend fun browseCategory(
        category: SourceCategory,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        val id = category.id.trim()
        return when {
            id.startsWith(WALLPAPER_PREFIX) -> browseWallpaper(id, cursor)
            id.startsWith(SPOTLIGHT_PREFIX) -> browseSpotlight(id, cursor)
            else -> throw SourceException(
                message = "虾萌分类无效。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = PixivicSite.SOURCE_ID
            )
        }
    }

    private suspend fun browseWallpaper(
        categoryId: String,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        val type = PixivicSite.normalizeWallpaperType(categoryId.removePrefix(WALLPAPER_PREFIX))
            ?: throw SourceException(
                message = "虾萌壁纸分类无效。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = PixivicSite.SOURCE_ID
            )
        val page = if (cursor == null) {
            1
        } else {
            PixivicSite.parsePageCursor(cursor.value) ?: throw SourceException(
                message = "虾萌翻页位置无效，请重新加载。",
                kind = SourceErrorKind.PARSE,
                sourceId = PixivicSite.SOURCE_ID
            )
        }
        return try {
            val result = client.wallpapers(type, page, pageSize)
            val visible = result.items.filter(PixivicSite::isPubliclyVisible)
            SourcePage(
                items = visible.map { illust ->
                    toSummary(
                        illust,
                        PixivicSite.encodeWallpaperRemoteId(type, page, illust.id)
                    )
                },
                nextCursor = if (
                    result.rawWorkCount >= pageSize && page < PixivicSite.MAX_PAGE
                ) {
                    SourceCursor(PixivicSite.encodePageCursor(page + 1))
                } else {
                    null
                },
                note = noteFor(
                    label = "${if (type == WALLPAPER_DESKTOP) "电脑壁纸" else "手机壁纸"} · 第 $page 页",
                    hidden = (result.rawWorkCount - visible.size).coerceAtLeast(0)
                )
            )
        } catch (e: Throwable) {
            throw mapError(e, "虾萌壁纸加载失败")
        }
    }

    private suspend fun browseSpotlight(
        categoryId: String,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        if (cursor != null) {
            throw SourceException(
                message = "虾萌专题一次返回全部作品，不支持翻页。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = PixivicSite.SOURCE_ID
            )
        }
        val spotlightId = PixivicSite.normalizeSpotlightId(categoryId.removePrefix(SPOTLIGHT_PREFIX))
            ?: throw SourceException(
                message = "虾萌专题分类无效。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = PixivicSite.SOURCE_ID
            )
        return try {
            val raw = client.spotlightIllustrations(spotlightId)
            val rawWorks = raw.count { it.isWorkType }
            val visible = raw.filter(PixivicSite::isPubliclyVisible)
            SourcePage(
                items = visible.map { illust ->
                    toSummary(
                        illust,
                        PixivicSite.encodeSpotlightRemoteId(spotlightId, illust.id)
                    )
                },
                nextCursor = null,
                note = noteFor(
                    label = "专题",
                    hidden = (rawWorks - visible.size).coerceAtLeast(0)
                )
            )
        } catch (e: Throwable) {
            throw mapError(e, "虾萌专题加载失败")
        }
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        val remote = requireRemote(ref)
        val illust = resolveOrThrow(remote, "虾萌作品详情加载失败")
        val cover = PixivicSite.coverUrl(illust)
        val pages = PixivicSite.pageUrls(illust)
        return WorkDetail(
            ref = WorkRef(PixivicSite.SOURCE_ID, PixivicSite.canonicalRemoteId(remote)),
            title = PixivicSite.cleanTitle(illust.title).ifBlank { "无标题" },
            author = illust.artistName?.let(PixivicSite::cleanTag)?.takeIf { it.isNotBlank() },
            coverUrl = cover,
            description = PixivicSite.cleanCaption(illust.caption),
            status = PixivicSite.typeLabel(illust.type),
            tags = PixivicSite.displayTags(illust),
            chapterCount = 1,
            extra = buildMap {
                PixivicSite.typeLabel(illust.type)?.let { put("contentType", it) }
                put("pageCount", pages.size.toString())
                illust.width?.let { put("width", it.toString()) }
                illust.height?.let { put("height", it.toString()) }
                illust.artistAccount?.let { put("artistAccount", it) }
                illust.createDate?.let { put("createDate", it) }
                illust.totalView?.let { put("totalViews", it.toString()) }
                illust.totalBookmarks?.let { put("totalBookmarks", it.toString()) }
                put("officialWebUrl", PixivicSite.workUrl(illust.id))
            },
            mediaKind = MediaKind.IMAGE,
            coverHeaders = if (cover == null) emptyMap() else PixivicSite.COVER_HEADERS
        )
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> {
        if (cursor != null) {
            throw SourceException(
                message = "虾萌作品只有一话页面列表，不支持翻页。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = PixivicSite.SOURCE_ID
            )
        }
        val remote = requireRemote(ref)
        val illust = resolveOrThrow(remote, "虾萌章节目录加载失败")
        val pages = PixivicSite.pageUrls(illust)
        if (pages.isEmpty()) {
            throw SourceException(
                message = "虾萌作品没有可读取的公开页面。",
                kind = SourceErrorKind.NOT_FOUND,
                sourceId = PixivicSite.SOURCE_ID
            )
        }
        return SourcePage(
            items = listOf(
                ChapterSummary(
                    ref = ChapterRef(
                        sourceId = PixivicSite.SOURCE_ID,
                        remoteId = PixivicSite.canonicalRemoteId(remote),
                        chapterId = PixivicSite.CHAPTER_ID
                    ),
                    title = "共 ${pages.size} 页",
                    index = 0,
                    locked = false,
                    publishedAt = illust.createDate
                )
            ),
            note = "页面图片来自虾萌匿名公开内容，仅内存加载，不保存到本地。"
        )
    }

    override suspend fun readerSource(ref: WorkRef): ComicReaderSource {
        val remote = requireRemote(ref)
        return readerSourceFactory(PixivicSite.canonicalRemoteId(remote))
    }

    override fun homeEntry(): SourceWebEntry? = PixivicSite.webEntry(PixivicSite.HOME_URL)

    override fun searchEntry(query: String): SourceWebEntry? =
        PixivicSite.webEntry(PixivicSite.searchUrl(query))

    override fun workEntry(ref: WorkRef): SourceWebEntry? {
        if (ref.sourceId != PixivicSite.SOURCE_ID) return null
        val remote = PixivicSite.parseRemoteId(ref.remoteId) ?: return null
        return PixivicSite.webEntry(PixivicSite.workUrl(remote.illustId))
    }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        val remote = PixivicSite.parseRemoteId(ref.remoteId) ?: return null
        return PixivicSite.webEntry(PixivicSite.workUrl(remote.illustId))
    }

    private fun toSummary(illust: PixivicIllust, remoteId: String): WorkSummary {
        val cover = PixivicSite.coverUrl(illust)
        return WorkSummary(
            ref = WorkRef(PixivicSite.SOURCE_ID, remoteId),
            title = PixivicSite.cleanTitle(illust.title).ifBlank { "无标题" },
            author = illust.artistName?.let(PixivicSite::cleanTag)?.takeIf { it.isNotBlank() },
            coverUrl = cover,
            status = PixivicSite.typeLabel(illust.type),
            tags = PixivicSite.displayTags(illust),
            mediaKind = MediaKind.IMAGE,
            coverHeaders = if (cover == null) emptyMap() else PixivicSite.COVER_HEADERS
        )
    }

    private fun noteFor(label: String, hidden: Int): String =
        if (hidden > 0) "$label · 仅显示匿名公开内容，已隐藏 $hidden 项受限作品。" else label

    private fun requireRemote(ref: WorkRef): PixivicRemote {
        if (ref.sourceId != PixivicSite.SOURCE_ID) {
            throw SourceException(
                message = "作品不属于虾萌 ShareMoe。",
                kind = SourceErrorKind.PARSE,
                sourceId = PixivicSite.SOURCE_ID
            )
        }
        return PixivicSite.parseRemoteId(ref.remoteId) ?: throw SourceException(
            message = "虾萌作品编号无效。",
            kind = SourceErrorKind.PARSE,
            sourceId = PixivicSite.SOURCE_ID
        )
    }

    private suspend fun resolveOrThrow(
        remote: PixivicRemote,
        fallback: String
    ): PixivicIllust {
        val illust = try {
            resolver.resolve(remote)
        } catch (e: Throwable) {
            throw mapError(e, fallback)
        }
        if (illust != null && PixivicSite.isPubliclyVisible(illust)) return illust
        throw SourceException(
            message = "虾萌作品不存在或无法匿名查看，请在虾萌官方页面查看。",
            kind = SourceErrorKind.NOT_FOUND,
            sourceId = PixivicSite.SOURCE_ID
        )
    }

    private fun mapError(error: Throwable, fallback: String): SourceException {
        if (error is CancellationException && error !is TimeoutCancellationException) throw error
        if (error is SourceException) {
            return if (error.sourceId == PixivicSite.SOURCE_ID) {
                error
            } else {
                SourceException(
                    message = error.message ?: fallback,
                    kind = error.kind,
                    sourceId = PixivicSite.SOURCE_ID,
                    cause = error
                )
            }
        }
        if (error is PixivicException) {
            val kind = when (error.kind) {
                PixivicFailureKind.AUTH_REQUIRED -> SourceErrorKind.AUTH_REQUIRED
                PixivicFailureKind.NOT_FOUND -> SourceErrorKind.NOT_FOUND
                PixivicFailureKind.RATE_LIMIT -> SourceErrorKind.RATE_LIMITED
                PixivicFailureKind.PARSE -> SourceErrorKind.PARSE
                PixivicFailureKind.NETWORK -> SourceErrorKind.NETWORK
                PixivicFailureKind.UNKNOWN -> SourceErrorKind.UNKNOWN
            }
            return SourceException(
                message = error.message?.ifBlank { fallback } ?: fallback,
                kind = kind,
                sourceId = PixivicSite.SOURCE_ID,
                cause = error
            )
        }
        if (error is TimeoutCancellationException || error is SocketTimeoutException) {
            return SourceTimeoutException(sourceId = PixivicSite.SOURCE_ID, cause = error)
        }
        val kind = when (error) {
            is UnknownHostException, is ConnectException, is IOException -> SourceErrorKind.NETWORK
            else -> SourceErrorKind.UNKNOWN
        }
        return SourceException(
            message = SourceErrorMapper.message(error, fallback),
            kind = kind,
            sourceId = PixivicSite.SOURCE_ID,
            cause = error
        )
    }

    companion object {
        private const val WALLPAPER_PREFIX = "wallpaper:"
        private const val SPOTLIGHT_PREFIX = "spotlight:"
        private const val WALLPAPER_DESKTOP = "desktop"
        private const val WALLPAPER_MOBILE = "mobile"
    }
}
