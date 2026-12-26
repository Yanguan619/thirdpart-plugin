package com.dsh.vbz.plugin.pixivic

import com.dsh.vbz.plugin.comic.ComicChapter
import com.dsh.vbz.plugin.comic.ComicPage
import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.comic.ComicReaderSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import java.io.IOException
import java.net.SocketTimeoutException

/**
 * 虾萌原生图片阅读：页面列表由已解析的作品重建，图片只从站点声明的 imagePrefix
 * （o.edcms.pw）下载并返回内存 ByteArray；不写盘、不携带 Cookie，遇到登录/受限/限流
 * 时保守失败并提示到官方页面查看。
 */
class PixivicReaderSource(
    private val remote: PixivicReaderRemote,
    private val remoteId: String,
    private val illustLoader: suspend (String) -> PixivicIllust?
) : ComicReaderSource {
    override suspend fun loadPages(chapter: ComicChapter): List<ComicPage> {
        if (chapter.id != PixivicSite.CHAPTER_ID) {
            throw ComicReaderException("虾萌章节编号无效。")
        }
        val illust = try {
            illustLoader(remoteId)
        } catch (e: Throwable) {
            throw readerError(e, "虾萌作品加载失败")
        } ?: throw ComicReaderException("虾萌作品不存在或无法匿名查看，请在虾萌官方页面查看。")
        val urls = PixivicSite.pageUrls(illust)
        if (urls.isEmpty()) {
            throw ComicReaderException("虾萌作品没有可读取的公开页面。")
        }
        return urls.mapIndexed { index, url -> ComicPage(index = index, url = url) }
    }

    override suspend fun loadPageImage(page: ComicPage): ByteArray {
        val url = PixivicSite.normalizeImageUrl(page.url)
            ?: throw ComicReaderException("虾萌图片地址无效。")
        return try {
            remote.imageBytes(url)
        } catch (e: Throwable) {
            throw readerError(e, "虾萌图片加载失败")
        }
    }

    private fun readerError(error: Throwable, fallback: String): ComicReaderException {
        if (error is CancellationException && error !is TimeoutCancellationException) {
            throw error
        }
        if (error is ComicReaderException) return error
        if (error is PixivicException) {
            val message = when (error.kind) {
                PixivicFailureKind.AUTH_REQUIRED ->
                    "该内容需要登录或无法匿名查看，请在虾萌官方页面查看。"
                PixivicFailureKind.NOT_FOUND -> "虾萌作品或图片不存在。"
                PixivicFailureKind.RATE_LIMIT -> "虾萌请求过于频繁，请稍后再试。"
                PixivicFailureKind.PARSE -> "虾萌返回的数据格式异常。"
                PixivicFailureKind.NETWORK -> "虾萌网络连接失败，请检查网络后重试。"
                PixivicFailureKind.UNKNOWN ->
                    error.message?.takeIf { it.isNotBlank() } ?: fallback
            }
            return ComicReaderException(message, error)
        }
        val message = when (error) {
            is TimeoutCancellationException, is SocketTimeoutException ->
                "虾萌请求超时，请稍后重试。"
            is IOException -> "虾萌网络连接失败，请检查网络后重试。"
            else -> fallback
        }
        return ComicReaderException(message, error)
    }
}
