package com.dsh.vbz.plugin.samanhua

import java.util.Locale

/**
 * 纯 Kotlin 的 `window.__NUXT__` 提取与求值器（不引入 JS 引擎/新依赖）。
 *
 * 只覆盖飒漫画 SSR 页面实际使用的 JS 子集：
 * - `window.__NUXT__=(function(a,b,...){语句...}(实参...))` 形式的 IIFE；
 * - 语句为 `<变量>.<属性>=<表达式>;` 赋值与 `return <对象字面量>`（详情页只有 return）；
 * - 表达式为对象/数组/字符串（含 `\uXXXX`、`\xXX`、`\/` 等转义）/数字/布尔/null/
 *   undefined/`void 0`/标识符引用/一元负号/简单 `+`/`Array(n)`。
 *
 * 不执行任何函数调用或动态代码；无法识别的结构直接抛出 [SaMangaParseException]，
 * 由上层给出中文可读错误，不把坏页面当内容。
 */
object SaMangaNuxt {
    private val NUXT_ASSIGN = Regex("""window\.__NUXT__\s*=\s*""")
    private val SCRIPT_END = Regex("""</script\s*>""", RegexOption.IGNORE_CASE)

    fun extractExpression(html: String): String? {
        val match = NUXT_ASSIGN.find(html) ?: return null
        val start = match.range.last + 1
        val end = SCRIPT_END.find(html, start)?.range?.first ?: html.length
        return html.substring(start, end).trim().trimEnd(';').trim().ifEmpty { null }
    }

    /** 解析 HTML 里的 `window.__NUXT__`，返回对象/数组树。 */
    fun parse(html: String): Map<String, Any?> {
        val expression = extractExpression(html)
            ?: throw SaMangaParseException("页面缺少 __NUXT__ 数据，可能不是有效的 SSR 页面")
        val value = try {
            Parser(expression).evalDocument()
        } catch (e: SaMangaParseException) {
            throw e
        } catch (e: Exception) {
            throw SaMangaParseException("页面数据结构异常：${e.message ?: "无法解析"}", e)
        }
        @Suppress("UNCHECKED_CAST")
        return value as? Map<String, Any?>
            ?: throw SaMangaParseException("页面数据结构异常：__NUXT__ 不是对象")
    }

    private class Parser(
        private val src: String,
        private val env: MutableMap<String, Any?> = LinkedHashMap()
    ) {
        private var pos = 0

        fun evalDocument(): Any? {
            skipWs()
            if (peek() == '{') {
                val value = parseExpression()
                skipWs()
                if (peek() == ';') pos++
                skipWs()
                if (pos < src.length) fail("__NUXT__ 对象后存在多余内容")
                return value
            }
            expect('(')
            skipWs()
            if (!matchKeyword("function")) fail("不支持的 __NUXT__ 表达式（缺少 function）")
            skipWs()
            expect('(')
            val params = ArrayList<String>()
            skipWs()
            if (peek() != ')') {
                while (true) {
                    skipWs()
                    params.add(readIdentifier())
                    skipWs()
                    if (peek() == ',') {
                        pos++
                        continue
                    }
                    break
                }
            }
            expect(')')
            skipWs()
            expect('{')
            val bodyOpen = pos - 1
            val bodyClose = findMatching(bodyOpen, '{', '}')
            val bodyText = src.substring(pos, bodyClose)
            pos = bodyClose + 1
            skipWs()

            val args: List<Any?>
            when (peek()) {
                '(' -> {
                    // (function(...){...}(args))
                    pos++
                    args = parseArgumentList()
                    expect(')')
                    skipWs()
                    if (peek() == ')') pos++
                }
                ')' -> {
                    // (function(...){...})(args)
                    pos++
                    skipWs()
                    expect('(')
                    args = parseArgumentList()
                    expect(')')
                }
                else -> fail("无法解析 __NUXT__ 函数调用")
            }
            if (params.size != args.size) {
                fail("__NUXT__ 参数数量不匹配（${params.size} != ${args.size}）")
            }
            params.forEachIndexed { index, name -> env[name] = args[index] }
            skipWs()
            if (peek() == ';') pos++
            skipWs()
            if (pos < src.length) fail("__NUXT__ 函数调用后存在多余内容")
            return Parser(bodyText, env).executeBody()
        }

        private fun parseArgumentList(): List<Any?> {
            val args = ArrayList<Any?>()
            skipWs()
            if (peek() == ')') return args
            while (true) {
                skipWs()
                args.add(parseExpression())
                skipWs()
                when (peek()) {
                    ',' -> {
                        pos++
                        continue
                    }
                    ')' -> return args
                    else -> fail("实参列表缺少逗号或右括号")
                }
            }
        }

        /** 执行 IIFE 函数体：`var.prop=expr;` 赋值序列与 `return expr`。 */
        private fun executeBody(): Any? {
            while (true) {
                skipWs()
                if (pos >= src.length) fail("__NUXT__ 函数体缺少 return")
                if (matchKeyword("return")) {
                    skipWs()
                    val value = parseExpression()
                    skipWs()
                    if (peek() == ';') pos++
                    skipWs()
                    return value
                }
                val root = readIdentifier()
                val path = ArrayList<String>()
                skipWs()
                while (peek() == '.') {
                    pos++
                    skipWs()
                    path.add(readIdentifier())
                    skipWs()
                }
                if (peek() != '=') fail("不支持的 __NUXT__ 语句（仅支持属性赋值与 return）")
                pos++
                skipWs()
                val value = parseExpression()
                skipWs()
                if (peek() == ';') pos++
                if (path.isEmpty()) {
                    env[root] = value
                } else {
                    var current: Any? = env[root]
                    for (i in 0 until path.size - 1) {
                        current = (current as? Map<*, *>)?.get(path[i])
                            ?: fail("赋值目标不存在：$root.${path.joinToString(".")}")
                    }
                    @Suppress("UNCHECKED_CAST")
                    val target = current as? MutableMap<String, Any?>
                        ?: fail("赋值目标不是对象：$root")
                    target[path.last()] = value
                }
            }
        }

        private fun parseExpression(): Any? {
            var value = parseUnary()
            while (true) {
                skipWs()
                if (peek() == '+' && peek(1) != '+') {
                    pos++
                    val right = parseUnary()
                    value = when {
                        value is String || right is String -> jsString(value) + jsString(right)
                        value is Long && right is Long -> value + right
                        value is Number && right is Number -> value.toDouble() + right.toDouble()
                        else -> fail("不支持的 + 运算")
                    }
                } else {
                    return value
                }
            }
        }

        private fun parseUnary(): Any? {
            skipWs()
            return when {
                peek() == '-' -> {
                    pos++
                    when (val value = parseUnary()) {
                        is Long -> -value
                        is Double -> -value
                        is Int -> -value.toLong()
                        else -> fail("负号只能用于数字")
                    }
                }
                peek() == '+' -> {
                    pos++
                    when (val value = parseUnary()) {
                        is Number -> value
                        else -> fail("正号只能用于数字")
                    }
                }
                peek() == '!' -> {
                    pos++
                    !truthy(parseUnary())
                }
                matchKeyword("void") -> {
                    parseUnary()
                    null
                }
                else -> parsePrimary()
            }
        }

        private fun parsePrimary(): Any? {
            skipWs()
            val c = peek()
            return when {
                c == '{' -> parseObject()
                c == '[' -> parseArray()
                c == '"' || c == '\'' -> parseString()
                c in '0'..'9' || (c == '.' && peek(1) in '0'..'9') -> parseNumber()
                c == '(' -> {
                    pos++
                    val value = parseExpression()
                    skipWs()
                    expect(')')
                    value
                }
                isIdentStart(c) -> {
                    val name = readIdentifier()
                    when (name) {
                        "true" -> true
                        "false" -> false
                        "null", "undefined" -> null
                        "NaN" -> Double.NaN
                        "Infinity" -> Double.POSITIVE_INFINITY
                        "Array" -> {
                            skipWs()
                            expect('(')
                            skipWs()
                            val count = when (val n = parseExpression()) {
                                is Long -> n.toInt()
                                is Double -> n.toInt()
                                else -> fail("Array 参数必须是数字")
                            }
                            skipWs()
                            expect(')')
                            if (count < 0 || count > 10000) fail("Array 参数超出范围")
                            ArrayList<Any?>(count).apply { repeat(count) { add(null) } }
                        }
                        else -> {
                            if (env.containsKey(name)) {
                                env[name]
                            } else {
                                fail("未知标识符：$name")
                            }
                        }
                    }
                }
                else -> fail("无法解析表达式（位置 $pos）")
            }
        }

        private fun parseObject(): Map<String, Any?> {
            expect('{')
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (peek() == '}') {
                pos++
                return map
            }
            while (true) {
                skipWs()
                val key = when (peek()) {
                    '"', '\'' -> parseString()
                    else -> {
                        if (peek() in '0'..'9') parseNumber().toString()
                        else readIdentifier(allowKeyword = true)
                    }
                }
                skipWs()
                expect(':')
                skipWs()
                map[key] = parseExpression()
                skipWs()
                when (peek()) {
                    ',' -> {
                        pos++
                        skipWs()
                        if (peek() == '}') {
                            pos++
                            return map
                        }
                    }
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> fail("对象字面量缺少逗号或右花括号")
                }
            }
        }

        private fun parseArray(): List<Any?> {
            expect('[')
            val list = ArrayList<Any?>()
            skipWs()
            if (peek() == ']') {
                pos++
                return list
            }
            while (true) {
                skipWs()
                list.add(parseExpression())
                skipWs()
                when (peek()) {
                    ',' -> {
                        pos++
                        skipWs()
                        if (peek() == ']') {
                            pos++
                            return list
                        }
                    }
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> fail("数组字面量缺少逗号或右方括号")
                }
            }
        }

        private fun parseString(): String {
            val quote = peek()
            if (quote != '"' && quote != '\'') fail("期望字符串")
            pos++
            val out = StringBuilder()
            while (true) {
                if (pos >= src.length) fail("字符串未闭合")
                val c = src[pos++]
                if (c == quote) return out.toString()
                if (c != '\\') {
                    out.append(c)
                    continue
                }
                if (pos >= src.length) fail("字符串转义不完整")
                when (val e = src[pos++]) {
                    'n' -> out.append('\n')
                    'r' -> out.append('\r')
                    't' -> out.append('\t')
                    'b' -> out.append('\b')
                    'f' -> out.append('\u000C')
                    'v' -> out.append('\u000B')
                    '0' -> out.append('\u0000')
                    '\\' -> out.append('\\')
                    '\'' -> out.append('\'')
                    '"' -> out.append('"')
                    '/' -> out.append('/')
                    'x' -> {
                        val hex = readHex(2) ?: fail("\\x 转义不合法")
                        out.append(hex.toInt(16).toChar())
                    }
                    'u' -> {
                        val hex = readHex(4) ?: fail("\\u 转义不合法")
                        out.append(hex.toInt(16).toChar())
                    }
                    '\n' -> Unit
                    '\r' -> if (peek() == '\n') pos++
                    else -> out.append(e)
                }
            }
        }

        private fun parseNumber(): Any {
            val start = pos
            if (peek() == '.') pos++
            while (peek() in '0'..'9') pos++
            var isFloat = false
            if (peek() == '.' && src.getOrNull(start) != '.') {
                // 处理前导小数点已消费的情况
                if (pos == start || src[pos - 1] != '.') {
                    isFloat = true
                    pos++
                    while (peek() in '0'..'9') pos++
                }
            }
            if (peek() == 'e' || peek() == 'E') {
                isFloat = true
                pos++
                if (peek() == '+' || peek() == '-') pos++
                while (peek() in '0'..'9') pos++
            }
            val text = src.substring(start, pos)
            return if (isFloat) {
                text.toDoubleOrNull() ?: fail("数字不合法：$text")
            } else {
                text.toLongOrNull() ?: text.toDoubleOrNull() ?: fail("数字不合法：$text")
            }
        }

        private fun readHex(count: Int): String? {
            if (pos + count > src.length) return null
            val text = src.substring(pos, pos + count)
            if (text.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
            pos += count
            return text
        }

        private fun readIdentifier(allowKeyword: Boolean = false): String {
            skipWs()
            val c = peek()
            if (!isIdentStart(c)) {
                if (allowKeyword) fail("对象键名不合法")
                fail("期望标识符（位置 $pos）")
            }
            val start = pos
            pos++
            while (isIdentPart(peek())) pos++
            return src.substring(start, pos)
        }

        private fun matchKeyword(word: String): Boolean {
            if (!src.startsWith(word, pos)) return false
            val next = src.getOrNull(pos + word.length)
            if (next != null && isIdentPart(next)) return false
            pos += word.length
            return true
        }

        private fun skipWs() {
            while (pos < src.length) {
                val c = src[pos]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\uFEFF') {
                    pos++
                } else {
                    return
                }
            }
        }

        /** 从开括号位置出发找匹配的闭括号，跳过字符串内的括号/转义。 */
        private fun findMatching(openIndex: Int, open: Char, close: Char): Int {
            var depth = 0
            var i = openIndex
            while (i < src.length) {
                val c = src[i]
                if (c == '"' || c == '\'') {
                    i = skipString(i)
                    continue
                }
                if (c == open) depth++
                if (c == close) {
                    depth--
                    if (depth == 0) return i
                }
                i++
            }
            fail("括号未闭合")
        }

        private fun skipString(start: Int): Int {
            val quote = src[start]
            var i = start + 1
            while (i < src.length) {
                val c = src[i]
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == quote) return i + 1
                i++
            }
            fail("字符串未闭合")
        }

        private fun peek(offset: Int = 0): Char = src.getOrNull(pos + offset) ?: '\u0000'

        private fun expect(c: Char) {
            if (peek() != c) fail("期望 '$c'（位置 $pos）")
            pos++
        }

        private fun isIdentStart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z' || c == '_' || c == '$'
        private fun isIdentPart(c: Char): Boolean = isIdentStart(c) || c in '0'..'9'

        private fun truthy(value: Any?): Boolean = when (value) {
            null -> false
            is Boolean -> value
            is Number -> value.toDouble() != 0.0 && !value.toDouble().isNaN()
            is String -> value.isNotEmpty()
            else -> true
        }

        private fun jsString(value: Any?): String = when (value) {
            null -> ""
            is String -> value
            is Number, is Boolean -> value.toString()
            else -> value.toString()
        }

        private fun fail(message: String): Nothing = throw SaMangaParseException("页面数据解析失败：$message")
    }
}

/** HTML 实体/文本清理（用于标题、简介、图片地址等 Nuxt 字符串字段）。 */
object SaMangaText {
    private val ENTITY = Regex("""&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z][a-zA-Z0-9]+);""")
    private val CONTROL = Regex("""[\u0000-\u001F\u007F]""")
    private val WHITESPACE = Regex("""\s+""")

    private val NAMED = mapOf(
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "quot" to "\"",
        "apos" to "'",
        "nbsp" to " ",
        "hellip" to "…",
        "mdash" to "—",
        "ndash" to "–",
        "ldquo" to "“",
        "rdquo" to "”",
        "lsquo" to "‘",
        "rsquo" to "’",
        "middot" to "·",
        "copy" to "©",
        "times" to "×",
        "ensp" to " ",
        "emsp" to " ",
        "thinsp" to " "
    )

    fun decode(raw: String): String {
        if ('&' !in raw) return raw
        return ENTITY.replace(raw) { match ->
            val entity = match.groupValues[1]
            when {
                entity.startsWith("#x", ignoreCase = true) ->
                    entity.substring(2).toIntOrNull(16)?.let(::codePoint) ?: match.value
                entity.startsWith("#") ->
                    entity.substring(1).toIntOrNull()?.let(::codePoint) ?: match.value
                else -> NAMED[entity.lowercase(Locale.ROOT)] ?: match.value
            }
        }
    }

    /** 去实体、去控制字符、压缩空白；用于单行文本（标题/作者/标签/最新章节）。 */
    fun oneLine(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return WHITESPACE.replace(CONTROL.replace(decode(raw), " "), " ").trim()
    }

    /** 去实体、保留换行、压缩多余空白；用于简介。 */
    fun paragraph(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val text = decode(raw).replace("\r\n", "\n").replace('\r', '\n')
        return text.split('\n')
            .map { WHITESPACE.replace(CONTROL.replace(it, " "), " ").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun codePoint(value: Int): String =
        if (Character.isValidCodePoint(value) && value > 0) String(Character.toChars(value)) else ""
}
