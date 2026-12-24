package com.dsh.vbz.plugin.zymk

/**
 * 原生阅读数据模型（Mihon 式：章节 -> 图片页）。
 *
 * 仅覆盖匿名公开/免费章节：不携带 Cookie/token，不抓取/解析章节正文文字；
 * 锁定/付费/会员章节只返回锁定状态，不提供任何图片地址。
 */
data class ZymkKanmanRef(
    val comicId: String,
    /** kanman 章节 URL 去掉 `.html` 后的 file / chapter_newid。 */
    val chapterFile: String,
    /** 官方 kanman 章节页；同时作为 chapterinfo API 的 Referer。 */
    val chapterUrl: String
)

data class ZymkKanmanChapterLock(
    val chapterFile: String,
    val title: String,
    val locked: Boolean
)

/** 单章图片接口结果；锁定章节的 [imageUrls] 恒为空，不暴露/加载任何图片。 */
data class ZymkChapterContent(
    val chapterName: String,
    val chapterFile: String,
    val locked: Boolean,
    val lockReason: String? = null,
    val imageUrls: List<String> = emptyList(),
    val price: Int = 0,
    val isVip: Boolean = false
)

/**
 * 图片 CDN 返回 403/404/410。
 * [refreshable] 仅在 auth_key 已过期（403）或链接失效（404/410）时为 true，
 * 由阅读数据源按需刷新页面列表后重试一次；新鲜 URL 的 403 不重试。
 */
class ZymkImageExpiredException(
    message: String,
    val refreshable: Boolean
) : ZhiyinMankeException(message)

/** 交给共享阅读器的章节条目（纯数据，映射为 `ComicChapter` 在接入层完成）。 */
data class ZymkReaderChapter(
    val id: String,
    val title: String,
    val locked: Boolean = false,
    val lockReason: String? = null
)

/** 一次原生阅读会话：zymk 作品 ID、按阅读顺序排列的章节、当前/起始章节。 */
data class ZymkReaderSession(
    val comicId: String,
    val chapters: List<ZymkReaderChapter>,
    val initialChapterId: String,
    val currentChapterId: String? = null
)

/**
 * 把 zymk 详情页解析出的章节列表转成共享 reader 的章节：
 *
 * - zymk `#chapterList` 是官网公开免费目录（实测只列到 kanman 免费章边界之前），
 *   官网按最新在前排列；阅读器需要 1→N 的阅读顺序，因此反转后传入。
 * - `og:novel:latest_chapter_*` 指向的最新话若不在 `#chapterList` 中（实测 145/857/2895
 *   均为 kanman `li.item.lock` 付费/会员章，38 在列表内为免费），标记为 locked 并给出
 *   说明，由共享阅读器展示锁定页并回调 onOpenWeb，绝不调用 loadPages/图片接口。
 */
object ZymkReaderChapters {
    const val LATEST_LOCK_REASON =
        "最新章节未出现在官网免费目录中，可能为付费或会员章节；请在官方页面登录、购买或解锁后阅读。"
    const val MEMBER_LOCK_REASON =
        "该章节在官网标注为会员专属，请在官方页面登录、购买或解锁后阅读。"

    fun fromDetail(detail: ZymkDetail): List<ZymkReaderChapter> {
        val ordered = detail.chapters.asReversed().map { chapter ->
            // 「会员专属」是官网公开标题；按无法确认/会员内容从保守处理，不调用 loadPages/图片接口。
            val memberOnly = chapter.title.contains("会员专属") ||
                chapter.title.contains("VIP", ignoreCase = true)
            ZymkReaderChapter(
                id = chapter.id,
                title = chapter.title,
                locked = memberOnly,
                lockReason = if (memberOnly) MEMBER_LOCK_REASON else null
            )
        }
        val latest = detail.latestChapter
        val extraLatest = if (latest != null && detail.chapters.none { it.id == latest.id }) {
            listOf(
                ZymkReaderChapter(
                    id = latest.id,
                    title = latest.title,
                    locked = true,
                    lockReason = LATEST_LOCK_REASON
                )
            )
        } else {
            emptyList()
        }
        return (ordered + extraLatest).distinctBy { it.id }
    }
}
