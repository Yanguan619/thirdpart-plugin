package com.dsh.vbz.plugin.iqiyicomic

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive

/**
 * 爱奇艺漫画公开 H5 响应解析。与网络、界面分离，便于单元测试。
 *
 * 锁定章节判断：
 * - `/views/comicCatalog` 的 episodeAuthStatus/episodeBossStatus/isFunMemberOnly/
 *   monthlyMemberBenefitType 任一表示付费/会员/受限时标记 locked；
 * - `/read/pcw/1.0/read` 的 authPass != 1 或 content 为空时同样视为锁定，
 *   解析器直接返回空图片列表，绝不暴露锁定章节的图片 URL。
 */
object IqiyiComicParser {
    private const val SEARCH_LABEL = "搜索"
    private const val POPULAR_LABEL = "热门榜单"
    private const val DETAIL_LABEL = "作品详情"
    private const val CATALOG_LABEL = "章节目录"
    private const val READ_LABEL = "章节内容"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    private val SUCCESS_CODES = setOf("A00000", "A00001")
    private val TAG_SEPARATORS = Regex("[,，、]")
    private const val LOCK_REASON = "需要登录、付费或完成官方验证"

    fun parseSearch(raw: String): IqiyiComicSearchPage {
        val data = decodeData(raw, IqiyiSearchDataDto.serializer(), SEARCH_LABEL)
        val items = data.docinfos
            .asSequence()
            .mapNotNull { it.albumDocInfo?.comics }
            .filter { it.id > 0L && it.title.isNotBlank() }
            .map { comic ->
                IqiyiComicSummary(
                    comicId = comic.id,
                    title = comic.title.trim(),
                    coverUrl = IqiyiComicSite.normalizeImageUrl(comic.imageUrl),
                    author = comic.authorName?.trim()?.takeIf { it.isNotEmpty() },
                    description = comic.description?.trim().orEmpty(),
                    tags = splitTags(comic.threeCategory),
                    statusLabel = statusLabel(comic.serializeStatus),
                    chapterCount = comic.chapterCount?.coerceAtLeast(0) ?: 0,
                    latestChapterTitle = comic.newestItemTitle?.trim()?.takeIf { it.isNotEmpty() }
                )
            }
            .distinctBy { it.comicId }
            .toList()
        val total = if (data.resultNum > 0) data.resultNum else items.size
        return IqiyiComicSearchPage(total = total, items = items)
    }

    fun parsePopular(raw: String): List<IqiyiComicSummary> {
        val data = decodeData(raw, IqiyiPopularDataDto.serializer(), POPULAR_LABEL)
        return data.popularityList
            .asSequence()
            .filter { it.comicId > 0L && it.title.isNotBlank() }
            .map { comic ->
                IqiyiComicSummary(
                    comicId = comic.comicId,
                    title = comic.title.trim(),
                    coverUrl = IqiyiComicSite.normalizeImageUrl(comic.pic),
                    author = comic.authorsName?.trim()?.takeIf { it.isNotEmpty() },
                    description = comic.description?.trim().orEmpty(),
                    tags = splitTags(comic.comicTags),
                    statusLabel = statusLabel(comic.serializeStatus),
                    chapterCount = comic.episodeCount?.coerceAtLeast(0)
                        ?: comic.newestItemNumber?.coerceAtLeast(0) ?: 0,
                    latestChapterTitle = null
                )
            }
            .distinctBy { it.comicId }
            .toList()
    }

    fun parseDetail(raw: String, comicId: Long): IqiyiComicDetail {
        if (comicId <= 0L) throw IqiyiComicParseException(IqiyiComicErrors.missingData(DETAIL_LABEL))
        val data = decodeData(raw, IqiyiComicDetailDto.serializer(), DETAIL_LABEL)
        if (data.title.isBlank() && data.episodes.isEmpty()) {
            throw IqiyiComicParseException(IqiyiComicErrors.missingData(DETAIL_LABEL))
        }
        val chapters = data.episodes
            .asSequence()
            .filter { it.episodeId > 0L }
            .map { episode ->
                IqiyiComicChapter(
                    comicId = comicId,
                    episodeId = episode.episodeId,
                    title = chapterTitle(episode.episodeTitle, episode.episodeOrder),
                    order = episode.episodeOrder,
                    pageCount = episode.pageCount?.coerceAtLeast(0) ?: 0,
                    // 详情接口的 isMemberOnly/free 对所有话数均为 -1/false，
                    // 不能据此判断锁定；以目录接口与读取接口为准。
                    locked = false,
                    lockReason = null,
                    updatedAtMillis = episode.lastUpdateTime ?: episode.firstOnlineTime
                )
            }
            .distinctBy { it.episodeId }
            .sortedWith(compareBy<IqiyiComicChapter> { it.order })
            .toList()
        val author = data.authorsName?.trim()?.takeIf { it.isNotEmpty() }
            ?: data.authorList.mapNotNull { it.authorName?.trim()?.takeIf { a -> a.isNotEmpty() } }
                .joinToString(" / ")
        val tags = data.comicTagList.ifEmpty { data.comicTags }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .ifEmpty { splitTags(data.comicTag) }
        return IqiyiComicDetail(
            comicId = comicId,
            title = data.title.trim(),
            coverUrl = IqiyiComicSite.normalizeImageUrl(data.pic),
            author = author,
            description = data.brief?.trim()?.takeIf { it.isNotEmpty() }
                ?: data.prompt?.trim().orEmpty(),
            statusLabel = statusLabel(data.serializeStatus),
            tags = tags,
            rating = data.comicMark?.trim()?.takeIf { it.isNotEmpty() },
            latestChapterTitle = data.latestEpisodeTitle?.trim()?.takeIf { it.isNotEmpty() },
            chapterCount = data.episodeCount?.coerceAtLeast(chapters.size) ?: chapters.size,
            chapters = chapters,
            officialUrl = IqiyiComicSite.detailUrl(comicId)
        )
    }

    fun parseCatalog(raw: String, comicId: Long): IqiyiComicCatalog {
        if (comicId <= 0L) throw IqiyiComicParseException(IqiyiComicErrors.missingData(CATALOG_LABEL))
        val data = decodeData(raw, IqiyiCatalogDataDto.serializer(), CATALOG_LABEL)
        val all = data.allCatalog
        if (all.comicEpisodes.isEmpty() && all.comicTitle.isBlank()) {
            throw IqiyiComicParseException(IqiyiComicErrors.missingData(CATALOG_LABEL))
        }
        val chapters = all.comicEpisodes
            .asSequence()
            .filter { it.episodeId > 0L }
            .map { episode ->
                val locked = isCatalogLocked(
                    authStatus = episode.episodeAuthStatus,
                    bossStatus = episode.episodeBossStatus,
                    funMemberOnly = episode.isFunMemberOnly,
                    monthlyMemberBenefit = episode.monthlyMemberBenefitType
                )
                IqiyiComicChapter(
                    comicId = comicId,
                    episodeId = episode.episodeId,
                    title = chapterTitle(episode.episodeTitle, episode.episodeOrder),
                    order = episode.episodeOrder,
                    pageCount = episode.episodePageCount?.coerceAtLeast(0) ?: 0,
                    locked = locked,
                    lockReason = if (locked) LOCK_REASON else null,
                    updatedAtMillis = episode.lastUpdateTime ?: episode.firstOnlineTime
                )
            }
            .distinctBy { it.episodeId }
            .sortedWith(compareBy<IqiyiComicChapter> { it.order })
            .toList()
        if (chapters.isEmpty()) {
            // 目录标题存在但没有任何有效章节，同样视为数据异常；
            // 不能回退到 detail.episodes（其中没有可靠锁定标记，会被误当未锁定）。
            throw IqiyiComicParseException(IqiyiComicErrors.missingData(CATALOG_LABEL))
        }
        return IqiyiComicCatalog(
            title = all.comicTitle.trim(),
            coverUrl = IqiyiComicSite.normalizeImageUrl(all.comicCover),
            author = all.comicAuthorsName?.trim()?.takeIf { it.isNotEmpty() },
            serializeStatus = all.comicSerializeStatus,
            chapterCount = all.comicEpisodeCount?.coerceAtLeast(chapters.size) ?: chapters.size,
            chapters = chapters
        )
    }

    fun combineDetail(detail: IqiyiComicDetail, catalog: IqiyiComicCatalog): IqiyiComicDetail {
        if (catalog.chapters.isEmpty()) {
            // 目录没有可用章节时不得把 detail.chapters 当作未锁定章节暴露。
            throw IqiyiComicParseException(IqiyiComicErrors.missingData(CATALOG_LABEL))
        }
        val chapters = catalog.chapters
        return detail.copy(
            title = detail.title.ifBlank { catalog.title },
            coverUrl = detail.coverUrl ?: catalog.coverUrl,
            author = detail.author.ifBlank { catalog.author.orEmpty() },
            statusLabel = if (detail.statusLabel == "状态未知" && catalog.serializeStatus != null) {
                statusLabel(catalog.serializeStatus)
            } else {
                detail.statusLabel
            },
            chapterCount = maxOf(detail.chapterCount, catalog.chapterCount, chapters.size),
            chapters = chapters
        )
    }

    fun parseRead(raw: String): IqiyiComicReadResult {
        val data = decodeData(raw, IqiyiReadDataDto.serializer(), READ_LABEL)
        val title = data.episodeTitle?.trim().orEmpty()
        if (data.authPass != 1 || data.content.isEmpty()) {
            return IqiyiComicReadResult(
                title = title,
                locked = true,
                lockReason = IqiyiComicErrors.locked(title),
                pages = emptyList()
            )
        }
        val sorted = data.content.sortedBy { it.pageOrder ?: Int.MAX_VALUE }
        val pages = sorted.mapIndexedNotNull { index, page ->
            val best = page.imageUrlList
                .filter { IqiyiComicSite.isAllowedImageUrl(it.imageUrl) }
                .maxWithOrNull(
                    compareBy<IqiyiPageImageDto>(
                        { (it.width ?: 0).toLong() * (it.height ?: 0).toLong() },
                        { -(it.resolution ?: Int.MAX_VALUE) }
                    )
                )
            val chosen = IqiyiComicSite.normalizeImageUrl(best?.imageUrl)
                ?: IqiyiComicSite.normalizeImageUrl(page.imageUrl)
                ?: return@mapIndexedNotNull null
            IqiyiComicPage(
                index = index,
                url = chosen,
                headers = IqiyiComicSite.IMAGE_HEADERS,
                width = best?.width ?: page.width ?: 0,
                height = best?.height ?: page.height ?: 0
            )
        }
        if (pages.isEmpty()) {
            throw IqiyiComicParseException(IqiyiComicErrors.missingData(READ_LABEL))
        }
        return IqiyiComicReadResult(
            title = title,
            locked = false,
            lockReason = null,
            pages = pages
        )
    }

    private fun isCatalogLocked(
        authStatus: Int?,
        bossStatus: Int?,
        funMemberOnly: Int?,
        monthlyMemberBenefit: Int?
    ): Boolean = authStatus != 1 ||
        (bossStatus ?: 0) != 0 ||
        (funMemberOnly ?: 0) != 0 ||
        (monthlyMemberBenefit ?: 0) != 0

    private fun chapterTitle(title: String?, order: Int): String {
        val trimmed = title?.trim().orEmpty()
        return trimmed.ifEmpty { if (order > 0) "第 $order 话" else "未命名章节" }
    }

    private fun statusLabel(status: Int?): String = when (status) {
        1 -> "已完结"
        2 -> "连载中"
        else -> "状态未知"
    }

    private fun splitTags(raw: String?): List<String> =
        raw?.split(TAG_SEPARATORS)
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            .orEmpty()

    private fun <T> decodeData(
        raw: String,
        serializer: KSerializer<T>,
        label: String
    ): T {
        val envelope = try {
            json.decodeFromString(IqiyiApiEnvelope.serializer(), raw)
        } catch (_: Exception) {
            throw IqiyiComicParseException(IqiyiComicErrors.dataFormat(label))
        }
        val code = envelope.code.trim()
        if (code.isNotBlank() && code !in SUCCESS_CODES) {
            throw IqiyiComicParseException(
                IqiyiComicErrors.apiCode(
                    label = label,
                    code = code,
                    message = envelope.msg.ifBlank { envelope.message }
                )
            )
        }
        val data = envelope.data
        if (data == null || data is JsonPrimitive && data.content.isBlank()) {
            throw IqiyiComicParseException(IqiyiComicErrors.missingData(label))
        }
        return try {
            json.decodeFromJsonElement(serializer, data)
        } catch (_: Exception) {
            throw IqiyiComicParseException(IqiyiComicErrors.dataFormat(label))
        }
    }
}
