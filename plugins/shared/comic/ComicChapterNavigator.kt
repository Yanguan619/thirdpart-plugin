package com.dsh.vbz.plugin.comic

/**
 * 章节导航的纯逻辑状态机：按完整章节顺序维护当前章节。
 *
 * 不负责加载或判断网络；锁定章节也是合法当前章节，由阅读器展示锁定说明。
 * 到第一话/最后一话时 movePrevious/moveNext 返回 null 且不越界。
 */
class ComicChapterNavigator(
    chapters: List<ComicChapter>,
    initialChapterId: String? = null,
    initialIndex: Int = 0
) {
    private val chapterList: List<ComicChapter> = chapters.toList()

    val chapters: List<ComicChapter>
        get() = chapterList

    var currentIndex: Int = resolveInitialIndex(chapterList, initialChapterId, initialIndex)
        private set

    val currentChapter: ComicChapter?
        get() = chapterList.getOrNull(currentIndex)

    val previousChapter: ComicChapter?
        get() = chapterList.getOrNull(currentIndex - 1)

    val nextChapter: ComicChapter?
        get() = chapterList.getOrNull(currentIndex + 1)

    val hasPreviousChapter: Boolean
        get() = previousChapter != null

    val hasNextChapter: Boolean
        get() = nextChapter != null

    fun movePrevious(): ComicChapter? {
        if (currentIndex <= 0 || chapterList.isEmpty()) return null
        currentIndex -= 1
        return currentChapter
    }

    fun moveNext(): ComicChapter? {
        if (currentIndex < 0 || currentIndex >= chapterList.lastIndex) return null
        currentIndex += 1
        return currentChapter
    }

    fun selectChapter(id: String): Boolean {
        val index = chapterList.indexOfFirst { it.id == id }
        if (index < 0) return false
        currentIndex = index
        return true
    }

    fun selectChapterAt(index: Int): Boolean {
        if (index !in chapterList.indices) return false
        currentIndex = index
        return true
    }

    private fun resolveInitialIndex(
        chapters: List<ComicChapter>,
        initialChapterId: String?,
        initialIndex: Int
    ): Int {
        if (chapters.isEmpty()) return -1
        if (!initialChapterId.isNullOrBlank()) {
            val byId = chapters.indexOfFirst { it.id == initialChapterId }
            if (byId >= 0) return byId
        }
        return initialIndex.coerceIn(0, chapters.lastIndex)
    }
}
