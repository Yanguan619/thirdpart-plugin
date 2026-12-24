package com.dsh.vbz.plugin.iqiyicomic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * 爱奇艺漫画公开 H5 接口 DTO（搜索/热门/详情/目录/阅读）。
 *
 * 字段对齐 Mihon `iqiyi__Dto.kt` 与当前匿名实测返回；只解析元数据和图片 URL，
 * 不包含账号字段，也不解析登录/付费凭据。
 */

@Serializable
data class IqiyiApiEnvelope(
    val code: String = "",
    val msg: String = "",
    val message: String = "",
    val data: JsonElement? = null
)

@Serializable
data class IqiyiSearchDataDto(
    val docinfos: List<IqiyiDocInfoDto> = emptyList(),
    @SerialName("result_num") val resultNum: Int = 0
)

@Serializable
data class IqiyiDocInfoDto(
    val albumDocInfo: IqiyiAlbumDocInfoDto? = null
)

@Serializable
data class IqiyiAlbumDocInfoDto(
    val comics: IqiyiSearchComicDto? = null
)

@Serializable
data class IqiyiSearchComicDto(
    @SerialName("id") val id: Long = 0,
    val title: String = "",
    @SerialName("image_url") val imageUrl: String? = null,
    @SerialName("author_name") val authorName: String? = null,
    @SerialName("serialize_status") val serializeStatus: Int? = null,
    @SerialName("three_category") val threeCategory: String? = null,
    @SerialName("chapter_count") val chapterCount: Int? = null,
    val description: String? = null,
    @SerialName("newest_item_title") val newestItemTitle: String? = null
)

@Serializable
data class IqiyiPopularDataDto(
    val popularityList: List<IqiyiPopularComicDto> = emptyList(),
    val isEnd: Boolean = true
)

@Serializable
data class IqiyiPopularComicDto(
    val comicId: Long = 0,
    val title: String = "",
    val pic: String? = null,
    val authorsName: String? = null,
    val comicTags: String? = null,
    val serializeStatus: Int? = null,
    val episodeCount: Int? = null,
    val description: String? = null,
    @SerialName("newest_item_number") val newestItemNumber: Int? = null
)

@Serializable
data class IqiyiComicDetailDto(
    val title: String = "",
    val pic: String? = null,
    val authorsName: String? = null,
    val authorList: List<IqiyiAuthorDto> = emptyList(),
    val comicTagList: List<String> = emptyList(),
    val comicTags: List<String> = emptyList(),
    val comicTag: String? = null,
    val brief: String? = null,
    val prompt: String? = null,
    val serializeStatus: Int? = null,
    val episodes: List<IqiyiEpisodeDto> = emptyList(),
    val episodeCount: Int? = null,
    val latestEpisodeTitle: String? = null,
    val lastUpdateTime: Long? = null,
    val firstEpisodeId: Long? = null,
    val comicMark: String? = null,
    val popularity: IqiyiPopularityDto? = null,
    val vipMark: Int? = null,
    val isMemberOnly: Int? = null,
    val publisher: String? = null,
    val cp: String? = null,
    val h5Url: String? = null
)

@Serializable
data class IqiyiAuthorDto(
    val authorName: String? = null
)

@Serializable
data class IqiyiPopularityDto(
    val total: Long? = null
)

@Serializable
data class IqiyiEpisodeDto(
    @SerialName("episodeId") val episodeId: Long = 0,
    @SerialName("episodeTitle") val episodeTitle: String = "",
    @SerialName("episodeOrder") val episodeOrder: Int = 0,
    @SerialName("episodeIndex") val episodeIndex: Int = 0,
    @SerialName("firstOnlineTime") val firstOnlineTime: Long? = null,
    @SerialName("pageCount") val pageCount: Int? = null,
    @SerialName("lastUpdateTime") val lastUpdateTime: Long? = null,
    @SerialName("isMemberOnly") val isMemberOnly: Int? = null,
    @SerialName("isFunMemberOnly") val isFunMemberOnly: Int? = null,
    @SerialName("episodeCover") val episodeCover: String? = null,
    @SerialName("episodeAuthStatus") val episodeAuthStatus: Int? = null,
    @SerialName("episodeBossStatus") val episodeBossStatus: Int? = null,
    @SerialName("monthlyMemberBenefitType") val monthlyMemberBenefitType: Int? = null,
    @SerialName("onlineStatus") val onlineStatus: Int? = null
)

@Serializable
data class IqiyiCatalogDataDto(
    val allCatalog: IqiyiAllCatalogDto = IqiyiAllCatalogDto()
)

@Serializable
data class IqiyiAllCatalogDto(
    @SerialName("comicId") val comicId: Long = 0,
    @SerialName("comicTitle") val comicTitle: String = "",
    @SerialName("comicCover") val comicCover: String? = null,
    @SerialName("comicAuthorsName") val comicAuthorsName: String? = null,
    @SerialName("comicEpisodeCount") val comicEpisodeCount: Int? = null,
    @SerialName("comicSerializeStatus") val comicSerializeStatus: Int? = null,
    @SerialName("comicEpisodes") val comicEpisodes: List<IqiyiCatalogEpisodeDto> = emptyList()
)

@Serializable
data class IqiyiCatalogEpisodeDto(
    @SerialName("episodeId") val episodeId: Long = 0,
    @SerialName("episodeTitle") val episodeTitle: String = "",
    @SerialName("episodeOrder") val episodeOrder: Int = 0,
    @SerialName("episodeIndex") val episodeIndex: Int = 0,
    @SerialName("episodePageCount") val episodePageCount: Int? = null,
    @SerialName("episodeAuthStatus") val episodeAuthStatus: Int? = null,
    @SerialName("episodeBossStatus") val episodeBossStatus: Int? = null,
    @SerialName("isFunMemberOnly") val isFunMemberOnly: Int? = null,
    @SerialName("monthlyMemberBenefitType") val monthlyMemberBenefitType: Int? = null,
    @SerialName("lastUpdateTime") val lastUpdateTime: Long? = null,
    @SerialName("firstOnlineTime") val firstOnlineTime: Long? = null,
    @SerialName("episodeCover") val episodeCover: String? = null
)

@Serializable
data class IqiyiReadDataDto(
    val authPass: Int = 0,
    val content: List<IqiyiPageDto> = emptyList(),
    val episodeTitle: String? = null,
    val episodeOrder: Int? = null,
    val pageCount: Int? = null
)

@Serializable
data class IqiyiPageDto(
    val imageUrl: String? = null,
    val pageOrder: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val imageUrlList: List<IqiyiPageImageDto> = emptyList(),
    val imageQuality: Int? = null,
    val imageType: Int? = null,
    val uuid: String? = null,
    val imageSizeByte: Long? = null
)

@Serializable
data class IqiyiPageImageDto(
    val imageUrl: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val resolution: Int? = null,
    val imageSizeByte: Long? = null
)

// ---- 领域模型 ----

data class IqiyiComicSummary(
    val comicId: Long,
    val title: String,
    val coverUrl: String?,
    val author: String?,
    val description: String,
    val tags: List<String>,
    val statusLabel: String,
    val chapterCount: Int,
    val latestChapterTitle: String?
)

data class IqiyiComicSearchPage(
    val total: Int,
    val items: List<IqiyiComicSummary>
)

data class IqiyiComicChapter(
    val comicId: Long,
    val episodeId: Long,
    val title: String,
    val order: Int,
    val pageCount: Int,
    val locked: Boolean,
    val lockReason: String?,
    val updatedAtMillis: Long?
)

data class IqiyiComicDetail(
    val comicId: Long,
    val title: String,
    val coverUrl: String?,
    val author: String,
    val description: String,
    val statusLabel: String,
    val tags: List<String>,
    val rating: String?,
    val latestChapterTitle: String?,
    val chapterCount: Int,
    val chapters: List<IqiyiComicChapter>,
    val officialUrl: String
)

/** 来自 `/views/comicCatalog`：包含每话的锁定/会员状态。 */
data class IqiyiComicCatalog(
    val title: String,
    val coverUrl: String?,
    val author: String?,
    val serializeStatus: Int?,
    val chapterCount: Int,
    val chapters: List<IqiyiComicChapter>
)

data class IqiyiComicPage(
    val index: Int,
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val width: Int = 0,
    val height: Int = 0
)

data class IqiyiComicReadResult(
    val title: String,
    val locked: Boolean,
    val lockReason: String?,
    val pages: List<IqiyiComicPage>
)

/** 接口/网络层可读错误。 */
class IqiyiComicException(message: String) : Exception(message)

/** 响应格式或必要字段不符合预期。 */
class IqiyiComicParseException(message: String) : Exception(message)

/** 章节需要登录、付费或官方验证；不得继续加载章节图片。 */
class IqiyiComicLockedException(message: String) : Exception(message)

/** 图片请求失败或返回的非图片内容。 */
class IqiyiComicImageException(message: String) : Exception(message)

/**
 * 面向用户的中文错误文案。解析、接口错误和网络错误都给出
 * “发生了什么 + 可以做什么”，并指向应用内官方 WebView 兜底。
 */
object IqiyiComicErrors {
    fun dataFormat(label: String): String =
        "${label}数据格式异常，可能站点接口已更新。请稍后重试，或在爱奇艺漫画官网页面查看。"

    fun missingData(label: String): String =
        "${label}缺少必要字段，可能站点接口已更新。请稍后重试，或在爱奇艺漫画官网页面查看。"

    fun apiCode(label: String, code: String, message: String?): String {
        val detail = message?.trim().orEmpty()
        return if (detail.isNotEmpty()) {
            "${label}失败：$detail（code=$code）"
        } else {
            "${label}失败：站点返回 code=$code，请稍后重试或打开官网页面。"
        }
    }

    fun http(label: String, code: Int): String = when (code) {
        401 -> "${label}失败：站点要求登录或拒绝了请求（HTTP 401），" +
            "请在应用内爱奇艺官网页面登录后重试。"
        403 -> "${label}失败：站点拒绝了本次请求（HTTP 403），可能暂时限制访问。" +
            "请稍后重试，或打开爱奇艺官方页面继续。"
        429 -> "${label}失败：请求过于频繁（HTTP 429），请稍后再试。"
        in 500..599 -> "${label}失败：站点暂时不可用（HTTP $code），请稍后重试。"
        else -> "${label}失败：站点返回 HTTP $code，请稍后重试或打开官网页面。"
    }

    fun timeout(label: String): String = "${label}超时，请检查网络后重试。"

    fun unreachable(label: String): String =
        "${label}失败：网络不可用，请检查连接后重试。"

    fun interrupted(label: String): String =
        "${label}失败：网络连接中断，请稍后重试。"

    fun empty(label: String): String = "${label}返回了空响应，请稍后重试。"

    fun locked(chapterTitle: String? = null): String {
        val title = chapterTitle?.trim().orEmpty()
        val prefix = if (title.isNotEmpty()) "《$title》" else "本章"
        return "${prefix}需要登录、付费或完成官方验证，请在应用内打开爱奇艺官方页面继续阅读。"
    }

    fun imageFailed(): String = "章节图片加载失败，请检查网络后重试，或打开官网页面查看。"
}
