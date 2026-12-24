package com.dsh.vbz.plugin

/** 咚漫官网公开检索结果中的作品条目。 */
data class DongmanSearchResult(
    val titleNo: String,
    val title: String,
    val author: String,
    val genre: String,
    val coverUrl: String,
    val url: String
)

/**
 * 咚漫官网公开目录中的章节条目。
 *
 * 只保存标题、日期、官网链接与锁定标记（若官网公开目录给出锁定/付费样式或文案）；
 * 不保存图片或正文。匿名公开目录当前只列出可免费阅读的章节，需登录/咚币解锁的章节
 * 通常不会出现在目录里；一旦出现锁定标记，[locked] 为 true，原生阅读器不会请求其
 * 章节页或图片，只提示并交给应用内官方 WebView。
 */
data class DongmanEpisode(
    val episodeNo: String,
    val title: String,
    val date: String,
    val url: String,
    val locked: Boolean = false,
    val lockReason: String? = null
)

/** 咚漫官网公开作品详情页中的检索信息。 */
data class DongmanWork(
    val titleNo: String,
    val title: String,
    val author: String,
    val genre: String,
    val summary: String,
    val updateNote: String,
    val coverUrl: String,
    val url: String,
    val episodes: List<DongmanEpisode>,
    /** 公开目录分页读取未完成时的中文说明；正常为 null。 */
    val catalogNote: String? = null
)
