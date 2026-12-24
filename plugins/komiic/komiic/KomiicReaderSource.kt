package com.dsh.vbz.plugin.komiic

import com.dsh.vbz.plugin.comic.ComicChapter
import com.dsh.vbz.plugin.comic.ComicPage
import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.comic.ComicReaderSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap

class KomiicReaderSource(
    private val remote: KomiicReaderRemote,
    private val workId: String
) : ComicReaderSource {
    private val tickets = ConcurrentHashMap<String, KomiicImageTicket>()

    override suspend fun loadPages(chapter: ComicChapter): List<ComicPage> {
        KomiicSite.normalizeChapterId(chapter.id)
            ?: throw ComicReaderException("Komiic 章节编号无效。")
        if (KomiicSite.normalizeWorkId(workId) == null) {
            throw ComicReaderException("Komiic 作品编号无效。")
        }
        val loaded = try {
            remote.chapterTickets(chapter.id)
        } catch (e: Throwable) {
            throw readerError(e, "Komiic 章节加载失败")
        }
        if (loaded.isEmpty()) {
            throw ComicReaderException("Komiic 章节没有返回公开图片。")
        }
        return loaded.mapIndexed { index, image ->
            val url = KomiicSite.normalizeImageUrl(image.url)
                ?: throw ComicReaderException("Komiic 返回了非官方图片地址。")
            tickets[image.kid] = image
            ComicPage(index = index, url = url)
        }
    }

    override suspend fun loadPageImage(page: ComicPage): ByteArray {
        val url = KomiicSite.normalizeImageUrl(page.url)
            ?: throw ComicReaderException("Komiic 图片地址无效。")
        val kid = KomiicSite.imageKid(url)
            ?: throw ComicReaderException("Komiic 图片编号无效。")
        val ticket = try {
            tickets[kid] ?: remote.imageTicket(kid).also { tickets[kid] = it }
        } catch (e: Throwable) {
            throw readerError(e, "Komiic 图片票据加载失败")
        }
        return try {
            remote.imageBytes(url, ticket.ticket)
        } catch (e: Throwable) {
            if (e is KomiicException && e.httpStatus == 403) {
                refreshAndLoad(url, kid)
            } else {
                throw readerError(e, "Komiic 图片加载失败")
            }
        }
    }

    private suspend fun refreshAndLoad(url: String, kid: String): ByteArray {
        val fresh = try {
            remote.imageTicket(kid).also { tickets[kid] = it }
        } catch (e: Throwable) {
            throw readerError(e, "Komiic 图片票据刷新失败，请在官方页面读取")
        }
        return try {
            remote.imageBytes(url, fresh.ticket)
        } catch (e: Throwable) {
            throw readerError(e, "Komiic 图片加载受限，请在官方页面读取")
        }
    }

    private fun readerError(error: Throwable, fallback: String): ComicReaderException {
        if (error is CancellationException && error !is TimeoutCancellationException) {
            throw error
        }
        if (error is ComicReaderException) return error
        if (error is KomiicException) {
            val message = when (error.kind) {
                KomiicFailureKind.QUOTA -> "已达到 Komiic 匿名图片额度，请稍后在官方页面读取。"
                KomiicFailureKind.AUTH_REQUIRED,
                KomiicFailureKind.BLOCKED -> "该章节需要登录或完成官方验证，请在 Komiic 官方页面读取。"
                KomiicFailureKind.RATE_LIMIT -> "Komiic 请求过于频繁，请稍后再试。"
                KomiicFailureKind.NOT_FOUND -> "Komiic 章节或图片不存在。"
                KomiicFailureKind.PARSE -> "Komiic 返回的图片数据格式异常。"
                KomiicFailureKind.NETWORK -> "Komiic 网络连接失败，请检查网络后重试。"
                KomiicFailureKind.UNKNOWN -> error.message?.takeIf { it.isNotBlank() } ?: fallback
            }
            return ComicReaderException(message, error)
        }
        val message = when (error) {
            is TimeoutCancellationException, is SocketTimeoutException -> "Komiic 请求超时，请稍后重试。"
            is IOException -> "Komiic 网络连接失败，请检查网络后重试。"
            else -> fallback
        }
        return ComicReaderException(message, error)
    }
}
