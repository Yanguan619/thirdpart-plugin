package com.dsh.vbz.plugin.pixivic

import java.time.LocalDate

data class PixivicArtist(
    val id: String?,
    val name: String,
    val account: String?
)

data class PixivicTag(
    val name: String,
    val translatedName: String?
)

data class PixivicImageUrls(
    val squareMedium: String?,
    val medium: String?,
    val large: String?,
    val original: String?
)

data class PixivicIllust(
    val id: String,
    val artistId: String?,
    val title: String,
    val type: String,
    val caption: String,
    val artistName: String?,
    val artistAccount: String?,
    val tags: List<PixivicTag>,
    val imageUrls: List<PixivicImageUrls>,
    val pageCount: Int,
    val width: Int?,
    val height: Int?,
    val sanityLevel: Int,
    val xrestrict: Int,
    val createDate: String?,
    val totalView: Int?,
    val totalBookmarks: Int?
) {
    val isWorkType: Boolean
        get() = type == "illust" || type == "manga"
}

data class PixivicIllustPage(
    val items: List<PixivicIllust>,
    /** 未过滤前的作品条目数（排除站内广告），用于判断是否还有下一页。 */
    val rawWorkCount: Int
)

data class PixivicSpotlight(
    val id: String,
    val title: String,
    val pureTitle: String?,
    val publishDate: String?
)

sealed interface PixivicRemote {
    val illustId: String

    data class Rank(
        val mode: String,
        val date: LocalDate,
        val page: Int,
        override val illustId: String
    ) : PixivicRemote

    data class Wallpaper(
        val type: String,
        val page: Int,
        override val illustId: String
    ) : PixivicRemote

    data class Spotlight(
        val spotlightId: String,
        override val illustId: String
    ) : PixivicRemote

    fun cacheKey(): String = when (this) {
        is Rank -> "r:$mode:$date:$page:$illustId"
        is Wallpaper -> "w:$type:$page:$illustId"
        is Spotlight -> "s:$spotlightId:$illustId"
    }
}

data class PixivicRankCursor(
    val date: LocalDate,
    val page: Int
)

enum class PixivicFailureKind {
    AUTH_REQUIRED,
    NOT_FOUND,
    RATE_LIMIT,
    PARSE,
    NETWORK,
    UNKNOWN
}

class PixivicException(
    message: String,
    val kind: PixivicFailureKind,
    val httpStatus: Int? = null,
    cause: Throwable? = null
) : Exception(message, cause)
