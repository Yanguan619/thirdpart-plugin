package com.dsh.vbz.plugin.tencentcomic

import com.dsh.vbz.plugin.comic.ComicChapter
import java.net.URLEncoder

/**
 * Public metadata for a Tencent Comic (腾讯动漫) work.
 *
 * The plugin only keeps titles, authors, cover URLs, summaries and the public
 * chapter list. Free public chapter images are fetched on demand for native
 * reading and only kept in the reader's in-memory cache; nothing is written to
 * disk or downloaded. Paid/VIP chapters stay in the official in-app WebView.
 */
data class TencentComicSummary(
    val id: String,
    val title: String,
    val coverUrl: String?,
    val latestChapter: String,
    val tags: List<String>
)

data class TencentComicSearchPage(
    val total: Int,
    val results: List<TencentComicSummary>
)

data class TencentComicChapter(
    val id: String,
    val title: String,
    val isPaid: Boolean = false,
    val isNew: Boolean = false
)

data class TencentComicDetail(
    val id: String,
    val title: String,
    val author: String,
    val coverUrl: String?,
    val description: String,
    val status: String,
    val category: String,
    val latestChapter: String,
    val updateTime: String,
    val chapters: List<TencentComicChapter>
)

/** Canonical public URLs; all pages are on the official ac.qq.com domain. */
object TencentComicUrls {
    const val SITE = "https://ac.qq.com/"

    private val NUMERIC_ID = Regex("""^\d+$""")
    private val READER_CHAPTER_ID = Regex("""^(\d+):(\d+)$""")

    fun detail(id: String): String = "https://ac.qq.com/Comic/comicInfo/id/$id"

    fun chapter(comicId: String, chapterId: String): String =
        "https://ac.qq.com/ComicView/index/id/$comicId/cid/$chapterId"

    /**
     * 原生阅读器章节 id：`comicId:chapterId`。
     * 腾讯的 cid 只在作品内唯一，共享阅读器只传单个 id，因此把作品 id 一并带上。
     */
    fun readerChapterId(comicId: String, chapterId: String): String {
        require(NUMERIC_ID.matches(comicId) && NUMERIC_ID.matches(chapterId)) {
            "非法腾讯动漫章节标识"
        }
        return "$comicId:$chapterId"
    }

    /** 解析 `comicId:chapterId`；格式不合法返回 null，不拼进任何 URL。 */
    fun parseReaderChapterId(readerId: String): Pair<String, String>? {
        val match = READER_CHAPTER_ID.matchEntire(readerId.trim()) ?: return null
        return match.groupValues[1] to match.groupValues[2]
    }

    /** 锁定章节点“在应用内网页打开”时，从阅读器 id 还原官方章节页 URL。 */
    fun chapterUrlFromReaderId(readerId: String): String? {
        val (comicId, chapterId) = parseReaderChapterId(readerId) ?: return null
        return chapter(comicId, chapterId)
    }

    fun search(query: String, page: Int = 1): String {
        val encoded = URLEncoder.encode(query, "UTF-8").replace("+", "%20")
        return "https://ac.qq.com/Comic/searchList/search/$encoded" +
            if (page > 1) "/page/$page" else ""
    }
}

/** 把公开目录里的章节映射为共享阅读器的章节模型；付费章只标锁定，不请求章节页/图片。 */
fun TencentComicChapter.toComicChapter(comicId: String): ComicChapter {
    val readerId = TencentComicUrls.readerChapterId(comicId, id)
    return ComicChapter(
        id = readerId,
        title = title,
        locked = isPaid,
        lockReason = if (isPaid) {
            "本话为腾讯动漫付费/VIP 章节，请在应用内官方页面登录、购买或解锁后阅读。"
        } else {
            null
        }
    )
}
