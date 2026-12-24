package com.dsh.vbz.plugin.shuqi

/**
 * 一条书目检索结果，只含书旗公开 H5 搜索接口返回的元数据。
 */
data class ShuqiSearchResult(
    val id: Long,
    val title: String,
    val author: String = "",
    val coverUrl: String? = null,
    val category: String = "",
    val status: String = "",
    val wordCount: String = "",
    val description: String = ""
)

/**
 * 作品详情。只保存官方公开接口给出的信息；正文与章节不在这里。
 */
data class ShuqiBookDetail(
    val id: Long,
    val title: String,
    val author: String = "",
    val coverUrl: String? = null,
    val intro: String = "",
    val status: String = "",
    val category: String = "",
    val tags: List<String> = emptyList(),
    val wordCount: String = "",
    val chapterCount: Int = 0,
    val freeStack: Int? = null,
    val hidden: Boolean = false,
    /** 官方接口是否允许在 Native/H5 中直接读取详情与目录；false 时只走官方网页。 */
    val readable: Boolean = true,
    val officialUrl: String = "",
    val catalogUrl: String = ""
)

/**
 * 单个章节条目。
 *
 * [locked] 为 true 时，[contentUrl] 必须为 null；调用方只能打开官方网页处理登录/付费/会员，
 * 不得再请求正文接口。锁定判断保守：缺少 `isFreeRead`、明确 false，或命中官方 H5 的
 * `freeStack == 2 && chapterPrice != 0` 规则时都视为锁定；无法构造合法的官方免费正文地址时
 * 同样转为锁定/网页降级。
 */
data class ShuqiChapter(
    val id: Long,
    val title: String,
    val locked: Boolean = true,
    val wordCount: String = "",
    val contentUrl: String? = null
)

data class ShuqiVolume(
    val title: String,
    val chapters: List<ShuqiChapter>
)

data class ShuqiCatalog(
    val bookId: Long,
    val volumes: List<ShuqiVolume>,
    val chapterCount: Int = volumes.sumOf { it.chapters.size }
)

/**
 * 单章公开免费正文。只保留解析后的段落文本，供插件原生阅读使用；
 * 不包含 HTML、Cookie、图片或任何可写盘内容。调用方只能放在内存里。
 */
data class ShuqiChapterContent(
    val title: String,
    val paragraphs: List<String>,
    val sourceUrl: String = ""
)

enum class ShuqiFailureReason {
    LOGIN_REQUIRED,
    LOCKED,
    ACCESS_BLOCKED,
    RATE_LIMITED,
    SERVER_ERROR,
    NETWORK_ERROR,
    PARSE_ERROR
}

sealed interface ShuqiFetchResult<out T> {
    data class Success<T>(val data: T) : ShuqiFetchResult<T>

    data class Failure(
        val reason: ShuqiFailureReason,
        val message: String,
        /** 用户可自行打开的官方公开页面地址；不会自动登录或代填。 */
        val fallbackUrl: String
    ) : ShuqiFetchResult<Nothing>
}
