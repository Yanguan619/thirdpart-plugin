package com.dsh.vbz.plugin.kuaikan

import com.dsh.vbz.plugin.comic.ComicChapter

/**
 * 官方章节 H5 页面解析结果（仅公开元数据）。
 *
 * [locked] 来自页面返回的公开状态；章节若需要登录、购买或验证，
 * 页面不会给出图片列表，插件也不会请求图片。图片地址来自页面内嵌的
 * 公开签名数据（带有效期），只交给共享阅读器临时读取，不落盘。
 */
data class KuaikanChapterImage(
    val url: String,
    val width: Int = 0,
    val height: Int = 0
)

data class KuaikanChapterPayload(
    val comicId: Long = 0L,
    val title: String = "",
    val locked: Boolean = false,
    val lockedCode: Int = 0,
    val isFree: Boolean = false,
    val needVip: Boolean = false,
    val isPayComic: Boolean = false,
    val vipExclusive: Boolean = false,
    val images: List<KuaikanChapterImage> = emptyList()
) {
    val readable: Boolean
        get() = !locked && images.isNotEmpty()

    val lockMessage: String
        get() = "本章需要在快看漫画官方页面登录、购买或解锁后阅读。"
}

/**
 * 把公开目录接口的章节字段映射为共享阅读器的章节模型。
 *
 * 只有同时满足 can_view、is_free 且不是会员专享的章节才允许原生阅读；
 * 其余章节标记 locked 并给出中文原因，由共享阅读器展示锁定说明并回调
 * onOpenWeb，交给应用内官方 WebView 完成登录、购买或解锁。
 */
object KuaikanChapters {
    fun fromCatalog(
        episodes: List<KuaikanComic>,
        lockOverrides: Map<Long, String> = emptyMap()
    ): List<ComicChapter> =
        episodes.mapNotNull { episode ->
            if (episode.id <= 0L) {
                null
            } else {
                val override = lockOverrides[episode.id]
                val public = override == null && isPubliclyReadable(episode)
                ComicChapter(
                    id = episode.id.toString(),
                    title = episode.title.trim().ifBlank { "未命名章节" },
                    locked = !public,
                    lockReason = if (public) null else override ?: lockReason(episode)
                )
            }
        }

    fun isPubliclyReadable(episode: KuaikanComic): Boolean =
        episode.id > 0L &&
            episode.canView &&
            episode.isFree &&
            !episode.vipExclusive

    fun lockReason(episode: KuaikanComic): String = when {
        episode.vipExclusive ->
            "会员章节，需要在快看漫画官方页面登录会员账号后阅读。"
        !episode.isFree ->
            "付费章节，需要在快看漫画官方页面购买后阅读。"
        episode.advertisementUnlock ->
            "需要先在快看漫画官方页面完成广告解锁后阅读。"
        !episode.canView ->
            "当前无法公开阅读，需要在快看漫画官方页面登录或购买后阅读。"
        else ->
            "该章节需要在快看漫画官方页面登录、购买或解锁后阅读。"
    }
}
