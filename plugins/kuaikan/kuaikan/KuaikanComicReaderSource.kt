package com.dsh.vbz.plugin.kuaikan

import com.dsh.vbz.plugin.comic.ComicChapter
import com.dsh.vbz.plugin.comic.ComicPage
import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.comic.ComicReaderSource
import com.dsh.vbz.plugin.comic.UrlImageComicReaderSource
import kotlinx.coroutines.CancellationException
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 快看漫画的原生阅读数据源（接入共享 ComicReaderSource）。
 *
 * - 仅对未锁定章节请求官方 H5 公开数据并提取签名图片地址；
 * - 锁定章节（会员/付费/不可见）不请求章节页或图片，只抛出可读锁定说明；
 * - 图片请求只携带 User-Agent，不携带 Referer/Cookie/账号信息；
 * - 图片字节只交给共享阅读器做内存缓存，插件不写磁盘、不进书架、不做下载。
 */
class KuaikanComicReaderSource(
    private val chapterLoader: suspend (Long) -> KuaikanChapterPayload = { id ->
        KuaikanReaderHttp.chapterClient.chapter(id)
    },
    private val imageLoader: suspend (ComicPage) -> ByteArray = { page ->
        KuaikanReaderHttp.loadImage(page)
    }
) : ComicReaderSource {

    /**
     * 章节打开前检查：用户点击目录章节后调用一次，提前发现页面返回的锁定状态。
     * 若页面返回可读图片列表，结果会短暂留在内存中供紧接着的 loadPages 使用，
     * 避免同一章重复请求官方页面；签名 URL 只在短时间内有效。
     */
    suspend fun prepare(comicId: Long): KuaikanChapterPayload {
        val id = comicId.takeIf { it > 0L }
            ?: throw ComicReaderException("章节 ID 无效，请返回目录重新打开。")
        val payload = loadPayload(id)
        if (payload.readable) {
            synchronized(preparedPayloads) {
                preparedPayloads[id] = PreparedPayload(
                    payload = payload,
                    createdAtMillis = System.currentTimeMillis()
                )
            }
        }
        return payload
    }

    override suspend fun loadPages(chapter: ComicChapter): List<ComicPage> {
        if (chapter.locked) {
            throw ComicReaderException(
                chapter.lockReason?.trim()?.takeIf { it.isNotEmpty() }
                    ?: "本章需要在快看漫画官方页面登录、购买或解锁后阅读。"
            )
        }
        val comicId = chapter.id.toLongOrNull()?.takeIf { it > 0L }
            ?: throw ComicReaderException("章节 ID 无效，请返回目录重新打开。")

        val payload = takePrepared(comicId) ?: loadPayload(comicId)

        if (payload.locked) {
            throw ComicReaderException(payload.lockMessage)
        }
        if (payload.images.isEmpty()) {
            throw ComicReaderException(
                "暂未获取到本章公开图片，可能站点已更新或本章需要登录。" +
                    "请稍后重试，或在快看漫画官方页面查看。"
            )
        }

        val headers = KuaikanSite.chapterImageHeaders()
        return payload.images.mapIndexed { index, image ->
            ComicPage(
                index = index,
                url = image.url,
                headers = headers
            )
        }
    }

    private suspend fun loadPayload(comicId: Long): KuaikanChapterPayload {
        return try {
            chapterLoader(comicId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ComicReaderException) {
            throw e
        } catch (e: Exception) {
            val readable = when (e) {
                is KuaikanException, is KuaikanParseException ->
                    e.message?.trim()?.takeIf { it.isNotEmpty() }
                else -> null
            }
            throw ComicReaderException(
                readable ?: "章节页面加载失败，请稍后重试或在快看漫画官方页面查看。",
                e
            )
        }
    }

    private fun takePrepared(comicId: Long): KuaikanChapterPayload? {
        synchronized(preparedPayloads) {
            val prepared = preparedPayloads.remove(comicId) ?: return null
            if (System.currentTimeMillis() - prepared.createdAtMillis > PREPARED_TTL_MILLIS) {
                return null
            }
            return prepared.payload
        }
    }

    override suspend fun loadPageImage(page: ComicPage): ByteArray = imageLoader(page)

    private data class PreparedPayload(
        val payload: KuaikanChapterPayload,
        val createdAtMillis: Long
    )

    private val preparedPayloads = object : LinkedHashMap<Long, PreparedPayload>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, PreparedPayload>?): Boolean =
            size > MAX_PREPARED_CHAPTERS
    }

    private companion object {
        const val PREPARED_TTL_MILLIS = 60_000L
        const val MAX_PREPARED_CHAPTERS = 2
    }
}

private object KuaikanReaderHttp {
    val chapterClient: KuaikanChapterClient by lazy { KuaikanChapterClient() }

    suspend fun loadImage(page: ComicPage): ByteArray {
        if (!KuaikanSite.isChapterImageUrl(page.url)) {
            throw ComicReaderException(
                "图片地址不在快看漫画官方图片 CDN 白名单内，已阻止加载。"
            )
        }
        return imageSource.loadPageImage(page)
    }

    val imageSource: UrlImageComicReaderSource by lazy {
        UrlImageComicReaderSource(
            httpClient = OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .callTimeout(30, TimeUnit.SECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .cookieJar(CookieJar.NO_COOKIES)
                .build(),
            pagesLoader = { emptyList() }
        )
    }
}
