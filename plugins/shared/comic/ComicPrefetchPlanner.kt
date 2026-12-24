package com.dsh.vbz.plugin.comic

/**
 * 相邻页预取选择逻辑（纯函数，便于单测）。
 *
 * 顺序：当前页之后的相邻页优先，其次前面的相邻页；不包含当前页、越界页或已加载页。
 */
object ComicPrefetchPlanner {
    fun adjacentIndices(
        currentIndex: Int,
        pageCount: Int,
        radius: Int = 1
    ): List<Int> {
        if (pageCount <= 0 || currentIndex !in 0 until pageCount || radius <= 0) {
            return emptyList()
        }
        val result = ArrayList<Int>(radius * 2)
        for (distance in 1..radius) {
            val next = currentIndex + distance
            if (next < pageCount) result.add(next)
            val previous = currentIndex - distance
            if (previous >= 0) result.add(previous)
        }
        return result
    }

    fun plan(
        currentIndex: Int,
        pageCount: Int,
        loadedIndices: Set<Int>,
        radius: Int = 1,
        maxCount: Int = 2
    ): List<Int> {
        if (maxCount <= 0) return emptyList()
        return adjacentIndices(currentIndex, pageCount, radius)
            .asSequence()
            .filter { it !in loadedIndices }
            .take(maxCount)
            .toList()
    }
}
