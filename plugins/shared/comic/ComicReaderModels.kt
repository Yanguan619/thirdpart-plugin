package com.dsh.vbz.plugin.comic

/**
 * 漫画章节元数据。
 *
 * [locked] 为 true 时共享阅读器不会调用 [ComicReaderSource.loadPages]，
 * 只显示锁定说明，并在用户点击后通过 onOpenWeb 回调交给站点打开官方 WebView。
 * [lockReason] 是展示给用户的中文说明，留空时阅读器使用统一默认文案。
 */
data class ComicChapter(
    val id: String,
    val title: String,
    val locked: Boolean = false,
    val lockReason: String? = null
)

/**
 * 章节内的一页图片。
 *
 * [index] 是该页在章节内的 0 基顺序号；[url] 可以只是站点内部页标识或图片地址，
 * 由站点在 [ComicReaderSource.loadPageImage] 中解释。[headers] 可携带请求所需
 * 的 Referer、User-Agent 等（例如站点自行生成签名时使用），阅读器不会自动带 Cookie。
 */
data class ComicPage(
    val index: Int,
    val url: String,
    val headers: Map<String, String> = emptyMap()
)

/**
 * 站点需要实现的数据源。
 *
 * - [loadPages] 只会在章节未锁定时调用；站点自行处理签名、headers 与解析。
 * - [loadPageImage] 返回图片原始字节（已按站点规则解密后），只由阅读器放在内存中。
 *   站点不要写磁盘、书架、备份或 Room/DataStore。
 * 阅读器在 IO 线程调用这两个方法，站点可以自行再切线程。
 */
interface ComicReaderSource {
    suspend fun loadPages(chapter: ComicChapter): List<ComicPage>

    suspend fun loadPageImage(page: ComicPage): ByteArray
}

/**
 * 站点抛出的可读错误。message 会直接展示给用户，建议使用简短中文。
 * 阅读器对 IOException 等常见网络异常另有中文兜底提示。
 */
open class ComicReaderException(
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/** 章节加载结果；锁定章节不会调用数据源。 */
sealed interface ComicChapterLoad {
    data class Ready(
        val chapter: ComicChapter,
        val pages: List<ComicPage>
    ) : ComicChapterLoad

    data class Locked(
        val chapter: ComicChapter,
        val message: String
    ) : ComicChapterLoad
}

object ComicReaderPolicy {
    const val DEFAULT_LOCK_MESSAGE = "本章需要登录、购买或解锁后才能在官方页面阅读。"

    fun canLoadNativePages(chapter: ComicChapter): Boolean = !chapter.locked

    fun lockMessage(chapter: ComicChapter): String {
        return chapter.lockReason?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_LOCK_MESSAGE
    }

    /** 把页码限制在有效范围；空列表返回 0。 */
    fun clampPage(index: Int, pageCount: Int): Int {
        if (pageCount <= 0) return 0
        return index.coerceIn(0, pageCount - 1)
    }
}

/**
 * 加载一个章节的页面列表。
 *
 * 锁定章节在这里被拦截，保证不会调用 [ComicReaderSource.loadPages]。
 * 站点无需自己判断 locked；阅读器 UI 也会用同一策略分支。
 */
suspend fun ComicReaderSource.loadChapterPages(chapter: ComicChapter): ComicChapterLoad {
    if (!ComicReaderPolicy.canLoadNativePages(chapter)) {
        return ComicChapterLoad.Locked(chapter, ComicReaderPolicy.lockMessage(chapter))
    }
    return ComicChapterLoad.Ready(chapter, loadPages(chapter))
}
