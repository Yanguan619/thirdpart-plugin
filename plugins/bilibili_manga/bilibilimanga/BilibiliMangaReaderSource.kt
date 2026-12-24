package com.dsh.vbz.plugin.bilibilimanga

import com.dsh.vbz.plugin.comic.ComicChapter
import com.dsh.vbz.plugin.comic.ComicPage
import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.comic.ComicReaderSource
import java.io.IOException

/**
 * 共享原生阅读器的哔哩哔哩漫画数据源。
 *
 * - loadPages 只调用 GetImageIndex，返回 `<chapterUrl>#<imagePath>` 页标识；
 * - loadPageImage 完成 ImageToken 请求、必要 UA/Referer 与 ImageCipher cpx 解密；
 * - 不落盘；锁定章节由共享阅读器在调用 loadPages 前拦截，这里再兜底一次。
 */
class BilibiliMangaReaderSource(
    private val client: BilibiliMangaClient,
    chapters: List<BilibiliMangaChapter>
) : ComicReaderSource {
    private val chapterById: Map<String, BilibiliMangaChapter> = chapters.associateBy { it.id }

    override suspend fun loadPages(chapter: ComicChapter): List<ComicPage> {
        val meta = chapterById[chapter.id]
            ?: throw ComicReaderException("章节信息已失效，请返回作品详情重试。")
        // 锁定字段缺失/异常时 isPaywalled 同样为 true，未知锁定状态不请求 GetImageIndex。
        if (meta.isPaywalled) {
            throw ComicReaderException("该章节需要登录或付费，请在应用内官网页面阅读。")
        }
        return try {
            val chapterUrl = BilibiliMangaSite.chapterUrl(meta.comicId, meta.id)
            client.pages(meta).map { page ->
                ComicPage(
                    index = page.index,
                    url = "$chapterUrl#${page.path}",
                    headers = imageHeaders()
                )
            }
        } catch (e: BilibiliMangaException) {
            throw ComicReaderException(e.message ?: "章节图片列表加载失败，请稍后重试。", e)
        }
    }

    override suspend fun loadPageImage(page: ComicPage): ByteArray {
        return try {
            client.loadPageImage(page.url)
        } catch (e: BilibiliMangaException) {
            throw ComicReaderException(e.message ?: "图片加载失败，请重试。", e)
        } catch (e: IOException) {
            throw ComicReaderException("图片加载失败，请检查网络后重试。", e)
        }
    }

    companion object {
        fun imageHeaders(): Map<String, String> = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
            "Referer" to BilibiliMangaSite.HOME,
            "Accept-Language" to "zh-CN,zh;q=0.9"
        )
    }
}
