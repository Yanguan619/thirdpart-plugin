package com.dsh.vbz.plugin.tencentcomic

import kotlinx.serialization.Serializable

/**
 * 腾讯动漫桌面章节页 `var DATA` 去噪、Base64 解码后的 JSON（只取阅读所需字段）。
 *
 * 字段来源：2026-12-20 匿名抓取 `ac.qq.com/ComicView/index/id/531490/cid/N` 公开页面。
 * 其余 `comic` / `ads` / `artist` 字段忽略。
 */
@Serializable
data class TencentComicReaderChapterData(
    val chapter: TencentComicReaderChapterInfo = TencentComicReaderChapterInfo(),
    val picture: List<TencentComicReaderPicture> = emptyList()
)

/**
 * 章节状态。免费公开章：`canRead=true`、`vipStatus=1`；
 * 付费/VIP 锁定章实测为 `canRead=false`、`vipStatus=2`（`picture` 仍带 1 张预览 URL，禁止请求）。
 */
@Serializable
data class TencentComicReaderChapterInfo(
    val cid: Long? = null,
    val cTitle: String? = null,
    val canRead: Boolean? = null,
    val vipStatus: Int? = null
)

@Serializable
data class TencentComicReaderPicture(
    val url: String = "",
    val width: Int? = null,
    val height: Int? = null
)
