package com.dsh.vbz.plugin.kuaikan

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
import com.dsh.vbz.source.api.SourceWebEntry
import com.dsh.vbz.source.api.SourceWebEntryPolicy
import com.dsh.vbz.source.api.WebEntrySource
import com.dsh.vbz.source.api.WorkDetail
import com.dsh.vbz.source.api.WorkRef
import com.dsh.vbz.source.api.WorkSummary
import kotlinx.coroutines.CancellationException

/**
 * 快看漫画对自有 Source SPI（com.dsh.vbz.source.api）的适配器。
 *
 * 只做数据获取与映射：
 * - 搜索复用现有 [KuaikanClient.search]（公开 suggest，无分页）；
 * - 详情/目录复用 [KuaikanClient.catalog]，目录仅公开接口第 1 页，hasMorePages 时
 *   通过 [SourcePage.note] 提示完整目录见官网；
 * - 章节锁定判定复用 [KuaikanChapters.fromCatalog]，与现有 UI 一致；
 * - 页面能力直接返回现有 [KuaikanComicReaderSource]，不复制 Nuxt/图片解析逻辑。
 * - WebEntry 只用于登录/付费/验证码/已锁章节与官网兜底，不承载公开章节阅读预览；
 *   所有入口 URL 经 [SourceWebEntryPolicy.validate] 校验。
 *
 * 不修改现有客户端、解析器、UI、共享阅读器或注册表；不携带 Cookie/账号态，
 * 登录/付费/验证码仍由现有应用内官方 WebView 处理。
 */
class KuaikanSource(
    private val searchLoader: suspend (String) -> List<KuaikanSearchHit> =
        KuaikanSourceDefaults.searchLoader,
    private val catalogLoader: suspend (Long) -> KuaikanCatalog =
        KuaikanSourceDefaults.catalogLoader,
    private val readerSourceProvider: () -> KuaikanComicReaderSource =
        KuaikanSourceDefaults.readerSourceProvider
) : SearchSource, DetailSource, ChapterSource, PageSource, WebEntrySource {

    override val metadata: SourceMetadata = SourceMetadata(
        id = SOURCE_ID,
        name = "快看漫画",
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
    ): SourcePage<WorkSummary> {
        val keyword = query.trim()
        if (keyword.isEmpty()) {
            return SourcePage(items = emptyList(), nextCursor = null)
        }
        return guardSource("搜索失败，请稍后重试") {
            val hits = searchLoader(keyword)
            val items = hits.asSequence()
                .filter { it.topicId > 0L && it.title.isNotBlank() }
                .map { hit ->
                    WorkSummary(
                        ref = WorkRef(SOURCE_ID, hit.topicId.toString()),
                        title = hit.title.trim(),
                        author = hit.author?.trim()?.takeIf { it.isNotEmpty() },
                        coverUrl = hit.coverImageUrl?.trim()?.takeIf { it.isNotEmpty() },
                        description = null,
                        status = null,
                        tags = emptyList()
                    )
                }
                .toList()
            SourcePage(items = items, nextCursor = null)
        }
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        return guardSource("作品详情加载失败，请稍后重试") {
            val topicId = topicIdOf(ref)
            val catalog = catalogLoader(topicId)
            val topic = catalog.topic
            val extra = buildMap {
                put("status", topic.status)
                put("officialUrl", KuaikanSite.topicListUrl(topicId))
                topic.signingStatus.trim().takeIf { it.isNotEmpty() }?.let {
                    put("signingStatus", it)
                }
                topic.catalogUpdateRemind.trim().takeIf { it.isNotEmpty() }?.let {
                    put("catalogUpdateRemind", it)
                }
                topic.updateRemind.trim().takeIf { it.isNotEmpty() }?.let {
                    put("updateRemind", it)
                }
                put("vipExclusive", topic.vipExclusive.toString())
                put("isFree", topic.isFree.toString())
            }
            WorkDetail(
                ref = ref,
                title = topic.title.trim().ifBlank { "未命名作品" },
                author = topic.authorLabel?.trim()?.takeIf { it.isNotEmpty() },
                coverUrl = topic.coverImageUrl.trim().takeIf { it.isNotEmpty() },
                description = topic.description.trim(),
                status = topic.statusLabel,
                tags = emptyList(),
                chapterCount = topic.comicCount,
                extra = extra
            )
        }
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> {
        return guardSource("目录加载失败，请稍后重试") {
            val topicId = topicIdOf(ref)
            val catalog = catalogLoader(topicId)
            val chapters = KuaikanChapters.fromCatalog(catalog.episodes)
            val items = chapters.mapIndexed { index, chapter ->
                ChapterSummary(
                    ref = ref.chapterRef(chapter.id),
                    title = chapter.title,
                    index = index,
                    locked = chapter.locked,
                    lockReason = chapter.lockReason
                )
            }
            SourcePage(
                items = items,
                nextCursor = null,
                note = if (catalog.hasMorePages) PARTIAL_CATALOG_NOTE else null
            )
        }
    }

    override suspend fun readerSource(ref: WorkRef): ComicReaderSource {
        topicIdOf(ref)
        return readerSourceProvider()
    }

    override fun homeEntry(): SourceWebEntry? =
        webEntry(KuaikanSite.HOME_URL, "快看漫画首页")

    /**
     * 快看没有已验证的官方 HTML 搜索页（www/m 的 /search 返回 JSON），
     * 因此不伪造搜索 URL，统一回退官网首页，由用户在官方页面内搜索。
     */
    override fun searchEntry(query: String): SourceWebEntry? = homeEntry()

    override fun workEntry(ref: WorkRef): SourceWebEntry? {
        if (ref.sourceId != SOURCE_ID) return homeEntry()
        val topicId = ref.remoteId.toLongOrNull()?.takeIf { it > 0L }
            ?: return homeEntry()
        return webEntry(KuaikanSite.topicListUrl(topicId), "快看漫画作品页")
    }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        if (ref.sourceId != SOURCE_ID) return homeEntry()
        val chapterId = ref.chapterId.toLongOrNull()?.takeIf { it > 0L }
            ?: return workEntry(ref.workRef)
        return webEntry(KuaikanSite.comicUrl(chapterId), "快看漫画章节页")
    }

    private fun webEntry(url: String, label: String): SourceWebEntry? {
        val entry = SourceWebEntry(
            url = url,
            allowedHosts = ALLOWED_WEB_HOSTS,
            allowHttpHosts = emptySet(),
            label = label
        )
        return if (SourceWebEntryPolicy.validate(entry)) entry else null
    }

    private fun topicIdOf(ref: WorkRef): Long {
        if (ref.sourceId != SOURCE_ID) {
            throw SourceException(
                message = "来源不匹配：${ref.sourceId}",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = SOURCE_ID
            )
        }
        return ref.remoteId.toLongOrNull()?.takeIf { it > 0L }
            ?: throw SourceException(
                message = "作品 ID 无效",
                kind = SourceErrorKind.NOT_FOUND,
                sourceId = SOURCE_ID
            )
    }

    private suspend fun <T> guardSource(
        fallback: String,
        block: suspend () -> T
    ): T {
        return try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: SourceException) {
            throw e
        } catch (e: KuaikanParseException) {
            throw SourceException(
                message = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallback,
                kind = SourceErrorKind.PARSE,
                sourceId = SOURCE_ID,
                cause = e
            )
        } catch (e: KuaikanException) {
            throw SourceException(
                message = e.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallback,
                kind = kindOf(e),
                sourceId = SOURCE_ID,
                cause = e
            )
        } catch (e: Exception) {
            throw SourceErrorMapper.map(e, sourceId = SOURCE_ID, fallback = fallback)
        }
    }

    private fun kindOf(error: KuaikanException): SourceErrorKind {
        val message = error.message.orEmpty()
        return when {
            message.contains("超时") -> SourceErrorKind.TIMEOUT
            message.contains("频繁") || message.contains("HTTP 429") -> SourceErrorKind.RATE_LIMITED
            message.contains("网络") || message.contains("连接") -> SourceErrorKind.NETWORK
            message.contains("HTTP 403") || message.contains("拒绝") ->
                SourceErrorKind.AUTH_REQUIRED
            else -> SourceErrorKind.UNKNOWN
        }
    }

    private companion object {
        const val SOURCE_ID = "kuaikan"
        const val PARTIAL_CATALOG_NOTE = "仅第 1 页目录，完整目录见官网"
        val ALLOWED_WEB_HOSTS = setOf("kuaikanmanhua.com")
    }
}

private object KuaikanSourceDefaults {
    private val client by lazy { KuaikanClient() }

    val searchLoader: suspend (String) -> List<KuaikanSearchHit> = { query ->
        client.search(query)
    }

    val catalogLoader: suspend (Long) -> KuaikanCatalog = { topicId ->
        client.catalog(topicId)
    }

    val readerSourceProvider: () -> KuaikanComicReaderSource = {
        KuaikanComicReaderSource()
    }
}
