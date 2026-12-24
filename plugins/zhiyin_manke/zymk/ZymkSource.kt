package com.dsh.vbz.plugin.zymk

import com.dsh.vbz.plugin.comic.ComicReaderSource
import com.dsh.vbz.source.api.ChapterRef
import com.dsh.vbz.source.api.ChapterSource
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.DetailSource
import com.dsh.vbz.source.api.PageSource
import com.dsh.vbz.source.api.SearchSource
import com.dsh.vbz.source.api.SourceCapability
import com.dsh.vbz.source.api.SourceCursor
import com.dsh.vbz.source.api.SourceErrorKind
import com.dsh.vbz.source.api.SourceErrorMapper
import com.dsh.vbz.source.api.SourceException
import com.dsh.vbz.source.api.SourceMetadata
import com.dsh.vbz.source.api.SourcePage
import com.dsh.vbz.source.api.SourceTimeoutException
import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.SourceWebEntryPolicy
import com.dsh.vbz.source.api.WebEntrySource
import com.dsh.vbz.source.api.WorkDetail
import com.dsh.vbz.source.api.WorkRef
import com.dsh.vbz.source.api.WorkSummary
import kotlinx.coroutines.CancellationException

/**
 * 知音漫客 Source SPI 适配器（2.34 架构重构第一阶段）。
 *
 * 只做数据获取/映射与既有原生阅读数据源桥接，不改 UI/Client/Parser/注册表：
 * - SEARCH：复用 [ZymkClient.search]（公开 `apinew/getsortlist`，页码作为稳定游标）；
 * - DETAIL：复用 [ZymkClient.detail]（zymk 公开 SSR），`WorkDetail.extra` 带官网入口/最新章节等；
 * - CHAPTERS：复用 [ZymkReaderChapters.fromDetail] 得到阅读顺序与保守锁定标记
 *   （会员/VIP 标题、最新话不在免费目录），章节 ref 使用 zymk 作品 id + zymk 章节 id；
 * - PAGES：[ZymkComicReaderSource] 在内部完成 zymk 章节 -> kanman 301 映射、kanman 锁定表、
 *   chapterImgList 与 `auth_key` 过期刷新；不提前把 zymk 章节映射成 kanman id。
 * - WEB ENTRY（2.35，非 SourceCapability）：官方首页/官网搜索/作品页/章节页入口，仅用于
 *   登录、付费、验证码、已锁/已购章节与官方兜底；由应用内 WebView 打开，不作公开章阅读预览。
 *   所有入口经 [SourceWebEntryPolicy.validate] 校验；主框架仅允许 `zymk.cn` 与 `kanman.com`
 *   及子域（章节 301 到 kanman 阅读页），不允许 http，不放行第三方 OAuth/图片 CDN。
 *
 * 原生阅读仅覆盖匿名公开/免费章节；锁定/会员/付费章节只返回 `locked=true/lockReason`，
 * 共享阅读器不会调用 `loadPages`，由站点现有应用内官方 WebView 承担登录/付费/验证码。
 * 适配器不携带 Cookie/Authorization，不共享 WebView 登录态，不写磁盘/书架/备份。
 */
class ZymkSource(
    private val gateway: ZymkSourceGateway = DefaultZymkSourceGateway()
) : SearchSource, DetailSource, ChapterSource, PageSource, WebEntrySource {

    override val metadata: SourceMetadata = SourceMetadata(
        id = SOURCE_ID,
        name = SOURCE_NAME,
        capabilities = setOf(
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PAGES
        )
    )

    override suspend fun search(
        query: String,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> = try {
        val keyword = query.trim()
        if (keyword.isEmpty()) {
            throw SourceException(
                message = "请输入搜索关键词",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        val page = pageFromCursor(cursor)
        val result = gateway.search(keyword, page)
        val items = result.results.map { item ->
            if (item.id.isBlank()) {
                throw SourceException(
                    message = ZymkErrors.searchMissingData(),
                    kind = SourceErrorKind.PARSE,
                    sourceId = SOURCE_ID
                )
            }
            if (item.title.isBlank()) {
                throw SourceException(
                    message = ZymkErrors.searchMissingData(),
                    kind = SourceErrorKind.PARSE,
                    sourceId = SOURCE_ID
                )
            }
            WorkSummary(
                ref = WorkRef(SOURCE_ID, item.id),
                title = item.title,
                author = null,
                coverUrl = item.coverUrl,
                description = item.feature.takeIf { it.isNotBlank() },
                status = null,
                tags = emptyList()
            )
        }
        // 页码游标：仅在 totalPages/hasMore 声明还有下一页时返回；按实际页码/请求页取较大者 + 1 保证前进。
        val nextCursor = if (result.hasMore) {
            SourceCursor((maxOf(result.page, page) + 1).toString())
        } else {
            null
        }
        SourcePage(items = items, nextCursor = nextCursor, note = null)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw mapSourceError(e, "搜索失败，请稍后重试")
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail = try {
        validateWorkRef(ref)
        val detail = gateway.detail(ref.remoteId)
        if (detail.title.isBlank()) {
            throw SourceException(
                message = ZymkErrors.detailFormat(),
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
        // 与 chapters() 保持一致：chapterCount 含阅读器会展示的最新话/锁定章节。
        val readerChapters = ZymkReaderChapters.fromDetail(detail)
        val extra = buildMap {
            if (detail.officialUrl.isNotBlank()) put(EXTRA_OFFICIAL_URL, detail.officialUrl)
            detail.latestChapter?.let { latest ->
                if (latest.title.isNotBlank()) put(EXTRA_LATEST_CHAPTER, latest.title)
                if (latest.url.isNotBlank()) put(EXTRA_LATEST_CHAPTER_URL, latest.url)
            }
            if (detail.updateNote.isNotBlank()) put(EXTRA_UPDATE_NOTE, detail.updateNote)
            if (detail.updateTime.isNotBlank()) put(EXTRA_UPDATE_TIME, detail.updateTime)
            if (detail.score.isNotBlank()) put(EXTRA_SCORE, detail.score)
            if (detail.ratingCount.isNotBlank()) put(EXTRA_RATING_COUNT, detail.ratingCount)
        }
        WorkDetail(
            ref = ref,
            title = detail.title,
            author = detail.author.takeIf { it.isNotBlank() },
            coverUrl = detail.coverUrl,
            description = detail.description,
            status = detail.status.takeIf { it.isNotBlank() },
            tags = detail.tags,
            chapterCount = readerChapters.size,
            extra = extra
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw mapSourceError(e, "读取作品详情失败，请稍后重试")
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> = try {
        validateWorkRef(ref)
        if (cursor != null) {
            throw SourceException(
                message = "知音漫客目录不支持翻页游标。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        val detail = gateway.detail(ref.remoteId)
        if (detail.title.isBlank()) {
            throw SourceException(
                message = ZymkErrors.detailFormat(),
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
        val items = ZymkReaderChapters.fromDetail(detail).mapIndexed { index, chapter ->
            if (chapter.id.isBlank()) {
                throw SourceException(
                    message = ZymkErrors.detailFormat(),
                    kind = SourceErrorKind.PARSE,
                    sourceId = SOURCE_ID
                )
            }
            ChapterSummary(
                ref = ref.chapterRef(chapter.id),
                title = chapter.title,
                index = index,
                locked = chapter.locked,
                lockReason = chapter.lockReason,
                publishedAt = null
            )
        }
        // 官网目录本身不返回锁定标记；保守锁定（最新话不在免费目录/会员专属标题）时给站点提示，
        // 由 LoadWorkDetailUseCase 透传到 chaptersNote；全免费时保持 null。
        val note = if (items.any { it.locked }) {
            "含会员/锁定章节：进入阅读器会提示解锁，请在官方页面登录或购买后阅读；其余免费章节可在应用内原生阅读。"
        } else {
            null
        }
        SourcePage(
            items = items,
            nextCursor = null,
            note = note
        )
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw mapSourceError(e, "读取章节目录失败，请稍后重试")
    }

    override suspend fun readerSource(ref: WorkRef): ComicReaderSource = try {
        validateWorkRef(ref)
        gateway.readerSource(ref.remoteId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        throw mapSourceError(e, "阅读器初始化失败，请稍后重试")
    }

    // ---- 2.35 WebEntry：仅登录/付费/验证码/已锁已购章节/官网兜底，不作公开章阅读预览 ----

    override fun homeEntry(): SourceWebEntry = buildWebEntry(
        url = ZymkSite.HOME,
        label = WEB_LABEL_HOME
    )

    /** 官网搜索页 `sort/all.html#<encoded>`（官网脚本客户端过滤）；空白查询安全回退官网首页。 */
    override fun searchEntry(query: String): SourceWebEntry {
        val keyword = query.trim()
        return if (keyword.isEmpty()) {
            buildWebEntry(url = ZymkSite.HOME, label = WEB_LABEL_HOME)
        } else {
            buildWebEntry(url = ZymkSite.officialSearch(keyword), label = WEB_LABEL_SEARCH)
        }
    }

    /** 作品页 `https://www.zymk.cn/{zymkId}/`；ref 非法/非本来源时安全回退官网首页。 */
    override fun workEntry(ref: WorkRef): SourceWebEntry {
        if (!isOwnWorkRef(ref)) {
            return buildWebEntry(url = ZymkSite.HOME, label = WEB_LABEL_HOME)
        }
        return buildWebEntry(url = ZymkSite.detail(ref.remoteId), label = WEB_LABEL_WORK)
    }

    /**
     * 章节页 `https://www.zymk.cn/{comicId}/{chapterId}.html`（chapterId = zymk 章节 id；
     * WebView 内跟随官网 301 到 kanman 阅读页）。章节 id 非法回退作品页，作品/来源非法回退首页。
     */
    override fun chapterEntry(ref: ChapterRef): SourceWebEntry {
        if (!isOwnWorkRef(ref.workRef)) {
            return buildWebEntry(url = ZymkSite.HOME, label = WEB_LABEL_HOME)
        }
        if (!ZymkSite.isValidId(ref.chapterId)) {
            return buildWebEntry(url = ZymkSite.detail(ref.remoteId), label = WEB_LABEL_WORK)
        }
        return buildWebEntry(
            url = ZymkSite.chapter(ref.remoteId, ref.chapterId),
            label = WEB_LABEL_CHAPTER
        )
    }

    private fun isOwnWorkRef(ref: WorkRef): Boolean =
        ref.sourceId == SOURCE_ID && ZymkSite.isValidId(ref.remoteId)

    private fun buildWebEntry(url: String, label: String): SourceWebEntry {
        val entry = SourceWebEntry(
            url = url,
            allowedHosts = WEB_ALLOWED_HOSTS,
            allowHttpHosts = emptySet(),
            label = label
        )
        // 所有入口必须通过共享策略校验（官方域 https / 无 userinfo / 非 http）。
        SourceWebEntryPolicy.validateOrThrow(entry)
        return entry
    }

    private fun validateWorkRef(ref: WorkRef) {
        if (ref.sourceId != SOURCE_ID) {
            throw SourceException(
                message = "作品引用不属于知音漫客来源。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        if (!ZymkSite.isValidId(ref.remoteId)) {
            throw SourceException(
                message = ZymkErrors.invalidId(),
                kind = SourceErrorKind.NOT_FOUND,
                sourceId = SOURCE_ID
            )
        }
    }

    private fun pageFromCursor(cursor: SourceCursor?): Int {
        if (cursor == null) return 1
        val page = cursor.value.trim().toIntOrNull()
        if (page == null || page < 1) {
            throw SourceException(
                message = "搜索页码游标无效，请重新搜索。",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
        return page
    }

    /**
     * 统一错误映射：保留站点中文可读提示，补齐 sourceId/kind；不吞协程取消。
     * - `ZhiyinMankeUnavailableException` -> NOT_FOUND；
     * - `ZhiyinMankeParseException` -> PARSE；
     * - 超时/429/403/网络/5xx -> TIMEOUT/RATE_LIMITED/AUTH_REQUIRED/NETWORK；
     * - 其它 IOException 等交给 [SourceErrorMapper]。
     */
    private fun mapSourceError(error: Throwable, fallback: String): SourceException {
        if (error is CancellationException) throw error
        if (error is SourceException) {
            return if (error.sourceId == SOURCE_ID) {
                error
            } else {
                SourceException(
                    message = SourceErrorMapper.message(error, fallback),
                    kind = error.kind,
                    sourceId = SOURCE_ID,
                    cause = error
                )
            }
        }
        if (error is ZhiyinMankeException) {
            val message = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
            val kind = when {
                error is ZhiyinMankeUnavailableException -> SourceErrorKind.NOT_FOUND
                error is ZhiyinMankeParseException -> SourceErrorKind.PARSE
                message.contains("超时") -> SourceErrorKind.TIMEOUT
                message.contains("HTTP 429") || message.contains("请求过于频繁") ->
                    SourceErrorKind.RATE_LIMITED
                message.contains("HTTP 403") || message.contains("拒绝") ||
                    message.contains("登录") -> SourceErrorKind.AUTH_REQUIRED
                message.contains("HTTP 5") || message.contains("暂时不可用") ||
                    message.contains("网络不可用") || message.contains("连接中断") ||
                    message.contains("网络异常") -> SourceErrorKind.NETWORK
                else -> SourceErrorKind.UNKNOWN
            }
            return if (kind == SourceErrorKind.TIMEOUT) {
                SourceTimeoutException(message = message, sourceId = SOURCE_ID, cause = error)
            } else {
                SourceException(
                    message = message,
                    kind = kind,
                    sourceId = SOURCE_ID,
                    cause = error
                )
            }
        }
        return SourceErrorMapper.map(error, SOURCE_ID, fallback)
    }

    companion object {
        const val SOURCE_ID = "zhiyin_manke"
        const val SOURCE_NAME = "知音漫客"

        const val EXTRA_OFFICIAL_URL = "officialUrl"
        const val EXTRA_LATEST_CHAPTER = "latestChapter"
        const val EXTRA_LATEST_CHAPTER_URL = "latestChapterUrl"
        const val EXTRA_UPDATE_NOTE = "updateNote"
        const val EXTRA_UPDATE_TIME = "updateTime"
        const val EXTRA_SCORE = "score"
        const val EXTRA_RATING_COUNT = "ratingCount"

        /** WebEntry 主框架白名单：zymk.cn 与同集团阅读域 kanman.com（均含子域），https only。 */
        val WEB_ALLOWED_HOSTS: Set<String> = setOf("zymk.cn", "kanman.com")
        const val WEB_LABEL_HOME = "知音漫客官网"
        const val WEB_LABEL_SEARCH = "知音漫客官网搜索"
        const val WEB_LABEL_WORK = "知音漫客作品页"
        const val WEB_LABEL_CHAPTER = "知音漫客章节页"
    }
}

/**
 * 适配器依赖的站点后端（可注入，便于离线单测）。
 * 默认实现直接复用现有 [ZymkClient] 与 [ZymkComicReaderSource]；不引入额外网络/缓存层。
 */
interface ZymkSourceGateway {
    suspend fun search(query: String, page: Int): ZymkSearchPage

    suspend fun detail(id: String): ZymkDetail

    fun readerSource(comicId: String): ComicReaderSource
}

private class DefaultZymkSourceGateway(
    private val client: ZymkClient = ZymkClient()
) : ZymkSourceGateway {
    override suspend fun search(query: String, page: Int): ZymkSearchPage =
        client.search(query, page)

    override suspend fun detail(id: String): ZymkDetail = client.detail(id)

    override fun readerSource(comicId: String): ComicReaderSource =
        ZymkComicReaderSource(comicId = comicId)
}
