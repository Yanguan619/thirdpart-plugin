package com.dsh.vbz.plugin

/** 检索方式：书名或作者。 */
enum class Wenku8SearchType(val queryValue: String, val label: String) {
    TITLE("articlename", "书名"),
    AUTHOR("author", "作者")
}

/** 一条书目检索结果，只含来源页给出的元数据。 */
data class Wenku8SearchResult(
    val id: Int,
    val title: String,
    val coverUrl: String? = null
)

/**
 * 作品详情。正文不在这里：插件只读取官方详情页/目录页的信息。
 */
data class Wenku8BookDetail(
    val id: Int,
    val title: String,
    val author: String = "",
    val category: String = "",
    val status: String = "",
    val lastUpdate: String = "",
    val wordCount: String = "",
    val intro: String = "",
    val coverUrl: String? = null,
    val groupId: Int? = null,
    val officialUrl: String = "",
    val catalogUrl: String? = null
)

data class Wenku8Chapter(
    val title: String,
    val url: String
)

data class Wenku8Volume(
    val title: String,
    val chapters: List<Wenku8Chapter>
)

/**
 * 单章公开页面的正文。
 *
 * 只保留解析后的段落文本，供插件内原生阅读使用；不包含 HTML、Cookie、图片或
 * 其他可写盘的内容。调用方负责只放在内存里，不写入书架、备份或磁盘缓存。
 */
data class Wenku8ChapterContent(
    val title: String,
    val paragraphs: List<String>,
    val sourceUrl: String = ""
)

enum class Wenku8FailureReason {
    LOGIN_REQUIRED,
    ACCESS_BLOCKED,
    RATE_LIMITED,
    SERVER_ERROR,
    NETWORK_ERROR,
    PARSE_ERROR
}

sealed interface Wenku8FetchResult<out T> {
    data class Success<T>(val data: T) : Wenku8FetchResult<T>

    data class Failure(
        val reason: Wenku8FailureReason,
        val message: String,
        /** 用户可自行打开、继续登录/浏览的官方地址。 */
        val fallbackUrl: String
    ) : Wenku8FetchResult<Nothing>
}
