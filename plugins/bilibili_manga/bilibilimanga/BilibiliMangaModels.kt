package com.dsh.vbz.plugin.bilibilimanga

import java.net.URLEncoder
import java.util.Locale

/** 公开搜索/分类结果中的作品摘要。 */
data class BilibiliMangaSummary(
    val id: String,
    val title: String,
    val author: String,
    val coverUrl: String?,
    val genres: List<String>,
    val isFinished: Boolean?
)

data class BilibiliMangaSearchPage(
    val total: Int,
    val totalPages: Int,
    val results: List<BilibiliMangaSummary>
)

/** 公开目录中的章节；锁定章节只展示，不请求图片。 */
data class BilibiliMangaChapter(
    val id: String,
    val comicId: String,
    val title: String,
    val publishedAt: String,
    val isLocked: Boolean?,
    val isInFree: Boolean?
) {
    /**
     * 公开目录字段缺失/异常时无法确认是否锁定，按付费锁定处理（保守策略）。
     * 仅当 is_locked 与 is_in_free 均明确存在时，才按 is_locked && !is_in_free 判断。
     */
    val isPaywalled: Boolean get() = when {
        isLocked == null || isInFree == null -> true
        else -> isLocked && !isInFree
    }
}

data class BilibiliMangaDetail(
    val id: String,
    val title: String,
    val author: String,
    val coverUrl: String?,
    val genres: List<String>,
    val description: String,
    val isFinished: Boolean?,
    val chapters: List<BilibiliMangaChapter>
)

/** GetImageIndex 返回的一页图片路径（不含 ImageToken）。 */
data class BilibiliMangaPage(
    val index: Int,
    val path: String
)

/** 官方公开地址。阅读图片走原生接口，登录/付费/验证在应用内 WebView 完成。 */
object BilibiliMangaSite {
    const val HOME = "https://manga.bilibili.com/"

    fun searchUrl(keyword: String): String {
        val encoded = URLEncoder.encode(keyword.trim(), Charsets.UTF_8.name())
            .replace("+", "%20")
        return "https://manga.bilibili.com/search?keyword=$encoded"
    }

    fun detailUrl(comicId: String): String = "https://manga.bilibili.com/detail/mc$comicId"

    fun chapterUrl(comicId: String, episodeId: String): String =
        "https://manga.bilibili.com/mc$comicId/$episodeId"

    /** 图片只允许官方 CDN 域（hdslb.com 及子域），防止开放重定向到站外。 */
    fun isAllowedImageHost(host: String?): Boolean {
        val value = host?.trim()?.trimEnd('.')?.lowercase(Locale.ROOT) ?: return false
        if (value == "hdslb.com") return true
        return value.length > ".hdslb.com".length && value.endsWith(".hdslb.com")
    }
}

/** 面向用户的站点/接口错误，message 可直接展示。 */
open class BilibiliMangaException(message: String) : Exception(message)

class BilibiliMangaParseException(message: String) : Exception(message)
