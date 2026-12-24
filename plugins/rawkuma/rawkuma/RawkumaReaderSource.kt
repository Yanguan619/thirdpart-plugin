package com.dsh.vbz.plugin.rawkuma

import com.dsh.vbz.plugin.comic.ComicChapter
import com.dsh.vbz.plugin.comic.ComicPage
import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.comic.ComicReaderSource

class RawkumaReaderSource(
    private val remote: RawkumaReaderRemote,
    private val slug: String
) : ComicReaderSource {
    override suspend fun loadPages(chapter: ComicChapter): List<ComicPage> {
        val chapterId = RawkumaSite.normalizeChapterId(chapter.id)
            ?: throw ComicReaderException("Rawkuma 章节编号无效")
        val content = try {
            remote.chapterContent(slug, chapterId)
        } catch (e: RawkumaException) {
            throw ComicReaderException(e.message ?: "Rawkuma 章节加载失败", e)
        }
        if (content.locked) {
            throw ComicReaderException(content.lockReason ?: RawkumaParser.LOCK_REASON)
        }
        if (content.imageUrls.isEmpty()) {
            throw ComicReaderException("Rawkuma 章节未返回公开图片")
        }
        val headers = mapOf("Referer" to RawkumaSite.chapterUrl(slug, chapterId))
        return content.imageUrls.mapIndexed { index, rawUrl ->
            val url = RawkumaSite.normalizeImageUrl(rawUrl)
                ?: throw ComicReaderException("Rawkuma 返回了非官方图片地址")
            ComicPage(index = index, url = url, headers = headers)
        }
    }

    override suspend fun loadPageImage(page: ComicPage): ByteArray {
        val url = RawkumaSite.normalizeImageUrl(page.url)
            ?: throw ComicReaderException("Rawkuma 图片地址无效")
        val bytes = try {
            remote.imageBytes(url, page.headers)
        } catch (e: RawkumaException) {
            throw ComicReaderException(e.message ?: "Rawkuma 图片加载失败", e)
        }
        if (bytes.isEmpty()) throw ComicReaderException("Rawkuma 图片内容为空")
        return bytes
    }
}
