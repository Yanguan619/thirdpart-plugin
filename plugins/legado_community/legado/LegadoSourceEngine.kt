package com.dsh.vbz.plugin.legado

import com.fleeksoft.ksoup.Ksoup
import java.io.IOException
import java.util.Base64

data class LegadoWork(
    val title: String,
    val author: String = "",
    val intro: String = "",
    val kind: String = "",
    val coverUrl: String = "",
    val bookUrl: String,
    val lastChapter: String = ""
)

data class LegadoChapter(
    val title: String,
    val url: String
)

/**
 * 单个 Legado 书源的请求/解析流水线。
 *
 * 所有请求地址先通过 [LegadoHostPolicy] 校验（只允许 bookSourceUrl 主机及其子域），
 * 网络层再禁止 Cookie/Authorization、自动跨域跳转和私有地址。规则引擎只在宿主
 * 提供的 HTML/JSON 上运行，不把网络能力暴露给 JS。
 */
class LegadoSourceEngine(
    private val source: LegadoBookSource,
    private val transport: LegadoTransport,
    private val rules: LegadoRuleEngine = LegadoRuleEngine()
) {
    private val policy = LegadoHostPolicy(source.bookSourceUrl)
    private val baseUrl = source.bookSourceUrl.trim().let { if (it.endsWith("/")) it else "$it/" }

    suspend fun search(keyword: String, page: Int = 1): List<LegadoWork> {
        val url = requestUrl(source.searchUrl, keyword, page)
        val html = fetch(url)
        val listRule = source.ruleSearch.bookList.trim()
        val elements = if (listRule.isBlank()) {
            listOf(Ksoup.parse(html, url))
        } else {
            rules.selectElements(html, listRule)
        }
        return elements.mapNotNull { element ->
            val title = rules.extractFromElement(element, source.ruleSearch.name, url)
                .ifBlank { rules.extractFromElement(element, "text", url) }
            if (title.isBlank()) return@mapNotNull null
            val bookHref = rules.extractFromElement(element, source.ruleSearch.bookUrl, url)
            val bookUrl = rules.resolveUrl(url, bookHref)
                ?.takeIf(::isAllowedRequestUrl)
                ?: return@mapNotNull null
            val cover = rules.extractFromElement(element, source.ruleSearch.coverUrl, url)
                .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
            LegadoWork(
                title = title,
                author = rules.extractFromElement(element, source.ruleSearch.author, url),
                intro = rules.extractFromElement(element, source.ruleSearch.intro, url),
                kind = rules.extractFromElement(element, source.ruleSearch.kind, url),
                coverUrl = cover.orEmpty(),
                bookUrl = bookUrl,
                lastChapter = rules.extractFromElement(element, source.ruleSearch.lastChapter, url)
            )
        }
    }

    suspend fun detail(bookUrl: String): LegadoWork {
        requireAllowedRequestUrl(bookUrl)
        val html = fetch(bookUrl)
        val rule = source.ruleBookInfo
        val title = rules.extractOne(html, rule.name, bookUrl)
            .ifBlank { rules.extractOne(html, "tag.h1@text", bookUrl) }
            .ifBlank { bookUrl.substringAfterLast('/').ifBlank { source.bookSourceName } }
        val cover = rules.extractOne(html, rule.coverUrl, bookUrl)
            .takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
        return LegadoWork(
            title = title,
            author = rules.extractOne(html, rule.author, bookUrl),
            intro = rules.extractOne(html, rule.intro, bookUrl),
            kind = rules.extractOne(html, rule.kind, bookUrl),
            coverUrl = cover.orEmpty(),
            bookUrl = bookUrl
        )
    }

    suspend fun chapters(bookUrl: String): List<LegadoChapter> {
        requireAllowedRequestUrl(bookUrl)
        val bookHtml = fetch(bookUrl)
        val tocRule = source.ruleBookInfo.tocUrl.trim()
        val tocUrl = if (tocRule.isBlank()) {
            bookUrl
        } else {
            val raw = rules.extractOne(bookHtml, tocRule, bookUrl)
            rules.resolveUrl(bookUrl, raw)?.also { requireAllowedRequestUrl(it) } ?: bookUrl
        }
        val tocHtml = if (tocUrl == bookUrl) bookHtml else fetch(tocUrl)
        val listRule = source.ruleToc.chapterList.trim()
        val elements = rules.selectElements(tocHtml, listRule)
        return elements.mapNotNull { element ->
            val name = rules.extractFromElement(element, source.ruleToc.chapterName, tocUrl)
                .ifBlank { rules.extractFromElement(element, "text", tocUrl) }
            val href = rules.extractFromElement(element, source.ruleToc.chapterUrl, tocUrl)
            val url = rules.resolveUrl(tocUrl, href)?.takeIf(::isAllowedRequestUrl) ?: return@mapNotNull null
            if (name.isBlank()) return@mapNotNull null
            LegadoChapter(title = name, url = url)
        }
    }

    suspend fun content(chapterUrl: String): Pair<String, String> {
        requireAllowedRequestUrl(chapterUrl)
        val html = fetch(chapterUrl)
        val raw = rules.extractOne(html, source.ruleContent.content, chapterUrl)
        if (raw.isBlank()) {
            throw LegadoRuleException("正文规则没有匹配到内容，可能是站点改版或需要登录。")
        }
        return htmlToText(raw) to chapterUrl
    }

    suspend fun fetch(url: String): String {
        requireAllowedRequestUrl(url)
        val response = try {
            transport.get(url, source.headers)
        } catch (e: IOException) {
            throw LegadoRuleException("Legado 书源网络请求失败：${e.message ?: "未知错误"}", e)
        }
        if (response.code == 401 || response.code == 403) {
            throw LegadoRuleException("书源返回 HTTP ${response.code}，可能需要登录、付费或验证码；请在官方页面处理。")
        }
        if (response.code !in 200..299) {
            throw LegadoRuleException("书源返回 HTTP ${response.code}。")
        }
        return response.body
    }

    private fun requestUrl(template: String, keyword: String, page: Int): String {
        val rendered = try {
            rules.resolveRequestUrl(
                template = template,
                baseUrl = baseUrl,
                key = keyword,
                page = page
            )
        } catch (e: Exception) {
            throw LegadoRuleException("书源搜索地址规则无效：${e.message ?: "解析失败"}", e)
        }
        requireAllowedRequestUrl(rendered)
        return rendered
    }

    private fun isAllowedRequestUrl(url: String): Boolean = policy.validate(url)

    private fun requireAllowedRequestUrl(url: String) {
        if (!policy.validate(url)) {
            throw LegadoRuleException("已阻止访问书源域名白名单之外的地址：$url")
        }
    }

    private fun htmlToText(raw: String): String {
        val normalized = raw
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</p\\s*>"), "\n")
            .replace(Regex("(?i)</div\\s*>"), "\n")
            .replace(Regex("(?i)<(script|style)[^>]*>.*?</\\1>", setOf(RegexOption.DOT_MATCHES_ALL)), "")
        return if (normalized.contains('<') && normalized.contains('>')) {
            Ksoup.parse(normalized, "").wholeText()
                .lines()
                .joinToString("\n") { line ->
                    line.trim().replace(Regex("[ \t]+"), " ")
                }
                .trim()
        } else {
            normalized.trim()
        }
    }

    companion object {
        fun encodeId(url: String): String =
            Base64.getUrlEncoder().withoutPadding().encodeToString(url.toByteArray(Charsets.UTF_8))

        fun decodeId(id: String): String? = runCatching {
            String(Base64.getUrlDecoder().decode(id), Charsets.UTF_8)
        }.getOrNull()
    }
}

class LegadoRuleException(message: String, cause: Throwable? = null) : Exception(message, cause)
