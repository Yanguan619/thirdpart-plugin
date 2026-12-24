package com.dsh.vbz.plugin.legado

import com.fleeksoft.ksoup.Ksoup
import com.fleeksoft.ksoup.nodes.Element
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URI
import java.net.URLEncoder

/**
 * Legado 规则的离线执行子集。
 *
 * 支持：
 * - URL 模板：`{{key}}`、`{{page}}`、`<searchKey>`、`<page>`、`@js:`；
 * - 规则前缀：`@css:选择器[@属性]`、`@json:路径`、`@js:脚本`；
 * - Legado 传统语法：`class.foo@tag.a@href`、`class.content@html`、`text` 等；
 * - 字段提取后的相对地址解析与空白/HTML 实体清理。
 *
 * 不执行宿主 Java 反射、文件访问或网络；脚本沙箱见 [LegadoJsSandbox]。
 */
class LegadoRuleEngine(
    private val js: LegadoJsSandbox = LegadoJsSandbox()
) {
    private val json = Json { isLenient = true }

    /** 渲染 searchUrl / exploreUrl 模板并解析为绝对地址。 */
    fun resolveRequestUrl(
        template: String,
        baseUrl: String,
        key: String = "",
        page: Int = 1
    ): String {
        val raw = template.trim()
        require(raw.isNotEmpty()) { "书源未配置请求地址规则" }
        val rendered = if (raw.startsWith("@js:", ignoreCase = true)) {
            js.evaluate(
                raw.substring(4).trim(),
                mapOf(
                    "key" to encodeKey(key),
                    "rawKey" to key,
                    "page" to page.toString(),
                    "baseUrl" to baseUrl
                )
            ).trim()
        } else {
            renderTemplate(raw, baseUrl, key, page)
        }
        require(rendered.isNotBlank()) { "书源请求地址渲染结果为空" }
        return resolveUrl(baseUrl, rendered)
            ?: throw IllegalArgumentException("书源请求地址不是有效 URL")
    }

    fun renderTemplate(template: String, baseUrl: String, key: String, page: Int): String {
        var out = template
            .replace("<searchKey>", encodeKey(key))
            .replace("<searchPage>", page.toString())
            .replace("<page>", page.toString())
            .replace("\${key}", encodeKey(key))
            .replace("\${page}", page.toString())
        val pattern = Regex("\\{\\{(.*?)}}", RegexOption.DOT_MATCHES_ALL)
        out = pattern.replace(out) { match ->
            val expression = match.groupValues[1].trim()
            if (expression.isEmpty()) {
                ""
            } else {
                js.evaluate(
                    expression,
                    mapOf(
                        "key" to encodeKey(key),
                        "rawKey" to key,
                        "searchKey" to encodeKey(key),
                        "page" to page.toString(),
                        "baseUrl" to baseUrl
                    )
                ).trim()
            }
        }
        if (out.contains("@js:", ignoreCase = false) && out.startsWith("@js:").not()) {
            // 模板中间夹带 @js: 的情况不做任意拼接，避免绕过白名单。
            val idx = out.indexOf("@js:", ignoreCase = true)
            if (idx >= 0) {
                val before = out.substring(0, idx)
                val script = out.substring(idx + 4).trim()
                out = before + js.evaluate(script, mapOf("baseUrl" to baseUrl, "key" to encodeKey(key)))
            }
        }
        return out.trim()
    }

    fun selectElements(html: String, rule: String): List<Element> {
        val raw = rule.trim()
        if (raw.isEmpty()) return emptyList()
        if (raw.startsWith("@js:", ignoreCase = true)) return emptyList()
        if (raw.startsWith("@css:", ignoreCase = true)) {
            val spec = raw.substring(5).trim()
            val split = splitAttr(spec)
            val css = split.first.ifBlank { "*" }
            return runCatching { Ksoup.parse(html).select(css) }.getOrDefault(emptyList())
        }
        if (raw.startsWith("@json:", ignoreCase = true)) return emptyList()
        val css = legacySelector(raw)
        if (css.isBlank()) return emptyList()
        return runCatching { Ksoup.parse(html).select(css) }.getOrDefault(emptyList())
    }

    /** 从完整 HTML 中提取单个字段（详情/目录/正文规则）。 */
    fun extractOne(
        html: String,
        rule: String,
        baseUrl: String,
        context: Map<String, String> = emptyMap()
    ): String {
        val raw = rule.trim()
        if (raw.isEmpty()) return ""
        if (raw.startsWith("@js:", ignoreCase = true)) {
            val result = js.evaluate(
                raw.substring(4).trim(),
                mapOf("src" to html, "baseUrl" to baseUrl) + context
            )
            return cleanText(result)
        }
        if (raw.startsWith("@json:", ignoreCase = true)) {
            return extractJson(html, raw.substring(6).trim())
        }
        val doc = runCatching { Ksoup.parse(html, baseUrl) }.getOrNull() ?: return ""
        return extractFromElement(doc, raw, baseUrl, context)
    }

    fun extractAll(
        html: String,
        rule: String,
        baseUrl: String,
        context: Map<String, String> = emptyMap()
    ): List<String> {
        val raw = rule.trim()
        if (raw.isEmpty()) return emptyList()
        if (raw.startsWith("@js:", ignoreCase = true)) {
            val value = js.evaluate(
                raw.substring(4).trim(),
                mapOf("src" to html, "baseUrl" to baseUrl) + context
            )
            return listOf(cleanText(value)).filter { it.isNotEmpty() }
        }
        if (raw.startsWith("@json:", ignoreCase = true)) {
            return listOf(extractJson(html, raw.substring(6).trim())).filter { it.isNotEmpty() }
        }
        val doc = runCatching { Ksoup.parse(html, baseUrl) }.getOrNull() ?: return emptyList()
        val spec = parseSpec(raw)
        if (spec.css.isBlank()) return emptyList()
        return runCatching { doc.select(spec.css) }.getOrDefault(emptyList())
            .map { readValue(it, spec.attr, baseUrl, context) }
            .map(::cleanText)
            .filter { it.isNotEmpty() }
    }

    fun extractFromElement(
        element: Element,
        rule: String,
        baseUrl: String,
        context: Map<String, String> = emptyMap()
    ): String {
        val raw = rule.trim()
        if (raw.isEmpty()) return cleanText(element.text())
        // `||` 取第一个非空结果，`&&` 拼接多个结果（Legado 多字段规则）。
        splitTopLevel(raw, "||")?.let { parts ->
            return parts.asSequence()
                .map { extractFromElement(element, it, baseUrl, context) }
                .firstOrNull { it.isNotBlank() }
                .orEmpty()
        }
        splitTopLevel(raw, "&&")?.let { parts ->
            return parts
                .map { extractFromElement(element, it, baseUrl, context) }
                .filter { it.isNotBlank() }
                .joinToString("\n")
        }
        parseJsBlock(raw)?.let { (baseRule, script) ->
            val baseValue = if (baseRule.isBlank()) {
                cleanText(element.text())
            } else {
                extractFromElement(element, baseRule, baseUrl, context)
            }
            val result = js.evaluate(
                script,
                mapOf(
                    "result" to baseValue,
                    "src" to element.outerHtml(),
                    "text" to element.text(),
                    "baseUrl" to baseUrl
                ) + context
            )
            return cleanText(result)
        }
        if (raw.startsWith("@js:", ignoreCase = true)) {
            val result = js.evaluate(
                raw.substring(4).trim(),
                mapOf(
                    "src" to element.outerHtml(),
                    "text" to element.text(),
                    "baseUrl" to baseUrl
                ) + context
            )
            return cleanText(result)
        }
        if (raw.startsWith("@json:", ignoreCase = true)) {
            return extractJson(element.outerHtml(), raw.substring(6).trim())
        }
        val spec = parseSpec(raw)
        if (spec.css.isBlank()) {
            return readValue(element, spec.attr, baseUrl, context).let(::cleanText)
        }
        val target = runCatching { element.select(spec.css).firstOrNull() }.getOrNull()
            ?: return ""
        return cleanText(readValue(target, spec.attr, baseUrl, context))
    }

    fun extractListFromElement(
        element: Element,
        rule: String,
        baseUrl: String,
        context: Map<String, String> = emptyMap()
    ): List<String> {
        val raw = rule.trim()
        if (raw.isEmpty()) return listOf(cleanText(element.text())).filter { it.isNotEmpty() }
        if (raw.startsWith("@js:", ignoreCase = true)) {
            return extractAll(element.outerHtml(), raw, baseUrl, context)
        }
        val spec = parseSpec(raw)
        if (spec.css.isBlank()) return emptyList()
        return runCatching { element.select(spec.css) }.getOrDefault(emptyList())
            .map { cleanText(readValue(it, spec.attr, baseUrl, context)) }
            .filter { it.isNotEmpty() }
    }

    fun resolveUrl(baseUrl: String, href: String): String? {
        val value = href.trim()
        if (value.isEmpty()) return null
        if (value.startsWith("javascript:", ignoreCase = true)) return null
        return runCatching { URI(baseUrl).resolve(value).toString() }.getOrNull()
    }

    private data class RuleSpec(val css: String, val attr: String)

    private fun parseSpec(rule: String): RuleSpec {
        var raw = rule.trim()
        var explicitAttr: String? = null
        if (raw.startsWith("@css:", ignoreCase = true)) {
            val split = splitAttr(raw.substring(5).trim())
            raw = split.first
            explicitAttr = split.second
            return RuleSpec(raw, explicitAttr.orEmpty().ifBlank { "text" })
        }
        val parts = raw.split("@").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return RuleSpec("", "text")
        // 纯属性（href/src/text/html）直接作用于当前元素。
        val last = parts.last()
        if (parts.size == 1 && last in KNOWN_ATTRS) {
            return RuleSpec("", last)
        }
        val attr = if (last in KNOWN_ATTRS) last else ""
        val selectors = if (attr.isEmpty()) parts else parts.dropLast(1)
        val cssParts = selectors.mapNotNull { token -> legacyTokenToCss(token) }
        return RuleSpec(cssParts.joinToString(" "), attr.ifBlank { "text" })
    }

    private fun splitAttr(spec: String): Pair<String, String> {
        // `@css:selector@attr`；只把最后一个 @ 当属性分隔符。
        val idx = spec.lastIndexOf('@')
        if (idx <= 0) return spec.trim() to "text"
        val candidate = spec.substring(idx + 1).trim()
        if (candidate in KNOWN_ATTRS || candidate.matches(Regex("^[A-Za-z0-9_:-]{1,32}$"))) {
            return spec.substring(0, idx).trim() to candidate
        }
        return spec.trim() to "text"
    }

    private fun legacySelector(rule: String): String {
        val spec = parseSpec(rule)
        return spec.css
    }

    private fun legacyTokenToCss(token: String): String? {
        val t = token.trim()
        if (t.isEmpty()) return null
        if (t.startsWith("@")) return null
        if (t.startsWith("[") && t.endsWith("]")) return normalizeAttrSelector(t)
        return when {
            t.startsWith("class.") -> t.removePrefix("class.")
                .split(',')
                .joinToString(", ") { "." + it.trim() }
            t.startsWith("id.") -> "#" + t.removePrefix("id.").trim()
            t.startsWith("tag.") -> indexedTagToCss(t.removePrefix("tag.").trim())
            t.startsWith("children") -> "> *"
            t == "text" || t == "html" -> null
            t.matches(Regex("^[a-zA-Z][a-zA-Z0-9-]*$")) -> t
            else -> t
        }
    }

    /** `tag.span.0` / `tag.dd.1` 表示同名标签中第 N 个（0 起始）。 */
    private fun indexedTagToCss(body: String): String {
        val match = Regex("^([A-Za-z][A-Za-z0-9-]*)\\.(\\d+)$").matchEntire(body) ?: return body
        val tag = match.groupValues[1]
        val index = match.groupValues[2].toIntOrNull() ?: return body
        return "$tag:nth-of-type(${index + 1})"
    }

    private fun normalizeAttrSelector(token: String): String {
        val match = Regex("^\\[([A-Za-z0-9_:-]+)=([^\\]'\"\\s]+)]$").matchEntire(token)
            ?: return token
        return "[${match.groupValues[1]}='${match.groupValues[2]}']"
    }

    private fun splitTopLevel(rule: String, separator: String): List<String>? {
        if (rule.startsWith("@js:", ignoreCase = true) ||
            rule.startsWith("@json:", ignoreCase = true) ||
            rule.contains("<js>", ignoreCase = true)
        ) {
            return null
        }
        if (!rule.contains(separator)) return null
        val parts = rule.split(separator).map { it.trim() }.filter { it.isNotEmpty() }
        return parts.takeIf { it.size > 1 }
    }

    private fun parseJsBlock(rule: String): Pair<String, String>? {
        val match = Regex("(?is)<js>(.*?)</js>").find(rule) ?: return null
        val base = rule.substring(0, match.range.first).trim()
        val script = match.groupValues[1].trim()
        return base to script
    }

    private fun readValue(
        element: Element,
        attr: String,
        baseUrl: String,
        context: Map<String, String>
    ): String = when (attr.lowercase()) {
        "", "text" -> element.text()
        "html", "outerhtml" -> element.outerHtml()
        "ownhtml", "innerhtml" -> element.html()
        "href", "src" -> {
            val raw = element.attr(attr).trim()
            resolveUrl(baseUrl, raw) ?: raw
        }
        else -> element.attr(attr)
    }

    private fun extractJson(source: String, path: String): String {
        val root = runCatching { json.parseToJsonElement(source) }.getOrNull() ?: return ""
        var current: JsonElement = root
        val cleanPath = path.removePrefix("$.").removePrefix("$")
        if (cleanPath.isNotBlank()) {
            for (segment in cleanPath.split('.')) {
                current = when (val node = current) {
                    is JsonObject -> node[segment] ?: return ""
                    is JsonArray -> {
                        val index = segment.toIntOrNull() ?: return ""
                        node.getOrNull(index) ?: return ""
                    }
                    else -> return ""
                }
                if (current is JsonPrimitive) {
                    val text = current.content
                    if (!current.isString && text == "null") return ""
                    return text
                }
            }
        }
        return when (current) {
            is JsonPrimitive -> if (!current.isString && current.content == "null") "" else current.content
            is JsonArray -> current.joinToString("\n") { element ->
                (element as? JsonPrimitive)?.content.orEmpty()
            }
            else -> current.toString()
        }
    }

    private fun cleanText(raw: String): String = raw
        .replace("\u00a0", " ")
        .replace(Regex("[ \\t\\x0B\\f\\r]+"), " ")
        .replace(Regex("\\n{3,}"), "\n\n")
        .trim()

    private fun encodeKey(value: String): String =
        runCatching { URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20") }
            .getOrDefault("")

    private companion object {
        val KNOWN_ATTRS = setOf(
            "text", "html", "ownHtml", "outerHtml", "href", "src", "title",
            "alt", "content", "value", "data-src", "data-original"
        ).map { it.lowercase() }.toSet()
    }
}
