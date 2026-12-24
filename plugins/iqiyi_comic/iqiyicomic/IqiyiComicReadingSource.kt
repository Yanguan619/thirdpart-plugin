package com.dsh.vbz.plugin.iqiyicomic

import com.dsh.vbz.plugin.comic.ComicChapter
import com.dsh.vbz.plugin.comic.ComicPage
import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.comic.ComicReaderSource
import kotlinx.coroutines.CancellationException

/** 原生阅读所需的章节读取/图片下载能力，便于离线单测替换实现。 */
interface IqiyiComicReadingBackend {
    suspend fun read(episodeId: Long): IqiyiComicReadResult
    suspend fun fetchPageImage(page: IqiyiComicPage): ByteArray
}

/**
 * 爱奇艺漫画原生阅读数据源（实现共享 [ComicReaderSource]）。
 *
 * 策略确认：原生阅读只覆盖匿名公开/免费章节；登录、付费、验证码、已购章节
 * 继续在应用内官方 WebView 阅读，不共享 WebView Cookie/token。
 *
 * - loadPages：只对非锁定章节请求 `/read/pcw/1.0/read`；章节 locked=true
 *   或接口返回 authPass != 1 / content 为空时抛 [ComicReaderException]，
 *   不返回任何图片 URL，不加载锁定章节图片；
 * - loadPageImage：统一通过 [IqiyiComicClient.fetchPageImage] 校验图片域、
 *   升级 https、附加 UA/Referer/Accept 头（无 Cookie）并返回字节。
 */
class IqiyiComicReadingSource(
    private val backend: IqiyiComicReadingBackend = IqiyiComicClient()
) : ComicReaderSource {
    override suspend fun loadPages(chapter: ComicChapter): List<ComicPage> {
        if (chapter.locked) {
            throw ComicReaderException(
                chapter.lockReason?.takeIf { it.isNotBlank() }
                    ?: IqiyiComicErrors.locked(chapter.title)
            )
        }
        val episodeId = chapter.id.trim().toLongOrNull()
            ?: throw ComicReaderException("章节 ID 无效，请返回目录重试。")
        val result = try {
            backend.read(episodeId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IqiyiComicLockedException) {
            throw ComicReaderException(
                e.message?.takeIf { it.isNotBlank() } ?: IqiyiComicErrors.locked(chapter.title),
                e
            )
        } catch (e: Exception) {
            throw ComicReaderException(
                e.message?.takeIf { it.isNotBlank() } ?: "章节加载失败，请稍后重试。",
                e
            )
        }
        if (result.locked || result.pages.isEmpty()) {
            throw ComicReaderException(
                result.lockReason?.takeIf { it.isNotBlank() }
                    ?: IqiyiComicErrors.locked(chapter.title)
            )
        }
        return result.pages.map { page ->
            ComicPage(
                index = page.index,
                url = page.url,
                headers = IqiyiComicSite.IMAGE_HEADERS
            )
        }
    }

    override suspend fun loadPageImage(page: ComicPage): ByteArray {
        val sourcePage = IqiyiComicPage(
            index = page.index,
            url = page.url,
            headers = IqiyiComicSite.IMAGE_HEADERS
        )
        return try {
            backend.fetchPageImage(sourcePage)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IqiyiComicImageException) {
            throw ComicReaderException(
                e.message?.takeIf { it.isNotBlank() } ?: IqiyiComicErrors.imageFailed(),
                e
            )
        } catch (e: Exception) {
            throw ComicReaderException(
                e.message?.takeIf { it.isNotBlank() } ?: IqiyiComicErrors.imageFailed(),
                e
            )
        }
    }
}
