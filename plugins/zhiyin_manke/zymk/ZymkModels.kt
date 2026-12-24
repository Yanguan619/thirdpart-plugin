package com.dsh.vbz.plugin.zymk

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 知音漫客公开元数据模型。
 *
 * 只描述搜索接口与作品 SSR 页面实际返回的字段：标题、作品 ID、封面、简介、状态、
 * 目录章节标题与链接。不包含章节图片、正文或任何媒体流地址。
 */

@Serializable
data class ZymkSearchEnvelope(
    val status: Int? = null,
    val msg: String = "",
    val data: ZymkSearchData? = null
)

@Serializable
data class ZymkSearchData(
    val page: ZymkSearchPageData? = null
)

@Serializable
data class ZymkSearchPageData(
    @SerialName("total_num") val totalNum: Int = 0,
    @SerialName("page_size") val pageSize: Int = 0,
    @SerialName("total_page") val totalPage: Int = 0,
    @SerialName("current_page") val currentPage: Int = 0,
    @SerialName("comic_list") val comicList: List<ZymkSearchItem> = emptyList()
)

@Serializable
data class ZymkSearchItem(
    @SerialName("comic_id") val comicId: Int = 0,
    @SerialName("comic_name") val comicName: String = "",
    @SerialName("last_chapter") val lastChapter: ZymkLastChapter? = null,
    val score: Double? = null,
    @SerialName("comic_feature") val comicFeature: String = ""
)

@Serializable
data class ZymkLastChapter(
    val id: String = "",
    val name: String = ""
)

/** 搜索结果条目：只带公开元数据与由作品 ID 推导的公开封面缩略图。 */
data class ZymkSearchResult(
    val id: String,
    val title: String,
    val coverUrl: String?,
    val latestChapter: String,
    val feature: String,
    val score: String
)

data class ZymkSearchPage(
    val total: Int,
    val page: Int,
    val totalPages: Int,
    val results: List<ZymkSearchResult>
) {
    val hasMore: Boolean get() = page > 0 && page < totalPages
}

data class ZymkChapter(
    val id: String,
    val title: String,
    val url: String
)

data class ZymkDetail(
    val id: String,
    val title: String,
    val author: String,
    val coverUrl: String?,
    val description: String,
    val status: String,
    val updateNote: String,
    val updateTime: String,
    val tags: List<String>,
    val score: String,
    val ratingCount: String,
    /** 官网 `og:novel:latest_chapter_*` 给出的最新章节；可能不在公开目录列表中。 */
    val latestChapter: ZymkChapter?,
    /** 官网 SSR 中 `#chapterList` 的公开章节/公告条目，保持官网顺序。 */
    val chapters: List<ZymkChapter>,
    val officialUrl: String
)

/** 面向用户的元数据/解析异常基类；消息即界面可读提示。 */
open class ZhiyinMankeException(message: String) : Exception(message)

/** 页面/接口结构与预期不符（站点可能改版）。 */
class ZhiyinMankeParseException(message: String) : ZhiyinMankeException(message)

/** 作品在官网没有公开详情页（常见于旧条目 301 回官网首页）。 */
class ZhiyinMankeUnavailableException(message: String) : ZhiyinMankeException(message)

/**
 * 面向用户的错误文案：统一成「发生了什么 + 你可以做什么」，不暴露异常类名或堆栈。
 */
object ZymkErrors {
    fun invalidId(): String = "作品链接无效，请返回搜索或粘贴知音漫客官网作品链接。"

    fun apiCode(label: String, code: Int, message: String?): String {
        val detail = message?.trim().orEmpty()
        return if (detail.isNotEmpty()) {
            "${label}失败：$detail（code=$code）。请稍后重试，或在知音漫客官网页面继续。"
        } else {
            "${label}失败：站点返回 code=$code，请稍后重试或在知音漫客官网页面继续。"
        }
    }

    fun http(label: String, code: Int): String = when (code) {
        403 -> "${label}失败：站点拒绝了本次请求（HTTP 403），可能暂时限制访问。" +
            "请稍后重试，或在知音漫客官网页面继续。"
        429 -> "${label}失败：请求过于频繁（HTTP 429），请稍后再试，或在知音漫客官网页面继续。"
        in 500..599 -> "${label}失败：站点暂时不可用（HTTP $code），请稍后重试。"
        else -> "${label}失败：站点返回 HTTP $code，请稍后重试。"
    }

    fun timeout(label: String): String = "${label}超时，请检查网络后重试。"

    fun unreachable(label: String): String =
        "${label}失败：网络不可用，请检查连接后重试。"

    fun interrupted(label: String): String =
        "${label}失败：网络连接中断，请稍后重试。"

    fun empty(label: String): String = "${label}返回了空响应，请稍后重试。"

    fun searchFormat(): String =
        "搜索数据格式异常，可能站点接口已更新。请稍后重试，或在知音漫客官网页面搜索。"

    fun searchMissingData(): String =
        "搜索接口缺少必要字段，可能站点接口已更新。请稍后重试，或在知音漫客官网页面搜索。"

    fun detailFormat(): String =
        "作品页面结构可能已更新，暂时无法读取详情。请稍后重试，或在知音漫客官网页面查看。"

    fun detailUnavailable(): String =
        "该作品在官网暂无公开详情页（可能已下架或仅保留搜索条目）。可以打开知音漫客官网页面查看。"

    // ---- 原生阅读（匿名公开/免费章节） ----

    fun invalidChapterId(): String = "章节链接无效，请返回目录重试。"

    fun chapterRedirectFailed(): String =
        "未能解析章节阅读地址（官网未返回有效的看漫画阅读页），请稍后重试或打开官网页面查看。"

    fun chapterRedirectInvalid(): String =
        "章节跳转到了非官方阅读域，已停止加载。请打开知音漫客官网页面查看。"

    fun chapterLoginRequired(): String =
        "章节接口要求登录或验证，请打开官网页面登录后阅读；插件不会绕过登录、验证码或付费限制。"

    fun chapterApiStatus(code: Int, message: String?): String {
        val detail = message?.trim().orEmpty()
        return if (detail.isNotEmpty()) {
            "章节加载失败：$detail（code=$code）。请稍后重试，或打开知音漫客官网页面查看。"
        } else {
            "章节加载失败：站点返回 code=$code，请稍后重试或在知音漫客官网页面查看。"
        }
    }

    fun chapterFormat(): String =
        "章节图片数据格式异常，可能站点接口已更新。请稍后重试，或在知音漫客官网页面阅读。"

    fun chapterImagesEmpty(): String =
        "官网没有返回可阅读的章节图片，可能章节未开放、已下架或需要解锁。请稍后重试，或打开官网页面查看。"

    fun chapterImagesInvalid(): String =
        "章节图片地址异常，已停止加载。请稍后重试，或打开官网页面查看。"

    fun chapterLocked(): String =
        "本章在官网为付费或会员锁定章节，请在官方页面登录、购买或解锁后阅读；插件不绕过付费或会员限制。"

    fun lockStateUnknown(): String =
        "暂时无法确认本章在官网的锁定状态，已停止加载。请稍后重试，或打开官网页面查看。"

    fun imageHttp(code: Int): String = when (code) {
        403 -> "图片访问被拒绝（HTTP 403），可能需要登录或链接已过期。请重试或打开官网页面。"
        404, 410 -> "图片链接已失效（HTTP $code），请重试当前页或重新进入章节。"
        429 -> "图片请求过于频繁（HTTP 429），请稍后重试。"
        in 500..599 -> "图片服务暂时不可用（HTTP $code），请稍后重试。"
        else -> "图片请求失败（HTTP $code），请稍后重试。"
    }

    fun imageEmpty(): String = "图片内容为空，请稍后重试。"

    fun imageTooLarge(): String = "图片文件过大，已停止加载。"

    fun imageFormat(): String = "图片返回内容异常，已停止加载。请稍后重试或打开官网页面查看。"
}
