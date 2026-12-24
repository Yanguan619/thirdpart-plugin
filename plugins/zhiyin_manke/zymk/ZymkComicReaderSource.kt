package com.dsh.vbz.plugin.zymk

import com.dsh.vbz.plugin.comic.ComicChapter
import com.dsh.vbz.plugin.comic.ComicPage
import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.comic.ComicReaderPolicy
import com.dsh.vbz.plugin.comic.ComicReaderSource
import kotlinx.coroutines.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * 知音漫客 / kanman 的共享原生阅读数据源。
 *
 * - 章节图片只在用户选中章节后按需拉取（loadPages 只请求当前章图片地址，不预取下一章）；
 * - 锁定章节即使被误传入也会立即拒绝，不请求任何接口/图片（共享阅读器本身也不会对
 *   `locked = true` 调用 loadPages）；
 * - 图片字节由共享阅读器内存 LRU 缓存，本类不写磁盘/数据库/书架/备份；
 * - 图片链接 auth_key 约 1 小时过期：遇 403/404/410 时按需重新获取该章图片列表并重试一次。
 */
class ZymkComicReaderSource(
    private val comicId: String,
    private val client: ZymkReaderClient = ZymkReaderClient()
) : ComicReaderSource {
    private val chapterById = ConcurrentHashMap<String, ComicChapter>()
    private val chapterIdByPageUrl = ConcurrentHashMap<String, String>()

    override suspend fun loadPages(chapter: ComicChapter): List<ComicPage> {
        if (chapter.locked) {
            throw ComicReaderException(ComicReaderPolicy.lockMessage(chapter))
        }
        if (!ZymkSite.isValidId(chapter.id)) {
            throw ComicReaderException(ZymkErrors.invalidChapterId())
        }
        val ref = try {
            client.resolveChapter(comicId, chapter.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw toComicException(e, ZymkErrors.chapterRedirectFailed())
        }
        val content = try {
            client.loadChapterContent(ref)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw toComicException(e, ZymkErrors.chapterFormat())
        }
        if (content.locked) {
            throw ComicReaderException(content.lockReason ?: ZymkErrors.chapterLocked())
        }
        if (content.imageUrls.isEmpty()) {
            throw ComicReaderException(ZymkErrors.chapterImagesEmpty())
        }
        val pages = content.imageUrls.mapIndexed { index, url ->
            ComicPage(index = index, url = url)
        }
        chapterById[chapter.id] = chapter
        pages.forEach { page -> chapterIdByPageUrl[page.url] = chapter.id }
        return pages
    }

    override suspend fun loadPageImage(page: ComicPage): ByteArray {
        val url = ZymkSite.normalizeChapterImageUrl(page.url)
            ?: throw ComicReaderException(ZymkErrors.chapterImagesInvalid())
        return try {
            client.fetchImage(url)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ZymkImageExpiredException) {
            if (!e.refreshable) {
                throw ComicReaderException(e.message ?: ZymkErrors.imageHttp(403), e)
            }
            // 图片签名过期/节点切换：重新取当前章图片列表，按相同页序重试一次；不循环重试。
            val refreshedUrl = refreshPageUrl(page)
            if (refreshedUrl != null && refreshedUrl != url) {
                try {
                    client.fetchImage(refreshedUrl)
                } catch (e2: CancellationException) {
                    throw e2
                } catch (e2: Exception) {
                    throw toComicException(e2, e.message ?: ZymkErrors.imageHttp(403))
                }
            } else {
                throw ComicReaderException(e.message ?: ZymkErrors.imageHttp(403), e)
            }
        } catch (e: Exception) {
            throw toComicException(e, ZymkErrors.imageFormat())
        }
    }

    private suspend fun refreshPageUrl(page: ComicPage): String? {
        val chapterId = chapterIdByPageUrl[page.url] ?: return null
        val chapter = chapterById[chapterId] ?: return null
        return try {
            val fresh = loadPages(chapter)
            fresh.firstOrNull { it.index == page.index }?.url
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun toComicException(error: Throwable, fallback: String): ComicReaderException {
        if (error is ComicReaderException) return error
        val message = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
        return ComicReaderException(message, error)
    }
}
