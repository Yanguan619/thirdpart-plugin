package com.dsh.vbz.plugin.legado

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

/**
 * 把单个 Legado 社区书源适配为应用统一来源契约。
 *
 * 只提供文本能力；不声明音频/图片/视频原生能力，避免把第三方规则误标为官方能力。
 * 所有网络请求只走 [LegadoSourceEngine] 的域名白名单与无凭证客户端。
 */
class LegadoSourceAdapter(
    val source: LegadoBookSource,
    transport: LegadoTransport = OkHttpLegadoTransport(
        allowedUrl = { url -> LegadoHostPolicy(source.bookSourceUrl).validate(url) }
    ),
    private val rules: LegadoRuleEngine = LegadoRuleEngine()
) : SearchSource, DetailSource, ChapterSource, TextContentSource, WebEntrySource {
    private val engine = LegadoSourceEngine(source, transport, rules)
    private val allowedHosts = setOfNotNull(
        runCatching { java.net.URI(source.bookSourceUrl).host }.getOrNull()
    )

    override val metadata: SourceMetadata = SourceMetadata(
        id = source.sourceId,
        name = source.bookSourceName,
        capabilities = setOf(
            SourceCapability.SEARCH,
            SourceCapability.DETAIL,
            SourceCapability.CHAPTERS,
            SourceCapability.TEXT_CONTENT
        ),
        mediaKinds = setOf(MediaKind.TEXT)
    )

    override val ref: SourceRef = SourceRef(source.sourceId)

    override suspend fun search(query: String, cursor: SourceCursor?): SourcePage<WorkSummary> {
        val page = cursor?.value?.toIntOrNull() ?: 1
        val keyword = query.trim()
        if (keyword.isEmpty()) return SourcePage(emptyList())
        val works = callEngine("搜索") { engine.search(keyword, page) }
        return SourcePage(
            items = works.map { it.toSummary() },
            note = "第三方 Legado 社区书源：${source.bookSourceName}" +
                if (source.bookSourceGroup.isNotBlank()) "（${source.bookSourceGroup}）" else ""
        )
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        requireRef(ref)
        val url = LegadoSourceEngine.decodeId(ref.remoteId)
            ?: throw SourceException("书源作品地址无效。", SourceErrorKind.PARSE, source.sourceId)
        val work = callEngine("详情") { engine.detail(url) }
        return WorkDetail(
            ref = ref,
            title = work.title,
            author = work.author.takeIf { it.isNotBlank() },
            coverUrl = work.coverUrl.takeIf { it.isNotBlank() },
            description = work.intro,
            tags = buildList {
                if (work.kind.isNotBlank()) add(work.kind)
                if (source.bookSourceGroup.isNotBlank()) add(source.bookSourceGroup)
                add("Legado 社区书源")
            },
            mediaKind = MediaKind.TEXT
        )
    }

    override suspend fun chapters(ref: WorkRef, cursor: SourceCursor?): SourcePage<ChapterSummary> {
        requireRef(ref)
        val url = LegadoSourceEngine.decodeId(ref.remoteId)
            ?: throw SourceException("书源作品地址无效。", SourceErrorKind.PARSE, source.sourceId)
        val chapters = callEngine("目录") { engine.chapters(url) }
        return SourcePage(
            items = chapters.mapIndexed { index, chapter ->
                ChapterSummary(
                    ref = ref.chapterRef(LegadoSourceEngine.encodeId(chapter.url)),
                    title = chapter.title,
                    index = index
                )
            }
        )
    }

    override suspend fun content(ref: ChapterRef): SourceTextContent {
        requireChapterRef(ref)
        val url = LegadoSourceEngine.decodeId(ref.chapterId)
            ?: throw SourceException("书源章节地址无效。", SourceErrorKind.PARSE, source.sourceId)
        val (text, sourceUrl) = callEngine("正文") { engine.content(url) }
        val blocks = text.split(Regex("\\n+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { SourceTextBlock.Paragraph(it) }
        return SourceTextContent(
            title = source.bookSourceName,
            blocks = blocks,
            sourceUrl = sourceUrl
        )
    }

    override fun homeEntry(): SourceWebEntry? = webEntry(source.bookSourceUrl)

    override fun searchEntry(query: String): SourceWebEntry? {
        val template = source.searchUrl.trim()
        if (template.isBlank()) return null
        val url = runCatching {
            rules.resolveRequestUrl(template, source.bookSourceUrl, query, 1)
        }.getOrNull() ?: return null
        return webEntry(url)
    }

    override fun workEntry(ref: WorkRef): SourceWebEntry? {
        val url = LegadoSourceEngine.decodeId(ref.remoteId) ?: return null
        return webEntry(url)
    }

    override fun chapterEntry(ref: ChapterRef): SourceWebEntry? {
        val url = LegadoSourceEngine.decodeId(ref.chapterId) ?: return null
        return webEntry(url)
    }

    private fun webEntry(url: String): SourceWebEntry? {
        if (!LegadoHostPolicy(source.bookSourceUrl).validate(url)) return null
        if (allowedHosts.isEmpty()) return null
        return SourceWebEntry(
            url = url,
            allowedHosts = allowedHosts,
            allowHttpHosts = if (url.startsWith("http://", ignoreCase = true)) {
                allowedHosts
            } else {
                emptySet()
            },
            label = source.bookSourceName
        )
    }

    private fun LegadoWork.toSummary(): WorkSummary = WorkSummary(
        ref = WorkRef(source.sourceId, LegadoSourceEngine.encodeId(bookUrl)),
        title = title,
        author = author.takeIf { it.isNotBlank() },
        coverUrl = coverUrl.takeIf { it.isNotBlank() },
        description = intro.takeIf { it.isNotBlank() },
        tags = listOfNotNull(
            kind.takeIf { it.isNotBlank() },
            lastChapter.takeIf { it.isNotBlank() }
        ),
        mediaKind = MediaKind.TEXT
    )

    private suspend fun <T> callEngine(label: String, block: suspend () -> T): T {
        return try {
            block()
        } catch (e: LegadoRuleException) {
            throw SourceException(
                message = "${label}失败：${e.message.orEmpty()}",
                kind = SourceErrorKind.PARSE,
                sourceId = source.sourceId,
                cause = e
            )
        }
    }

    private fun requireRef(ref: WorkRef) {
        require(ref.sourceId == source.sourceId) { "作品不属于 ${source.sourceId}" }
    }

    private fun requireChapterRef(ref: ChapterRef) {
        require(ref.sourceId == source.sourceId) { "章节不属于 ${source.sourceId}" }
    }
}
