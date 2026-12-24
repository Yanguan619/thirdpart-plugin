package com.dsh.vbz.plugin.comic

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException

/**
 * 简单 URL 页面源辅助类：站点只提供页面列表和每页 URL/headers，图片由这里按
 * page.url + page.headers 下载为 ByteArray。
 *
 * 约束：
 * - 不添加 Cookie、登录态或第三方中继；需要登录的章节应直接标 locked；
 * - 不写磁盘、不缓存到磁盘，返回的字节由共享阅读器内存 LRU 管理；
 * - 需要签名/解密/特殊头部的站点可以继续用 [ComicReaderSource] 自行实现
 *   loadPageImage，或在 headers/url 中带上所需参数。
 */
class UrlImageComicReaderSource(
    private val httpClient: OkHttpClient = OkHttpClient(),
    private val pagesLoader: suspend (ComicChapter) -> List<ComicPage>,
    private val defaultHeaders: Map<String, String> = emptyMap(),
    private val maxImageBytes: Long = DEFAULT_MAX_IMAGE_BYTES
) : ComicReaderSource {
    init {
        require(maxImageBytes > 0L) { "maxImageBytes 必须大于 0" }
    }

    override suspend fun loadPages(chapter: ComicChapter): List<ComicPage> = pagesLoader(chapter)

    override suspend fun loadPageImage(page: ComicPage): ByteArray = withContext(Dispatchers.IO) {
        val request = try {
            val builder = Request.Builder().url(page.url).get()
            (defaultHeaders + page.headers).forEach { (name, value) ->
                if (name.isNotBlank() && value.isNotBlank()) {
                    builder.header(name, value)
                }
            }
            builder.build()
        } catch (e: IllegalArgumentException) {
            throw ComicReaderException("图片地址或请求头无效", e)
        }

        try {
            httpClient.newCall(request).execute().use { response ->
                val code = response.code
                if (code == 403) {
                    throw ComicReaderException("图片访问被拒绝（HTTP 403），可能需要登录或官方校验。")
                }
                if (code == 429) {
                    throw ComicReaderException("图片请求过于频繁（HTTP 429），请稍后重试。")
                }
                if (!response.isSuccessful) {
                    throw ComicReaderException("图片请求失败（HTTP $code），请稍后重试。")
                }
                val body = response.body ?: throw ComicReaderException("图片内容为空，请稍后重试。")
                if (body.contentLength() > maxImageBytes) {
                    throw ComicReaderException("图片文件过大，已停止加载。")
                }
                val bytes = body.bytes()
                if (bytes.size.toLong() > maxImageBytes) {
                    throw ComicReaderException("图片文件过大，已停止加载。")
                }
                if (bytes.isEmpty()) {
                    throw ComicReaderException("图片内容为空，请稍后重试。")
                }
                bytes
            }
        } catch (e: ComicReaderException) {
            throw e
        } catch (e: IOException) {
            throw ComicReaderException(
                ComicErrorMapper.message(e, "图片加载失败，请稍后重试"),
                e
            )
        }
    }

    companion object {
        const val DEFAULT_MAX_IMAGE_BYTES = 12L * 1024 * 1024
    }
}
