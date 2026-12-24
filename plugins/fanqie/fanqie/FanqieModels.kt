package com.dsh.vbz.plugin.fanqie

/**
 * 番茄小说插件的数据模型。
 *
 * 只有书目元数据、目录与公开章节页解析结果；不含 Cookie、会话、设备标识或可写盘的正文。
 * 章节正文只作为内存中的段落/图片块交给插件内的只读阅读页。
 */
data class FanqieSearchResult(
    val id: String,
    val title: String,
    val author: String = "",
    val coverUrl: String? = null,
    val category: String = "",
    val status: String = "",
    val wordCount: Long = 0,
    val readCount: Long = 0,
    val intro: String = "",
    val lastChapterTitle: String = ""
)

/** 作品详情，只含官方详情接口公开的元数据。 */
data class FanqieBookDetail(
    val id: String,
    val title: String,
    val author: String = "",
    val coverUrl: String? = null,
    val intro: String = "",
    val status: String = "",
    val category: String = "",
    val tags: List<String> = emptyList(),
    val wordCount: Long = 0,
    val readCount: Long = 0,
    val lastChapterTitle: String = "",
    val officialUrl: String = ""
)

data class FanqieChapter(
    val id: String,
    val title: String,
    val order: Int = 0,
    /** 站点标记章节锁定（可能需登录/付费/已购），插件不尝试解锁。 */
    val locked: Boolean = false,
    /** 章节需要付费/订购。 */
    val paid: Boolean = false
)

data class FanqieVolume(
    val title: String,
    val chapters: List<FanqieChapter>
)

/** 原生阅读页的最小内容块；目前只包含纯文本与官方插图。 */
sealed interface FanqieContentBlock {
    data class Paragraph(val text: String) : FanqieContentBlock
    data class Image(val url: String) : FanqieContentBlock
}

/**
 * 公开章节页解析后的结果。
 *
 * [obfuscated] 表示正文仍带站点的字体混淆私用区字符；此时 [blocks] 为空，
 * 调用方必须降级到应用内官方网页，绝不能把混淆字符当作正文展示。
 */
data class FanqieChapterContent(
    val title: String,
    val blocks: List<FanqieContentBlock>,
    val sourceUrl: String = "",
    val obfuscated: Boolean = false
)

/** 章节页读取结果（正文或需要降级的原因）。 */
data class FanqieReaderPage(
    val title: String = "",
    val bookName: String = "",
    val blocks: List<FanqieContentBlock> = emptyList(),
    val locked: Boolean = false,
    val paid: Boolean = false,
    val obfuscated: Boolean = false,
    val previousItemId: String? = null,
    val nextItemId: String? = null,
    val contentStarted: Boolean = false
)

enum class FanqieFailureReason {
    LOGIN_REQUIRED,
    CAPTCHA_REQUIRED,
    PAYWALL,
    CONTENT_OBFUSCATED,
    ACCESS_BLOCKED,
    RATE_LIMITED,
    SERVER_ERROR,
    NETWORK_ERROR,
    PARSE_ERROR
}

sealed interface FanqieFetchResult<out T> {
    data class Success<T>(val data: T) : FanqieFetchResult<T>

    data class Failure(
        val reason: FanqieFailureReason,
        val message: String,
        /** 供用户自行在应用内官方网页继续的官方地址。 */
        val fallbackUrl: String
    ) : FanqieFetchResult<Nothing>
}
