package com.dsh.vbz.plugin.kuaikan

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 快看漫画公开元数据。
 *
 * 只描述公开联想接口与官方目录接口实际返回的字段：标题、作品 ID、封面、
 * 简介、状态和章节列表。不包含章节图片、正文或任何媒体流地址。
 */

@Serializable
data class KuaikanSearchHit(
    val title: String = "",
    @SerialName("topic_id") val topicId: Long = 0L,
    @SerialName("cover_image_url") val coverImageUrl: String? = null,
    val author: String? = null
)

@Serializable
data class KuaikanSearchResponse(
    val code: Int = 0,
    val message: String = "",
    val hits: List<KuaikanSearchHit> = emptyList()
)

@Serializable
data class KuaikanTopic(
    val id: Long = 0L,
    val title: String = "",
    val description: String = "",
    @SerialName("cover_image_url") val coverImageUrl: String = "",
    @SerialName("comic_count") val comicCount: Int = 0,
    val status: String = "",
    @SerialName("signing_status") val signingStatus: String = "",
    @SerialName("catalog_update_remind") val catalogUpdateRemind: String = "",
    @SerialName("update_remind") val updateRemind: String = "",
    @SerialName("vip_exclusive") val vipExclusive: Boolean = false,
    @SerialName("is_free") val isFree: Boolean = false,
    val author: String? = null,
    @SerialName("author_name") val authorName: String? = null
) {
    /** 作者字段目前公开目录接口很少返回，缺失时界面不展示这一行。 */
    val authorLabel: String?
        get() = authorName?.takeIf { it.isNotBlank() } ?: author?.takeIf { it.isNotBlank() }

    val statusLabel: String
        get() = when (status.trim().lowercase()) {
            "published" -> "已上架"
            "serializing" -> "连载中"
            "finished", "completed" -> "已完结"
            else -> status.trim().takeIf { it.isNotBlank() } ?: "状态未知"
        }
}

@Serializable
data class KuaikanComic(
    val id: Long = 0L,
    val title: String = "",
    @SerialName("cover_image_url") val coverImageUrl: String = "",
    @SerialName("storyboard_cnt") val storyboardCount: Int = 0,
    @SerialName("serial_no") val serialNo: Int = 0,
    val status: String = "",
    @SerialName("can_view") val canView: Boolean = false,
    @SerialName("vip_exclusive") val vipExclusive: Boolean = false,
    @SerialName("is_free") val isFree: Boolean = false,
    @SerialName("advertisement_unlock") val advertisementUnlock: Boolean = false
)

@Serializable
data class KuaikanSeason(
    @SerialName("season_index") val seasonIndex: Int = 0,
    val title: String = "",
    @SerialName("body_count") val bodyCount: Int = 0,
    @SerialName("comic_count") val comicCount: Int = 0,
    @SerialName("update_status") val updateStatus: Int = 0,
    @SerialName("update_status_name") val updateStatusName: String = "",
    val focus: Boolean = false
)

@Serializable
data class KuaikanCatalogData(
    @SerialName("total_page") val totalPage: Int = 0,
    @SerialName("current_page") val currentPage: Int = 0,
    @SerialName("topic_basic_info") val topicBasicInfo: KuaikanTopic = KuaikanTopic(),
    @SerialName("comic_list") val comicList: List<KuaikanComic> = emptyList(),
    @SerialName("season_info") val seasonInfo: List<KuaikanSeason> = emptyList()
)

@Serializable
data class KuaikanCatalogResponse(
    val code: Int = 0,
    val message: String = "",
    val data: KuaikanCatalogData? = null
)

/**
 * 详情页只需要标题、简介、封面、分季信息和章节元数据；
 * 目录接口默认只取第 1 页，完整目录交给官方页面展示。
 */
data class KuaikanCatalog(
    val topic: KuaikanTopic,
    val episodes: List<KuaikanComic>,
    val seasons: List<KuaikanSeason>,
    val totalPage: Int,
    val currentPage: Int
) {
    val hasMorePages: Boolean
        get() = currentPage + 1 < totalPage
}

class KuaikanException(message: String) : Exception(message)

class KuaikanParseException(message: String) : Exception(message)

/**
 * 面向用户的错误文案。集中放在这里，保证网络、接口和解析失败时
 * 都是「发生了什么 + 可以做什么」的可读提示，而不是异常类名。
 */
object KuaikanErrors {
    fun dataFormat(label: String): String =
        "${label}数据格式异常，可能站点接口已更新。请稍后重试，或在快看漫画官方页面查看。"

    fun missingData(label: String): String =
        "${label}缺少必要字段，可能站点接口已更新。请稍后重试，或在快看漫画官方页面查看。"

    fun apiCode(label: String, code: Int, message: String?): String {
        val detail = message?.trim().orEmpty()
        return if (detail.isNotEmpty()) {
            "${label}失败：$detail（code=$code）"
        } else {
            "${label}失败：站点返回 code=$code，请稍后重试。"
        }
    }

    fun http(label: String, code: Int): String = when (code) {
        403 -> "${label}失败：站点拒绝了本次请求（HTTP 403），可能暂时限制访问。" +
            "请稍后重试，或打开快看漫画官方页面继续。"
        429 -> "${label}失败：请求过于频繁（HTTP 429），请稍后再试。"
        in 500..599 -> "${label}失败：站点暂时不可用（HTTP $code），请稍后重试。"
        else -> "${label}失败：站点返回 HTTP $code，请稍后重试。"
    }

    fun timeout(label: String): String = "${label}超时，请检查网络后重试。"

    fun unreachable(label: String): String =
        "${label}失败：网络不可用，请检查连接后重试。"

    fun interrupted(label: String): String =
        "${label}失败：网络连接中断，请稍后重试。"

    fun empty(label: String): String = "${label}返回了空响应，请稍后重试。"
}
