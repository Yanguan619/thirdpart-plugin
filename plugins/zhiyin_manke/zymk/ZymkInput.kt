package com.dsh.vbz.plugin.zymk

import java.net.URI
import java.util.Locale

/**
 * 搜索输入归一化与官网链接识别。
 *
 * 支持直接粘贴 `https://www.zymk.cn/38/`、章节链接 `https://www.zymk.cn/38/3889.html`
 * 或移动端 `https://m.zymk.cn/38/`，自动打开对应作品详情；其他站点链接一律按普通关键词
 * 处理，不会把站外 ID 当成本站作品。
 */
object ZymkInput {
    const val MAX_QUERY_LENGTH = 60
    private val ID_PATTERN = Regex("""^[1-9]\d{0,8}$""")
    private val WHITESPACE = Regex("""\s+""")

    fun normalizeQuery(raw: String): String =
        raw.trim().replace(WHITESPACE, " ").take(MAX_QUERY_LENGTH)

    fun extractComicId(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        if (ID_PATTERN.matches(text)) return text
        val candidate = when {
            text.startsWith("//") -> "https:$text"
            text.startsWith("http://", ignoreCase = true) ||
                text.startsWith("https://", ignoreCase = true) -> text
            text.contains("zymk.cn", ignoreCase = true) && !text.contains("://") -> "https://$text"
            else -> return null
        }
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return null
        val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return null
        if (host != "zymk.cn" && !host.endsWith(".zymk.cn")) return null
        val segment = uri.path.orEmpty()
            .split('/')
            .firstOrNull { it.isNotBlank() }
            ?: return null
        return segment.takeIf { ID_PATTERN.matches(it) }
    }
}
