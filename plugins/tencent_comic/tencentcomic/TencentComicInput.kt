package com.dsh.vbz.plugin.tencentcomic

/**
 * Normalizes user input for the search box.
 *
 * A work can be opened either by a search keyword (title / author) or by
 * pasting a public ac.qq.com work link / numeric comic id.
 */
object TencentComicInput {
    private val numericId = Regex("^\\d{4,}$")
    private val URL_ID = Regex(
        "(?:https?://)?(?:(?:m|www)\\.)?ac\\.qq\\.com/(?:Comic/comicInfo/id|comic/index/id|ComicView/index/id)/(\\d+)",
        RegexOption.IGNORE_CASE
    )

    fun normalizeQuery(raw: String): String =
        raw.trim().replace(Regex("\\s+"), " ")

    fun extractComicId(raw: String): String? {
        val text = raw.trim()
        if (numericId.matches(text)) return text
        return URL_ID.find(text)?.groupValues?.get(1)
    }
}
