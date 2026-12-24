package com.dsh.vbz.plugin.bilibilimanga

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
import com.dsh.vbz.source.api.WorkDetail
import com.dsh.vbz.source.api.WebEntrySource
import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.SourceWebEntryPolicy
import com.dsh.vbz.source.api.WorkRef
import com.dsh.vbz.source.api.WorkSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

/**
 * 哔哩哔哩漫画自有 Source SPI 适配器。
 *
 * 只做现有 Client/Parser/ReaderSource 的编排与映射，不重写签名、解密或图片阅读逻辑：
 * - 搜索游标是稳定页码字符串；
 * - 详情与目录共享短缓存并合并并发的同一作品请求；
 * - 章节 id 与 [BilibiliMangaReaderSource] 的 `chapter.id` 对齐；
 * - 锁定章节保持 locked=true，未知锁定字段按锁定处理；
 * - 登录、付费、验证码仍由站点现有应用内 WebView 承担，SPI 不读取或共享 WebView Cookie。
 */
class BilibiliMangaSource(
    private val client: BilibiliMangaClient,
    private val clock: () -> Long = { System.currentTimeMillis() }
) : SearchSource, DetailSource, ChapterSource, PageSource, WebEntrySource {

    constructor() : this(BilibiliMangaClient())

    override val metadata: SourceMetadata = SourceMetadata(
        id = SOURCE_ID,
        name = "哔哩哔哩漫画",
        capabilities = setOf(
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.PAGES
        )
    )

    /** 官方网页入口只用于登录/付费/验证码/已锁与已购章节/官网兜底，不用于公开免费章节阅读预览。 */
    override fun homeEntry(): SourceWebEntry? =
        webEntry(BilibiliMangaSite.HOME, "哔哩哔哩漫画官网")

    override fun searchEntry(query: String): SourceWebEntry? =
        webEntry(BilibiliMangaSite.searchUrl(query), "哔哩哔哩漫画搜索")

    override fun workEntry(ref: WorkRef): SourceWebEntry? {
        if (ref.sourceId != SOURCE_ID || !isValidNumericId(ref.remoteId)) return null
        return webEntry(BilibiliMangaSite.detailUrl(ref.remoteId), "哔哩哔哩漫画作品")
    }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        if (ref.sourceId != SOURCE_ID || !isValidNumericId(ref.remoteId)) return null
        if (!isValidNumericId(ref.chapterId)) {
            // 章节 id 非法时不拼任意路径，回退到同一作品的官方详情页。
            return workEntry(ref.workRef)
        }
        return webEntry(
            BilibiliMangaSite.chapterUrl(ref.remoteId, ref.chapterId),
            "哔哩哔哩漫画章节"
        )
    }

    private fun webEntry(url: String, label: String): SourceWebEntry? {
        val entry = SourceWebEntry(
            url = url,
            allowedHosts = OFFICIAL_HOSTS,
            allowHttpHosts = emptySet(),
            label = label
        )
        return entry.takeIf { SourceWebEntryPolicy.validate(it) }
    }

    private fun isValidNumericId(value: String): Boolean =
        value.isNotEmpty() && value.all { it in '0'..'9' }

    private class DetailEntry(val detail: BilibiliMangaDetail, val fetchedAt: Long)

    private val detailLock = Mutex()
    private val detailCache = mutableMapOf<String, DetailEntry>()
    private val detailInFlight = mutableMapOf<String, CompletableDeferred<BilibiliMangaDetail>>()

    override suspend fun search(query: String, cursor: SourceCursor?): SourcePage<WorkSummary> {
        val page = parseSearchCursor(cursor)
        val result = call {
            client.search(query, page)
        }
        val hasNext = result.totalPages > page ||
            (result.totalPages <= 0 &&
                result.results.size >= SEARCH_PAGE_SIZE &&
                result.total > page * SEARCH_PAGE_SIZE)
        return SourcePage(
            items = result.results.map { it.toWorkSummary() },
            nextCursor = if (hasNext) SourceCursor((page + 1).toString()) else null
        )
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        ensureRef(ref)
        val detail = detailCached(ref.remoteId)
        return detail.toWorkDetail(ref)
    }

    override suspend fun chapters(ref: WorkRef, cursor: SourceCursor?): SourcePage<ChapterSummary> {
        ensureRef(ref)
        if (cursor != null) {
            throw SourceException(
                message = "章节目录不支持翻页，请勿传入游标。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        val detail = detailCached(ref.remoteId)
        val items = detail.chapters.mapIndexed { index, chapter ->
            ChapterSummary(
                ref = ChapterRef(
                    sourceId = SOURCE_ID,
                    remoteId = ref.remoteId,
                    chapterId = chapter.id
                ),
                title = chapter.title,
                index = index,
                locked = chapter.isPaywalled,
                lockReason = chapter.lockReason(),
                publishedAt = chapter.publishedAt.trim().takeIf { it.isNotEmpty() }
            )
        }
        return SourcePage(items = items, nextCursor = null)
    }

    override suspend fun readerSource(ref: WorkRef): ComicReaderSource {
        ensureRef(ref)
        val detail = detailCached(ref.remoteId)
        return BilibiliMangaReaderSource(client, detail.chapters)
    }

    private fun parseSearchCursor(cursor: SourceCursor?): Int {
        if (cursor == null) return 1
        val page = cursor.value.trim().toIntOrNull()
        if (page == null || page < 1) {
            throw SourceException(
                message = "搜索游标无效，请重新搜索。",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
        return page
    }

    private fun ensureRef(ref: WorkRef) {
        if (ref.sourceId != SOURCE_ID) {
            throw SourceException(
                message = "来源不匹配：${ref.sourceId}",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
    }

    /**
     * 同一作品的 Detail/Chapter/PageSource 共享短缓存，并合并并发 in-flight 请求，
     * 避免 LoadWorkDetailUseCase 并发加载详情和目录时重复请求 ComicDetail。
     */
    private suspend fun detailCached(comicId: String): BilibiliMangaDetail {
        var cached: BilibiliMangaDetail? = null
        var promise: CompletableDeferred<BilibiliMangaDetail>? = null
        var owner = false
        detailLock.withLock {
            val entry = detailCache[comicId]
            if (entry != null && clock() - entry.fetchedAt <= DETAIL_CACHE_TTL_MS) {
                cached = entry.detail
                return@withLock
            }
            val existing = detailInFlight[comicId]
            if (existing != null) {
                promise = existing
                return@withLock
            }
            val created = CompletableDeferred<BilibiliMangaDetail>()
            detailInFlight[comicId] = created
            promise = created
            owner = true
        }
        cached?.let { return it }
        val pending = promise
            ?: throw SourceException("无法加载作品详情，请稍后重试。", SourceErrorKind.UNKNOWN, SOURCE_ID)
        if (!owner) return pending.await()
        return try {
            val detail = call { client.detail(comicId) }
            detailLock.withLock {
                detailCache[comicId] = DetailEntry(detail, clock())
                detailInFlight.remove(comicId)
            }
            pending.complete(detail)
            detail
        } catch (e: CancellationException) {
            detailLock.withLock { detailInFlight.remove(comicId) }
            pending.completeExceptionally(e)
            throw e
        } catch (e: Throwable) {
            detailLock.withLock { detailInFlight.remove(comicId) }
            pending.completeExceptionally(e)
            throw e
        }
    }

    private suspend fun <T> call(block: suspend () -> T): T {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SourceException) {
            throw e
        } catch (e: BilibiliMangaParseException) {
            throw SourceException(
                message = e.message?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "官方数据解析失败，请稍后重试。",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID,
                cause = e
            )
        } catch (e: BilibiliMangaException) {
            val message = e.message?.trim()?.takeIf { it.isNotEmpty() }
                ?: "加载失败，请稍后重试。"
            throw SourceException(
                message = message,
                kind = kindOf(message),
                sourceId = SOURCE_ID,
                cause = e
            )
        } catch (e: IOException) {
            throw SourceErrorMapper.map(e, SOURCE_ID)
        } catch (e: Exception) {
            throw SourceErrorMapper.map(e, SOURCE_ID)
        }
    }

    private fun kindOf(message: String): SourceErrorKind = when {
        message.contains("HTTP 429") ||
            message.contains("限制了请求") ||
            message.contains("过于频繁") -> SourceErrorKind.RATE_LIMITED
        message.contains("验证") ||
            message.contains("登录或付费") ||
            message.contains("需要登录") -> SourceErrorKind.AUTH_REQUIRED
        message.contains("不存在") || message.contains("已下架") -> SourceErrorKind.NOT_FOUND
        message.contains("无法解析") ||
            message.contains("解密") ||
            message.contains("无效") ||
            message.contains("空内容") ||
            message.contains("格式") -> SourceErrorKind.PARSE
        message.contains("无法连接") ||
            message.contains("检查网络") ||
            message.contains("网络") -> SourceErrorKind.NETWORK
        else -> SourceErrorKind.UNKNOWN
    }

    private fun BilibiliMangaSummary.toWorkSummary(): WorkSummary = WorkSummary(
        ref = WorkRef(SOURCE_ID, id),
        title = title,
        author = author.trim().takeIf { it.isNotEmpty() },
        coverUrl = coverUrl,
        description = null,
        status = isFinished.statusText(),
        tags = genres
    )

    private fun BilibiliMangaDetail.toWorkDetail(ref: WorkRef): WorkDetail = WorkDetail(
        ref = ref,
        title = title,
        author = author.trim().takeIf { it.isNotEmpty() },
        coverUrl = coverUrl,
        description = description,
        status = isFinished.statusText(),
        tags = genres,
        chapterCount = chapters.size,
        extra = mapOf("officialUrl" to BilibiliMangaSite.detailUrl(id))
    )

    private fun BilibiliMangaChapter.lockReason(): String? = when {
        !isPaywalled -> null
        isLocked == null || isInFree == null ->
            "章节权限信息不完整，已按锁定处理，请在应用内官网查看。"
        else -> "本章需要登录或购买后阅读，请在应用内官网完成登录/购买。"
    }

    private fun Boolean?.statusText(): String? = when (this) {
        true -> "已完结"
        false -> "连载中"
        null -> null
    }

    companion object {
        const val SOURCE_ID = "bilibili_manga"
        private const val SEARCH_PAGE_SIZE = 15
        private const val DETAIL_CACHE_TTL_MS = 60_000L

        /** 与 BilibiliMangaWebPolicy 一致：bilibili.com 及其子域；不含 passport.biligame.com。 */
        private val OFFICIAL_HOSTS = setOf("bilibili.com")
    }
}
