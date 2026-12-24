package com.dsh.vbz.plugin.mihon

import com.dsh.vbz.source.api.ChapterRef
import com.dsh.vbz.source.api.ChapterSource
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.DetailSource
import com.dsh.vbz.source.api.SearchSource
import com.dsh.vbz.source.api.SearchTimeoutPolicy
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
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.source.Source as MihonSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.SManga as MihonManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * CopyManga 的受限 Mihon API 1.6 APK 适配器。
 *
 * - 搜索、详情和目录由用户主动导入的 CopyManga 扩展提供；
 * - 扩展不返回逐章锁定标记，因此目录全部标为 locked，只打开官方 WebView；
 * - 不请求 getPageList，避免误触登录、付费或已锁章节；
 * - 不把扩展对象、Cookie 或账号态放入 WorkRef/ChapterRef。
 */
class CopyMangaMihonSource(
    private val sourceProvider: () -> MihonSource = {
        MihonApkRuntime.source(MihonHostRuntime.requireApplication())
    },
    private val clock: () -> Long = System::currentTimeMillis,
    private val cacheTtlMillis: Long = WORK_CACHE_TTL_MILLIS
) : SearchSource, DetailSource, ChapterSource, WebEntrySource, SearchTimeoutPolicy {
    override val metadata: SourceMetadata = SourceMetadata(
        id = SOURCE_ID,
        name = SOURCE_NAME,
        capabilities = setOf(
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS
        )
    )

    override val searchTimeoutMillis: Long = SEARCH_TIMEOUT_MILLIS

    private data class CachedWork(
        val detail: WorkDetail,
        val chapters: List<ChapterSummary>,
        val loadedAtMillis: Long
    )

    private val workLock = Mutex()
    private val workCache = object : LinkedHashMap<String, CachedWork>(8, 0.75f, true) {
        override fun removeEldestEntry(
            eldest: MutableMap.MutableEntry<String, CachedWork>?
        ): Boolean = size > MAX_WORK_CACHE_ENTRIES
    }

    override suspend fun search(
        query: String,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        val keyword = normalizeQuery(query)
        if (keyword.isEmpty()) return SourcePage(emptyList())
        val page = pageOf(cursor)
        val extension = extension()
        return try {
            // 传空 filters：NanoSource 会用 FilterCache.snapshot 构建默认筛选，
            // 避免每次搜索额外发起 theme/comic/count 请求，也不改变搜索参数。
            val result = extension.getSearchManga(
                page,
                keyword,
                FilterList()
            )
            val items = result.mangas.asSequence()
                .mapNotNull(::toSummary)
                .distinctBy { it.ref }
                .toList()
            SourcePage(
                items = items,
                nextCursor = nextCursor(page, result.hasNextPage)
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isNoResultMessage(e.message)) {
                SourcePage(emptyList())
            } else {
                throw mapError(e, "拷贝漫画搜索失败，请稍后重试")
            }
        }
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        val remoteId = requireWorkId(ref)
        return try {
            loadWork(remoteId).detail
        } catch (e: Exception) {
            throw mapError(e, "拷贝漫画作品详情加载失败，请稍后重试")
        }
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> {
        if (cursor != null) {
            throw SourceException(
                message = "拷贝漫画目录一次返回完整列表，不支持翻页",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        val remoteId = requireWorkId(ref)
        return try {
            SourcePage(
                items = loadWork(remoteId).chapters,
                note = LOCK_POLICY_NOTE
            )
        } catch (e: Exception) {
            throw mapError(e, "拷贝漫画章节目录加载失败，请稍后重试")
        }
    }

    override fun homeEntry(): SourceWebEntry? =
        webEntry(HOME_URL, "拷贝漫画官方页面")

    override fun searchEntry(query: String): SourceWebEntry? = homeEntry()

    override fun workEntry(ref: WorkRef): SourceWebEntry? {
        val remoteId = runCatching { requireWorkId(ref) }.getOrNull() ?: return homeEntry()
        return runCatching {
            val manga = MihonManga.create().apply { url = remoteId }
            val extension = sourceProvider() as? eu.kanade.tachiyomi.source.online.HttpSource
                ?: return@runCatching null
            webEntry(extension.getMangaUrl(manga), "拷贝漫画作品页")
        }.getOrNull() ?: homeEntry()
    }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        if (ref.sourceId != SOURCE_ID) return homeEntry()
        val chapterId = ref.chapterId.trim().takeIf(::isSafeChapterId) ?: return homeEntry()
        return runCatching {
            val chapter = eu.kanade.tachiyomi.source.model.SChapter.create().apply {
                url = chapterId
            }
            val extension = sourceProvider() as? eu.kanade.tachiyomi.source.online.HttpSource
                ?: return@runCatching null
            webEntry(extension.getChapterUrl(chapter), "拷贝漫画章节页")
        }.getOrNull() ?: homeEntry()
    }

    private suspend fun loadWork(remoteId: String): CachedWork {
        val now = clock()
        synchronized(workCache) {
            workCache[remoteId]
                ?.takeIf { now - it.loadedAtMillis in 0..cacheTtlMillis }
                ?.let { return it }
        }
        return workLock.withLock {
            val refreshedNow = clock()
            synchronized(workCache) {
                workCache[remoteId]
                    ?.takeIf { refreshedNow - it.loadedAtMillis in 0..cacheTtlMillis }
                    ?.let { return@withLock it }
            }
            val extension = extension()
            val manga = MihonManga.create().apply { url = remoteId }
            val update = extension.getMangaUpdate(
                manga = manga,
                chapters = emptyList(),
                fetchDetails = true,
                fetchChapters = true
            )
            val chapters = mapChapters(remoteId, update)
            val detail = mapDetail(remoteId, update, chapters.size)
            CachedWork(detail, chapters, refreshedNow).also { loaded ->
                synchronized(workCache) {
                    workCache[remoteId] = loaded
                }
            }
        }
    }

    private fun mapDetail(
        remoteId: String,
        update: SMangaUpdate,
        chapterCount: Int
    ): WorkDetail {
        val manga = update.manga
        return WorkDetail(
            ref = WorkRef(SOURCE_ID, remoteId),
            title = manga.title.trim().ifBlank { "未命名作品" },
            author = manga.author?.trim()?.takeIf { it.isNotEmpty() },
            coverUrl = manga.thumbnail_url?.trim()?.takeIf { it.isNotEmpty() },
            description = manga.description.orEmpty().trim(),
            status = statusLabel(manga.status),
            tags = tagsOf(manga),
            chapterCount = chapterCount
        )
    }

    private fun mapChapters(
        remoteId: String,
        update: SMangaUpdate
    ): List<ChapterSummary> {
        val chapterItems = update.chapters
            .asSequence()
            .mapNotNull { chapter ->
                val id = chapter.url.trim().takeIf(::isSafeChapterId) ?: return@mapNotNull null
                id to chapter.name.trim()
            }
            .distinctBy { it.first }
            .toList()
        return chapterItems.mapIndexed { index, (chapterId, rawTitle) ->
            ChapterSummary(
                ref = WorkRef(SOURCE_ID, remoteId).chapterRef(chapterId),
                title = rawTitle.ifBlank { "第 ${index + 1} 章" },
                index = index,
                locked = true,
                lockReason = LOCK_REASON
            )
        }
    }

    private fun toSummary(manga: MihonManga): WorkSummary? {
        val remoteId = normalizeWorkId(manga.url) ?: return null
        return WorkSummary(
            ref = WorkRef(SOURCE_ID, remoteId),
            title = manga.title.trim().ifBlank { return null },
            author = manga.author?.trim()?.takeIf { it.isNotEmpty() },
            coverUrl = manga.thumbnail_url?.trim()?.takeIf { it.isNotEmpty() },
            description = manga.description?.trim()?.takeIf { it.isNotEmpty() },
            status = statusLabel(manga.status),
            tags = tagsOf(manga)
        )
    }

    private fun tagsOf(manga: MihonManga): List<String> =
        manga.genre.orEmpty()
            .split(',', '，')
            .map(String::trim)
            .filter(String::isNotEmpty)
            .distinct()

    private fun extension(): MihonSource {
        return try {
            sourceProvider()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw SourceException(
                message = e.message?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "尚未导入可用的 CopyManga APK。",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID,
                cause = e
            )
        }
    }

    private fun requireWorkId(ref: WorkRef): String {
        if (ref.sourceId != SOURCE_ID) {
            throw SourceException(
                message = "作品不属于拷贝漫画",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
        return normalizeWorkId(ref.remoteId)
            ?: throw SourceException(
                message = "拷贝漫画作品编号无效",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
    }

    private fun normalizeWorkId(raw: String): String? {
        val normalized = "/" + raw.trim().trim('/')
        return normalized
            .takeIf { WORK_PATH.matches(it) }
            ?.trimEnd('/')
    }

    private fun normalizeQuery(raw: String): String =
        raw.trim().replace(WHITESPACE, " ").take(MAX_QUERY_LENGTH)

    private fun pageOf(cursor: SourceCursor?): Int {
        if (cursor == null) return 1
        val page = cursor.value.toIntOrNull()?.takeIf { it in 1..MAX_PAGE }
        if (page == null) {
            throw SourceException(
                message = "拷贝漫画页码无效，请重新搜索",
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID
            )
        }
        return page
    }

    private fun nextCursor(page: Int, hasNext: Boolean): SourceCursor? =
        if (hasNext && page < MAX_PAGE) SourceCursor((page + 1).toString()) else null

    private fun webEntry(url: String, label: String): SourceWebEntry? {
        val entry = SourceWebEntry(
            url = url,
            allowedHosts = ALLOWED_WEB_HOSTS,
            allowHttpHosts = emptySet(),
            label = label
        )
        return entry.takeIf(SourceWebEntryPolicy::validate)
    }

    private fun mapError(
        error: Throwable,
        fallback: String
    ): SourceException {
        if (error is CancellationException && error !is TimeoutCancellationException) {
            throw error
        }
        if (error is SourceException) return error
        if (error is MihonApkValidationException) {
            return SourceException(
                message = error.message ?: "CopyManga APK 无法加载",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID,
                cause = error
            )
        }
        if (error is HttpException) {
            val kind = when (error.response.code) {
                401, 403 -> SourceErrorKind.AUTH_REQUIRED
                404, 410 -> SourceErrorKind.NOT_FOUND
                429 -> SourceErrorKind.RATE_LIMITED
                else -> SourceErrorKind.UNKNOWN
            }
            return SourceException(
                message = "拷贝漫画请求失败（HTTP ${error.response.code}）",
                kind = kind,
                sourceId = SOURCE_ID,
                cause = error
            )
        }
        if (error is TimeoutCancellationException ||
            error is SocketTimeoutException ||
            error is InterruptedIOException
        ) {
            return SourceTimeoutException(
                message = "拷贝漫画请求超时，请稍后重试",
                sourceId = SOURCE_ID,
                cause = error
            )
        }
        val kind = when (error) {
            is UnknownHostException, is ConnectException, is IOException ->
                SourceErrorKind.NETWORK
            is IllegalArgumentException, is IllegalStateException ->
                SourceErrorKind.PARSE
            else -> SourceErrorKind.UNKNOWN
        }
        val text = error.message?.trim()?.takeIf { it.isNotEmpty() }
            ?: SourceErrorMapper.message(error, fallback)
        return SourceException(
            message = text,
            kind = kind,
            sourceId = SOURCE_ID,
            cause = error
        )
    }

    private fun isNoResultMessage(message: String?): Boolean {
        val text = message.orEmpty()
        return text.contains("没有找到") || text.contains("未找到")
    }

    private fun statusLabel(status: Int): String? = when (status) {
        MihonManga.ONGOING -> "连载中"
        MihonManga.COMPLETED, MihonManga.PUBLISHING_FINISHED -> "已完结"
        MihonManga.CANCELLED -> "已取消"
        MihonManga.ON_HIATUS -> "休刊中"
        MihonManga.LICENSED -> "已授权"
        else -> null
    }

    private fun isSafeChapterId(value: String): Boolean =
        value.length in 1..MAX_CHAPTER_ID_LENGTH &&
            value.none { it.isISOControl() || it.isWhitespace() } &&
            !value.contains('@') &&
            !value.contains('\\')

    private companion object {
        const val SOURCE_ID = "copymanga"
        const val SOURCE_NAME = "拷贝漫画"
        const val HOME_URL = "https://www.copy3000.com/"
        const val MAX_PAGE = 10_000
        const val MAX_QUERY_LENGTH = 80
        const val MAX_CHAPTER_ID_LENGTH = 300
        // 扩展 NanoSource 客户端自身 callTimeout 为 30s，外层多留 5s 让扩展错误有机会被映射。
        const val SEARCH_TIMEOUT_MILLIS = 35_000L
        const val WORK_CACHE_TTL_MILLIS = 60_000L
        const val MAX_WORK_CACHE_ENTRIES = 8
        const val LOCK_POLICY_NOTE =
            "扩展目录未提供逐章锁定标记；为避免误触登录、付费或已锁章节，阅读统一在应用内官方 WebView 完成。"
        const val LOCK_REASON =
            "当前 APK 目录无法提前证明本章可匿名免费阅读，请在应用内官方 WebView 查看。"

        val WORK_PATH = Regex("^/comic/[A-Za-z0-9_-]{1,200}$")
        val WHITESPACE = Regex("\\s+")
        val ALLOWED_WEB_HOSTS = setOf(
            "mangacopy.com",
            "copy20.com",
            "copy3000.com",
            "copy4000.com",
            "copy5000.com",
            "2026copy.com"
        )
    }
}
