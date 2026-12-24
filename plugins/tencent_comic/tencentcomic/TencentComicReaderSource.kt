package com.dsh.vbz.plugin.tencentcomic

import com.dsh.vbz.plugin.comic.ComicChapter
import com.dsh.vbz.plugin.comic.ComicErrorMapper
import com.dsh.vbz.plugin.comic.ComicPage
import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.comic.ComicReaderPolicy
import com.dsh.vbz.plugin.comic.ComicReaderSource
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.util.Locale

/**
 * 腾讯动漫公开免费章节的原生图片阅读数据源（Mihon 式“章节 → 图片页”）。
 *
 * 范围与边界：
 * - 只处理详情页未标付费（`ui-icon-pay` 不存在）的章节；付费/VIP 章在 UI 中以
 *   `ComicChapter(locked = true)` 传入，共享阅读器与 [loadPages] 都不会请求章节页或图片；
 * - `loadPages` 只请求一次桌面章节页，解析 nonce/去噪/Base64 得到图片列表；
 * - 章节页若返回 `canRead != true` 或 `vipStatus == 2`，按锁定处理并抛出可读提示，
 *   不请求任何图片、不重试绕过；
 * - 图片只从官方 `manhua.acimg.cn` 获取，只存在于共享阅读器的内存 LRU；
 *   本类不写磁盘、不缓存、不提供下载；
 * - 不使用 WebView Cookie/登录态，不发送 Cookie/Authorization/账号 token。
 */
class TencentComicReaderSource(
    private val client: TencentComicClient = TencentComicClient(),
    private val pageLoader: suspend (String) -> String = { url -> client.chapterHtml(url) },
    private val imageLoader: suspend (String, Map<String, String>) -> ByteArray = { url, headers ->
        client.imageBytes(url, headers)
    }
) : ComicReaderSource {

    override suspend fun loadPages(chapter: ComicChapter): List<ComicPage> {
        // 双保险：共享阅读器不会对 locked 章调用这里；即使误调也必须在任何网络请求之前拦截。
        if (!ComicReaderPolicy.canLoadNativePages(chapter)) {
            throw ComicReaderException(ComicReaderPolicy.lockMessage(chapter))
        }
        val (comicId, chapterId) = TencentComicUrls.parseReaderChapterId(chapter.id)
            ?: throw ComicReaderException("章节标识无效，请返回目录重试。")
        val chapterUrl = TencentComicUrls.chapter(comicId, chapterId)
        val html = try {
            pageLoader(chapterUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw readable(e, "章节加载失败，请稍后重试。")
        }

        val data = try {
            TencentComicReaderParser.parseChapter(html)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw readable(e, "章节解析失败，请稍后重试。")
        }
        if (!TencentComicReaderParser.isReadable(data)) {
            throw ComicReaderException(LOCKED_MESSAGE)
        }

        val urls = data.picture.map { picture -> picture.url.trim() }
        if (urls.isEmpty()) {
            throw ComicReaderException("本章暂无可读图片，请稍后在腾讯动漫官方页面查看。")
        }
        if (urls.any { url -> url.isEmpty() }) {
            throw ComicReaderException("章节图片列表不完整，请稍后重试。")
        }
        if (urls.any { url -> !TencentComicWebPolicy.isAllowedImageUrl(url) }) {
            throw ComicReaderException("章节图片地址不在腾讯动漫官方图片域名内，已停止加载。")
        }
        return urls.mapIndexed { index, imageUrl ->
            ComicPage(
                index = index,
                url = imageUrl,
                headers = IMAGE_HEADERS
            )
        }
    }

    override suspend fun loadPageImage(page: ComicPage): ByteArray {
        if (!TencentComicWebPolicy.isAllowedImageUrl(page.url)) {
            throw ComicReaderException("章节图片地址不在腾讯动漫官方图片域名内，已停止加载。")
        }
        val headers = (IMAGE_HEADERS + page.headers).filterKeys { name ->
            name.trim().lowercase(Locale.ROOT) !in FORBIDDEN_HEADERS
        }
        val bytes = try {
            imageLoader(page.url, headers)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw readable(e, "图片加载失败，请稍后重试。")
        }
        if (bytes.isEmpty()) {
            throw ComicReaderException("图片内容为空，请稍后重试。")
        }
        if (bytes.size.toLong() > TencentComicClient.MAX_IMAGE_BYTES) {
            throw ComicReaderException("图片文件过大，已停止加载。")
        }
        if (!TencentComicWebPolicy.looksLikeImage(bytes)) {
            throw ComicReaderException("图片内容无法识别，可能已失效，请稍后重试。")
        }
        return bytes
    }

    private fun readable(error: Throwable, fallback: String): ComicReaderException {
        if (error is ComicReaderException) return error
        if (error is TencentComicException) {
            val message = error.message?.trim()?.takeIf { it.isNotEmpty() } ?: fallback
            return ComicReaderException(message, error)
        }
        if (error is IOException) {
            return ComicReaderException(ComicErrorMapper.message(error, fallback), error)
        }
        return ComicReaderException(fallback, error)
    }

    companion object {
        const val LOCKED_MESSAGE = "本章需要登录、购买或解锁，请在腾讯动漫官方页面阅读。"

        /** 图片请求头：公开 CDN 实测无需 Referer 也返回 200；带桌面 UA + 官方 Referer 保持与页面一致。 */
        val IMAGE_HEADERS: Map<String, String> = mapOf(
            "User-Agent" to TencentComicWebPolicy.DESKTOP_USER_AGENT,
            "Referer" to TencentComicWebPolicy.IMAGE_REFERER
        )

        private val FORBIDDEN_HEADERS = setOf("cookie", "authorization", "proxy-authorization")
    }
}
