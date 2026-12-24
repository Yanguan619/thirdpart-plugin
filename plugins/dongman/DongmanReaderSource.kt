package com.dsh.vbz.plugin

import com.dsh.vbz.plugin.comic.ComicChapter
import com.dsh.vbz.plugin.comic.ComicPage
import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.comic.ComicReaderSource
import kotlinx.coroutines.CancellationException

/** 作品目录章节到共享原生阅读器章节模型（[ComicChapter]）的映射。 */
object DongmanReaderMapping {
    fun toComicChapters(episodes: List<DongmanEpisode>): List<ComicChapter> =
        episodes.map { episode ->
            ComicChapter(
                id = episode.episodeNo,
                title = episode.title.ifBlank { "第${episode.episodeNo}话" },
                locked = episode.locked,
                lockReason = if (episode.locked) {
                    episode.lockReason?.trim()?.takeIf { it.isNotEmpty() }
                        ?: DongmanErrors.LOCKED_CATALOG
                } else {
                    null
                }
            )
        }
}

/**
 * 咚漫原生阅读数据源（接入共享 `ComicReaderSource`，Mihon 式章节 → 图片页）。
 *
 * - 只对未锁定章节请求公开阅读页并解析 `#_imageList` 的 `data-url` 图片列表；
 * - 锁定章节不调用 [pagesLoader]，也不请求任何图片，只抛出可读中文说明；
 * - 公开章节页 302 回目录/出现购买墙时按锁定处理，不尝试绕过登录、咚币或购买；
 * - 图片请求由 [DongmanClient.loadImage] 完成：官方域名、不跟随重定向、无 Cookie、无磁盘缓存；
 *   图片字节只交给共享阅读器内存 LRU，不落盘、不进书架、不备份；
 * - 页面可读但暂无图片时返回空列表，由共享阅读器显示“本章暂无图片页面”。
 */
class DongmanComicReaderSource(
    private val episodes: List<DongmanEpisode>,
    private val pagesLoader: suspend (DongmanEpisode) -> List<String>,
    private val imageLoader: suspend (ComicPage) -> ByteArray
) : ComicReaderSource {
    private val episodeById: Map<String, DongmanEpisode> = episodes.associateBy { it.episodeNo }

    override suspend fun loadPages(chapter: ComicChapter): List<ComicPage> {
        if (chapter.locked) {
            throw ComicReaderException(
                chapter.lockReason?.trim()?.takeIf { it.isNotEmpty() }
                    ?: DongmanErrors.LOCKED_CATALOG
            )
        }
        val episode = episodeById[chapter.id]
            ?: throw ComicReaderException("章节信息已失效，请返回目录重试。")
        if (episode.locked) {
            throw ComicReaderException(
                episode.lockReason?.trim()?.takeIf { it.isNotEmpty() }
                    ?: DongmanErrors.LOCKED_CATALOG
            )
        }
        val urls = try {
            pagesLoader(episode)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ComicReaderException) {
            throw e
        } catch (e: DongmanLockedException) {
            throw ComicReaderException(
                e.message?.trim()?.takeIf { it.isNotEmpty() } ?: DongmanErrors.LOCKED_REDIRECT,
                e
            )
        } catch (e: DongmanException) {
            throw ComicReaderException(
                e.message?.trim()?.takeIf { it.isNotEmpty() } ?: "章节页面加载失败，请稍后重试。",
                e
            )
        } catch (e: Exception) {
            throw ComicReaderException("章节页面加载失败，请稍后重试。", e)
        }
        val headers = DongmanRequests.imageHeaders(referer = episode.url)
        return urls.mapIndexed { index, url ->
            ComicPage(index = index, url = url, headers = headers)
        }
    }

    override suspend fun loadPageImage(page: ComicPage): ByteArray = try {
        imageLoader(page)
    } catch (e: CancellationException) {
        throw e
    } catch (e: ComicReaderException) {
        throw e
    } catch (e: DongmanException) {
        throw ComicReaderException(
            e.message?.trim()?.takeIf { it.isNotEmpty() } ?: DongmanErrors.IMAGE_NETWORK,
            e
        )
    } catch (e: Exception) {
        throw ComicReaderException(DongmanErrors.IMAGE_NETWORK, e)
    }

    companion object {
        /** 生产接线：章节页解析走 [DongmanClient.chapterImages]，图片下载走 [DongmanClient.loadImage]。 */
        fun forWork(client: DongmanClient, work: DongmanWork): DongmanComicReaderSource =
            DongmanComicReaderSource(
                episodes = work.episodes,
                pagesLoader = { episode -> client.chapterImages(episode.url) },
                imageLoader = { page -> client.loadImage(page.url, page.headers) }
            )
    }
}
