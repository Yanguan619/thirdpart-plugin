package com.dsh.vbz.plugin.bilibilimanga

/** 搜索输入：支持关键词、mc 编号、官网详情链接或阅读链接。 */
object BilibiliMangaInput {
    private val numericId = Regex("^\\d{3,}$")
    private val URL_DETAIL_ID = Regex(
        """(?:https?://)?(?:m\.)?manga\.bilibili\.com/(?:m/)?detail/(?:mc|fc)(\d+)""",
        RegexOption.IGNORE_CASE
    )
    private val URL_READER_ID = Regex(
        """(?:https?://)?(?:m\.)?manga\.bilibili\.com/(?:m/)?mc(\d+)/\d+""",
        RegexOption.IGNORE_CASE
    )
    private val MC_ID = Regex("""^mc(\d+)$""", RegexOption.IGNORE_CASE)

    fun normalizeQuery(raw: String): String = raw.trim().replace(Regex("\\s+"), " ")

    fun extractComicId(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (numericId.matches(text)) return text
        URL_DETAIL_ID.find(text)?.let { return it.groupValues[1] }
        URL_READER_ID.find(text)?.let { return it.groupValues[1] }
        if (text.contains("://") || text.contains('/') || text.contains('.')) return null
        return MC_ID.find(text)?.groupValues?.get(1)
    }
}
