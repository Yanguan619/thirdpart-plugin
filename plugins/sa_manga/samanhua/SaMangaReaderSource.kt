package com.dsh.vbz.plugin.samanhua

import com.dsh.vbz.plugin.comic.ComicChapter
import com.dsh.vbz.plugin.comic.ComicPage
import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.comic.ComicReaderPolicy
import com.dsh.vbz.plugin.comic.ComicReaderSource

/** 原生阅读数据源只需要章节页与图片两个能力；便于用假实现做“不联网”单测。 */
interface SaMangaRemote {
    suspend fun chapterContent(comicId: String, chapterId: String): SaMangaChapterContent

    suspend fun imageBytes(url: String, headers: Map<String, String>): ByteArray
}

/**
 * 飒漫画 -> 共享原生图片阅读器的数据源。
 *
 * 边界：
 * - 只在章节未锁定且用户已点开章节后请求该章 SSR 页与图片；
 * - 锁定章节在入口处直接抛可读错误（不触达 [SaMangaRemote]），共享阅读器也不会调用；
 * - 章节页里若元数据仍显示锁定/不完整，同样不请求图片；
 * - 图片只返回内存字节，不落盘、不写书架；请求头只保留公开 UA，不带 Cookie/Authorization；
 * - 图片地址必须命中官方图源白名单，否则整章停止加载。
 */
class SaMangaReaderSource(
    private val remote: SaMangaRemote,
    private val comicId: String
) : ComicReaderSource {

    override suspend fun loadPages(chapter: ComicChapter): List<ComicPage> {
        if (chapter.locked) {
            throw ComicReaderException(ComicReaderPolicy.lockMessage(chapter))
        }
        val cid = SaMangaSite.normalizeComicId(comicId)
            ?: throw ComicReaderException("作品编号无效，无法加载章节")
        val chid = SaMangaSite.normalizeChapterId(chapter.id)
            ?: throw ComicReaderException("章节编号无效，无法加载章节")
        val content = try {
            remote.chapterContent(cid, chid)
        } catch (e: SaMangaException) {
            throw ComicReaderException(e.message?.takeIf { it.isNotBlank() } ?: "章节页加载失败，请稍后重试", e)
        } catch (e: SaMangaParseException) {
            throw ComicReaderException(e.message?.takeIf { it.isNotBlank() } ?: "章节页解析失败，请稍后重试", e)
        }
        if (content.locked) {
            throw ComicReaderException(
                content.lockReason?.takeIf { it.isNotBlank() }
                    ?: "本章需要登录、购买或解锁后才能在官方页面阅读。"
            )
        }
        if (content.imageUrls.isEmpty()) {
            throw ComicReaderException("本章暂无公开图片页面，可能已下架或需要登录后阅读")
        }
        val invalid = content.imageUrls.firstOrNull { !SaMangaSite.isAllowedImageUrl(it) }
        if (invalid != null) {
            throw ComicReaderException("章节图片地址不在官方图源范围内，已停止加载")
        }
        return content.imageUrls.mapIndexed { index, url ->
            ComicPage(
                index = index,
                url = url,
                headers = mapOf("User-Agent" to SaMangaSite.USER_AGENT)
            )
        }
    }

    override suspend fun loadPageImage(page: ComicPage): ByteArray {
        if (!SaMangaSite.isAllowedImageUrl(page.url)) {
            throw ComicReaderException("图片地址不在官方图源范围内，已停止加载")
        }
        return try {
            remote.imageBytes(page.url, page.headers)
        } catch (e: SaMangaException) {
            throw ComicReaderException(e.message?.takeIf { it.isNotBlank() } ?: "图片加载失败，请重试", e)
        } catch (e: SaMangaParseException) {
            throw ComicReaderException(e.message?.takeIf { it.isNotBlank() } ?: "图片加载失败，请重试", e)
        }
    }
}
