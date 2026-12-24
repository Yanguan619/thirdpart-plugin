package com.dsh.vbz.plugin.ddys

/** 官方站内搜索结果。`id` 为 WordPress 文章 id（HTML 回退时可能为空）。 */
data class DdysSearchResult(
    val id: String? = null,
    val title: String,
    val url: String,
    val subtitle: String? = null
)

/**
 * 剧集/播放项。
 *
 * - [pageUrl]：官方页内选集链接（优先 `ddys.app` https 页面，用于再提取直链或官方兜底）；
 * - [mediaUrl]：从官方页面/iframe 提取到的 `m3u8`/`mp4` 直链（仅 http/https）；
 * - [locked]：页面/链接标记可能需登录、会员或付费，不尝试绕过。
 */
data class DdysEpisode(
    val title: String,
    val pageUrl: String? = null,
    val mediaUrl: String? = null,
    val locked: Boolean = false,
    val note: String? = null
)

/** 原生详情页数据。 */
data class DdysDetail(
    val title: String,
    val cover: String? = null,
    val description: String? = null,
    val episodes: List<DdysEpisode> = emptyList(),
    val url: String? = null,
    val locked: Boolean = false,
    val unavailableReason: String? = null
)

/** WordPress REST 文章详情解析结果（内容 HTML 供后续提取选集/直链）。 */
data class DdysRestPost(
    val title: String,
    val cover: String? = null,
    val description: String? = null,
    val contentHtml: String = "",
    val link: String? = null
)

/** HTML 详情页解析结果（og:title/og:image/description + 选集/直链/iframe）。 */
data class DdysHtmlDetail(
    val title: String,
    val cover: String? = null,
    val description: String? = null,
    val episodes: List<DdysEpisode> = emptyList(),
    val mediaUrls: List<String> = emptyList(),
    val iframes: List<String> = emptyList(),
    val locked: Boolean = false
)

/** 从 HTML 中解析出的选集与播放线索。 */
data class DdysHtmlEpisodes(
    val episodes: List<DdysEpisode> = emptyList(),
    val mediaUrls: List<String> = emptyList(),
    val iframes: List<String> = emptyList(),
    val locked: Boolean = false
)

/** 点击剧集后解析直链的结果。 */
data class DdysMediaResolution(
    val mediaUrl: String? = null,
    val pageUrl: String? = null,
    val locked: Boolean = false,
    val message: String? = null
)

/** 插件内部原生播放状态（只在 ViewModel 内存中，不落盘）。 */
data class DdysPlaybackState(
    val title: String,
    val episodeTitle: String,
    val mediaUrl: String
)

open class DdysException(message: String, cause: Throwable? = null) : Exception(message, cause)

class DdysParseException(message: String, cause: Throwable? = null) : DdysException(message, cause)

/** 未完成官网验证、Cookie 缺失/失效，或原生请求遇到门禁页/401/403。 */
class DdysAuthRequiredException(
    message: String = "官网验证已失效或尚未完成验证，请重新打开官网完成访客验证/登录。"
) : DdysException(message)
