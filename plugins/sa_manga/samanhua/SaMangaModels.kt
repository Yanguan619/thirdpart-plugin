package com.dsh.vbz.plugin.samanhua

import com.dsh.vbz.plugin.comic.ComicChapter

/** 飒漫画原生元数据/阅读层的中文可读异常。 */
class SaMangaException(
    message: String,
    val httpStatus: Int? = null,
    cause: Throwable? = null
) : Exception(message, cause)

/** 页面/JSON 结构不符合预期；不把坏结构当成内容。 */
class SaMangaParseException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/** 搜索结果/公开推荐条目（只含公开元数据）。 */
data class SaMangaSearchResult(
    val id: String,
    val title: String,
    val author: String = "",
    val coverUrl: String? = null,
    val latestChapter: String = "",
    val tags: List<String> = emptyList(),
    val popularity: String = "",
    val score: String = ""
)

/** 章节元数据；locked 为 true 时绝不进入图片页加载。 */
data class SaMangaChapter(
    val id: String,
    val title: String,
    val locked: Boolean = false,
    val lockReason: String? = null,
    val price: Int = 0,
    val sort: Long? = null
) {
    fun toComicChapter(): ComicChapter = ComicChapter(
        id = id,
        title = title,
        locked = locked,
        lockReason = lockReason
    )
}

/** 作品详情；chapters 按阅读顺序（最早 → 最新）。 */
data class SaMangaDetail(
    val id: String,
    val title: String,
    val author: String,
    val coverUrl: String?,
    val description: String,
    val status: String,
    val updateStatus: String,
    val tags: List<String>,
    val popularity: String,
    val followers: String,
    val latestChapter: String,
    val chapters: List<SaMangaChapter>
) {
    val comicChapters: List<ComicChapter> get() = chapters.map { it.toComicChapter() }

    /** 开始阅读：优先阅读顺序中最后一个公开章节，全部锁定时落到最新章节（阅读器显示锁定提示）。 */
    val startChapterId: String?
        get() = chapters.lastOrNull { !it.locked }?.id ?: chapters.lastOrNull()?.id
}

/** 章节页解析结果；locked 为 true 时不请求任何图片。 */
data class SaMangaChapterContent(
    val chapterId: String,
    val title: String,
    val locked: Boolean,
    val lockReason: String? = null,
    val imageUrls: List<String> = emptyList()
)

data class SaMangaSearchPage(
    val results: List<SaMangaSearchResult>,
    val pageNum: Int = 1,
    val hasMore: Boolean = false
)
