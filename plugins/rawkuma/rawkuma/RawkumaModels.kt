package com.dsh.vbz.plugin.rawkuma

data class RawkumaWork(
    val slug: String,
    val title: String,
    val coverUrl: String? = null,
    val description: String = "",
    val status: String? = null,
    val latestChapter: String? = null
)

data class RawkumaChapter(
    val id: String,
    val number: String,
    val title: String,
    val publishedAt: String? = null,
    val locked: Boolean = false,
    val lockReason: String? = null
)

data class RawkumaDetail(
    val slug: String,
    val title: String,
    val author: String? = null,
    val coverUrl: String? = null,
    val description: String = "",
    val status: String? = null,
    val tags: List<String> = emptyList(),
    val chapters: List<RawkumaChapter> = emptyList()
)

data class RawkumaSearchPage(
    val items: List<RawkumaWork>,
    val hasNextPage: Boolean
)

data class RawkumaChapterContent(
    val id: String,
    val imageUrls: List<String>,
    val locked: Boolean = false,
    val lockReason: String? = null
)

class RawkumaException(
    message: String,
    val httpStatus: Int? = null,
    cause: Throwable? = null
) : Exception(message, cause)
