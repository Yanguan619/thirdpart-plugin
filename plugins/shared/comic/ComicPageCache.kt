package com.dsh.vbz.plugin.comic

/** 内存页缓存的键：章节 + 页序号 + 页地址，避免跨章节同 URL 误命中。 */
data class ComicPageKey(
    val chapterId: String,
    val pageIndex: Int,
    val url: String
)

fun ComicPage.cacheKey(chapter: ComicChapter): ComicPageKey =
    ComicPageKey(chapterId = chapter.id, pageIndex = index, url = url)

/**
 * 线程安全的内存 LRU 页缓存，只保存站点返回的图片字节，不落盘。
 *
 * 容量按页数和字节数双重限制：
 * - 默认最多 32 页 / 64 MB，保证竖滑阅读回看前几页时仍命中内存缓存；
 * - 超过限制时从最久未使用的条目开始淘汰；
 * - 单张图片本身超过 maxBytes 时允许作为唯一条目短暂保留（避免同一页反复重下），
 *   其余条目会被淘汰。
 */
class ComicPageCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxBytes: Long = DEFAULT_MAX_BYTES
) {
    init {
        require(maxEntries > 0) { "maxEntries 必须大于 0" }
        require(maxBytes > 0L) { "maxBytes 必须大于 0" }
    }

    private val entries = object : LinkedHashMap<ComicPageKey, ByteArray>(16, 0.75f, true) {}
    private var bytes = 0L

    @Synchronized
    fun get(key: ComicPageKey): ByteArray? = entries[key]

    @Synchronized
    fun put(key: ComicPageKey, value: ByteArray) {
        if (value.isEmpty()) return
        entries.remove(key)?.let { bytes -= it.size }
        entries[key] = value
        bytes += value.size
        val iterator = entries.entries.iterator()
        while (iterator.hasNext() &&
            (entries.size > maxEntries || (bytes > maxBytes && entries.size > 1))
        ) {
            val eldest = iterator.next()
            bytes -= eldest.value.size
            iterator.remove()
        }
    }

    @Synchronized
    fun remove(key: ComicPageKey): ByteArray? {
        val removed = entries.remove(key) ?: return null
        bytes -= removed.size
        return removed
    }

    @Synchronized
    fun clear() {
        entries.clear()
        bytes = 0L
    }

    @Synchronized
    fun contains(key: ComicPageKey): Boolean = entries.containsKey(key)

    @Synchronized
    fun size(): Int = entries.size

    @Synchronized
    fun totalBytes(): Long = bytes

    @Synchronized
    fun keys(): List<ComicPageKey> = entries.keys.toList()

    companion object {
        const val DEFAULT_MAX_ENTRIES = 32
        const val DEFAULT_MAX_BYTES = 64L * 1024 * 1024
    }
}
