package com.dsh.vbz.plugin.kuaikan

/**
 * 官方章节页（`/webs/comic-next/{comicId}`）的纯 Kotlin 解析器。
 *
 * 当前页面把章节数据放在 `<script>window.__NUXT__=...` 中，形式为
 * `(function(参数...){return {...}}(参数值...))` 的 Nuxt 2 载荷。
 * 本解析器不执行 JavaScript，只做受限的字面量解析：
 * - 解析函数参数和实参，把载荷中的变量引用还原为字符串/数字/布尔值；
 * - 解析返回对象里的 `comic_info`（完整图片列表）或 `comicInfo` 兜底；
 * - 只接受快看官方图片 CDN 的 https 地址，过滤 javascript:/空地址。
 *
 * 注意：页面实际把完整图片放在 `res.data.comic_info.comic_images`；
 * `comicInfo.comicImages` 是首屏裁剪后的子集（通常只有 2 张），仅作兜底。
 */
object KuaikanChapterParser {
    private val RETURN_OBJECT = Regex("""\breturn\s*\{""")

    fun parse(html: String): KuaikanChapterPayload {
        val root = try {
            parseNuxtPayload(html)
        } catch (e: KuaikanParseException) {
            throw e
        } catch (_: Exception) {
            throw KuaikanParseException(KuaikanErrors.dataFormat("章节"))
        }
        return extractChapter(root)
    }

    private fun parseNuxtPayload(html: String): JsValue {
        val script = extractNuxtScript(html)
        val trimmed = script.trim().removeSuffix(";")
        if (trimmed.startsWith("{")) {
            return JsLiteralParser(trimmed, emptyMap()).parseRoot()
        }

        val fnIndex = trimmed.indexOf("(function(")
        if (fnIndex < 0) {
            throw KuaikanParseException(KuaikanErrors.missingData("章节"))
        }
        val paramsStart = fnIndex + "(function(".length
        val paramsEnd = trimmed.indexOf(')', paramsStart)
        if (paramsEnd < 0) {
            throw KuaikanParseException(KuaikanErrors.dataFormat("章节"))
        }
        val params = trimmed.substring(paramsStart, paramsEnd)
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val bodyOpen = trimmed.indexOf('{', paramsEnd)
        if (bodyOpen < 0) throw KuaikanParseException(KuaikanErrors.dataFormat("章节"))
        val bodyClose = findMatching(trimmed, bodyOpen, '{', '}')
        if (bodyClose < 0) throw KuaikanParseException(KuaikanErrors.dataFormat("章节"))
        val body = trimmed.substring(bodyOpen + 1, bodyClose)

        var argsOpen = bodyClose + 1
        while (argsOpen < trimmed.length &&
            (trimmed[argsOpen].isWhitespace() || trimmed[argsOpen] == ')')
        ) {
            argsOpen++
        }
        if (argsOpen >= trimmed.length || trimmed[argsOpen] != '(') {
            throw KuaikanParseException(KuaikanErrors.dataFormat("章节"))
        }
        val argsClose = findMatching(trimmed, argsOpen, '(', ')')
        if (argsClose < 0) throw KuaikanParseException(KuaikanErrors.dataFormat("章节"))
        val argTexts = splitTopLevel(trimmed.substring(argsOpen + 1, argsClose))
        val argValues = argTexts.map { arg ->
            runCatching { JsLiteralParser(arg, emptyMap()).parseRoot() }
                .getOrElse { JsValue.Null }
        }
        val paramsMap = LinkedHashMap<String, JsValue>()
        params.forEachIndexed { index, name ->
            paramsMap[name] = argValues.getOrNull(index) ?: JsValue.Null
        }

        val returnMatch = RETURN_OBJECT.findAll(body).lastOrNull()
            ?: throw KuaikanParseException(KuaikanErrors.missingData("章节"))
        val returnStart = body.indexOf('{', returnMatch.range.first)
        if (returnStart < 0) throw KuaikanParseException(KuaikanErrors.dataFormat("章节"))
        val returnEnd = findMatching(body, returnStart, '{', '}')
        if (returnEnd < 0) throw KuaikanParseException(KuaikanErrors.dataFormat("章节"))
        val returnText = body.substring(returnStart, returnEnd + 1)
        return JsLiteralParser(returnText, paramsMap).parseRoot()
    }

    private fun extractNuxtScript(html: String): String {
        val marker = "window.__NUXT__"
        val markerIndex = html.indexOf(marker)
        if (markerIndex < 0) {
            throw KuaikanParseException(KuaikanErrors.missingData("章节"))
        }
        val eqIndex = html.indexOf('=', markerIndex + marker.length)
        if (eqIndex < 0) throw KuaikanParseException(KuaikanErrors.dataFormat("章节"))
        val endIndex = html.indexOf("</script>", eqIndex)
        val raw = if (endIndex < 0) html.substring(eqIndex + 1) else html.substring(eqIndex + 1, endIndex)
        if (raw.isBlank()) throw KuaikanParseException(KuaikanErrors.missingData("章节"))
        return raw
    }

    private fun extractChapter(root: JsValue): KuaikanChapterPayload {
        val rootObj = root as? JsValue.Obj
            ?: throw KuaikanParseException(KuaikanErrors.missingData("章节"))
        val dataItems = (rootObj.fields["data"] as? JsValue.Arr)?.items.orEmpty()
        val first = dataItems.firstOrNull() as? JsValue.Obj
            ?: throw KuaikanParseException(KuaikanErrors.missingData("章节"))

        // 优先解析 Nuxt 页面返回的 res.data.comic_info（含完整 comic_images）；
        // 若页面结构变化，再退回 data[0].comicInfo（首屏子集）。
        val resData = (first.fields["res"] as? JsValue.Obj)
            ?.fields?.get("data") as? JsValue.Obj
        val snake = resData?.fields?.get("comic_info") as? JsValue.Obj
        val camel = first.fields["comicInfo"] as? JsValue.Obj
        if (snake == null && camel == null) {
            throw KuaikanParseException(KuaikanErrors.missingData("章节"))
        }
        val primary = snake ?: camel!!
        val fallback = if (primary === camel) null else camel

        val images = parseImages(primary).ifEmpty { parseImages(fallback) }
        val comicId = primary.long("id") ?: fallback?.long("id") ?: 0L
        val locked = primary.bool("locked")
            ?: fallback?.bool("locked")
            ?: (images.isEmpty() && comicId <= 0L)
        val lockedCode = primary.int("locked_code")
            ?: fallback?.int("locked_code")
            ?: 0
        val title = primary.str("title")?.trim().orEmpty()
            .ifBlank { fallback?.str("title")?.trim().orEmpty() }

        return KuaikanChapterPayload(
            comicId = comicId,
            title = title,
            locked = locked,
            lockedCode = lockedCode,
            isFree = primary.bool("is_free") ?: fallback?.bool("is_free") ?: false,
            needVip = primary.bool("need_vip") ?: fallback?.bool("need_vip") ?: false,
            isPayComic = primary.bool("is_pay_comic") ?: fallback?.bool("is_pay_comic") ?: false,
            vipExclusive = primary.bool("is_vip_exclusive")
                ?: fallback?.bool("is_vip_exclusive")
                ?: false,
            images = images
        )
    }

    private fun parseImages(container: JsValue.Obj?): List<KuaikanChapterImage> {
        if (container == null) return emptyList()
        val array = (container.fields["comic_images"] ?: container.fields["comicImages"])
            as? JsValue.Arr ?: return emptyList()
        val result = ArrayList<KuaikanChapterImage>()
        for (item in array.items) {
            val obj = item as? JsValue.Obj ?: continue
            val preferred = obj.str("url1280")?.trim()
            val normal = obj.str("url")?.trim() ?: obj.str("imageUrl")?.trim()
            val url = listOfNotNull(preferred, normal)
                .firstOrNull { KuaikanSite.isChapterImageUrl(it) }
                ?: continue
            val width = obj.int("width1280") ?: obj.int("width") ?: 0
            val height = obj.int("height") ?: 0
            result.add(KuaikanChapterImage(url = url, width = width, height = height))
        }
        return result
    }

    private fun JsValue.str(name: String): String? =
        ((this as? JsValue.Obj)?.fields?.get(name) as? JsValue.Str)?.value

    private fun JsValue.int(name: String): Int? =
        ((this as? JsValue.Obj)?.fields?.get(name) as? JsValue.Num)?.value?.toInt()

    private fun JsValue.long(name: String): Long? =
        ((this as? JsValue.Obj)?.fields?.get(name) as? JsValue.Num)?.value?.toLong()

    private fun JsValue.bool(name: String): Boolean? = when (val value = (this as? JsValue.Obj)?.fields?.get(name)) {
        is JsValue.Bool -> value.value
        is JsValue.Num -> value.value != 0.0
        else -> null
    }

    private fun splitTopLevel(text: String): List<String> {
        val result = ArrayList<String>()
        var start = 0
        var depth = 0
        var quote: Char? = null
        var escaped = false
        var index = 0
        while (index < text.length) {
            val c = text[index]
            if (quote != null) {
                if (escaped) {
                    escaped = false
                } else if (c == '\\') {
                    escaped = true
                } else if (c == quote) {
                    quote = null
                }
            } else {
                when (c) {
                    '"', '\'' -> quote = c
                    '(', '[', '{' -> depth++
                    ')', ']', '}' -> depth--
                    ',' -> if (depth == 0) {
                        result.add(text.substring(start, index))
                        start = index + 1
                    }
                }
            }
            index++
        }
        result.add(text.substring(start))
        return result
    }

    private sealed interface JsValue {
        data class Obj(val fields: Map<String, JsValue>) : JsValue
        data class Arr(val items: List<JsValue>) : JsValue
        data class Str(val value: String) : JsValue
        data class Num(val value: Double) : JsValue
        data class Bool(val value: Boolean) : JsValue
        data object Null : JsValue
    }

    private class JsLiteralParser(
        private val source: String,
        private val params: Map<String, JsValue>
    ) {
        private var pos = 0

        fun parseRoot(): JsValue {
            val value = parseValue()
            skipWhitespace()
            if (pos != source.length) {
                throw IllegalArgumentException("unexpected trailing content at $pos")
            }
            return value
        }

        private fun parseValue(): JsValue {
            skipWhitespace()
            if (pos >= source.length) throw IllegalArgumentException("unexpected end")
            return when (val c = source[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"', '\'' -> JsValue.Str(parseString())
                '!' -> {
                    pos++
                    JsValue.Bool(!truthy(parseValue()))
                }
                '-', '+', in '0'..'9' -> JsValue.Num(parseNumber())
                else -> if (c.isLetter() || c == '_' || c == '$') {
                    parseIdentifierValue()
                } else {
                    throw IllegalArgumentException("unexpected char $c at $pos")
                }
            }
        }

        private fun parseObject(): JsValue {
            expect('{')
            skipWhitespace()
            val fields = LinkedHashMap<String, JsValue>()
            if (peek() == '}') {
                pos++
                return JsValue.Obj(fields)
            }
            while (true) {
                skipWhitespace()
                val key = when (val c = peek()) {
                    '"', '\'' -> parseString()
                    else -> parseIdentifier()
                }
                skipWhitespace()
                expect(':')
                fields[key] = parseValue()
                skipWhitespace()
                when (peek()) {
                    ',' -> {
                        pos++
                        skipWhitespace()
                        if (peek() == '}') {
                            pos++
                            return JsValue.Obj(fields)
                        }
                    }
                    '}' -> {
                        pos++
                        return JsValue.Obj(fields)
                    }
                    else -> throw IllegalArgumentException("expected , or } at $pos")
                }
            }
        }

        private fun parseArray(): JsValue {
            expect('[')
            skipWhitespace()
            val items = ArrayList<JsValue>()
            if (peek() == ']') {
                pos++
                return JsValue.Arr(items)
            }
            while (true) {
                items.add(parseValue())
                skipWhitespace()
                when (peek()) {
                    ',' -> {
                        pos++
                        skipWhitespace()
                        if (peek() == ']') {
                            pos++
                            return JsValue.Arr(items)
                        }
                    }
                    ']' -> {
                        pos++
                        return JsValue.Arr(items)
                    }
                    else -> throw IllegalArgumentException("expected , or ] at $pos")
                }
            }
        }

        private fun parseIdentifierValue(): JsValue {
            val name = parseIdentifier()
            var complex = false
            while (pos < source.length) {
                when (source[pos]) {
                    '[' -> {
                        val end = findMatching(source, pos, '[', ']')
                        if (end < 0) throw IllegalArgumentException("unclosed [ at $pos")
                        pos = end + 1
                        complex = true
                    }
                    '.' -> {
                        pos++
                        parseIdentifier()
                        complex = true
                    }
                    '(' -> {
                        val end = findMatching(source, pos, '(', ')')
                        if (end < 0) throw IllegalArgumentException("unclosed ( at $pos")
                        pos = end + 1
                        complex = true
                    }
                    else -> break
                }
            }
            if (complex) return JsValue.Null
            return when (name) {
                "true" -> JsValue.Bool(true)
                "false" -> JsValue.Bool(false)
                "null", "undefined" -> JsValue.Null
                "void" -> {
                    parseValue()
                    JsValue.Null
                }
                "NaN", "Infinity" -> JsValue.Null
                else -> params[name] ?: JsValue.Null
            }
        }

        private fun parseNumber(): Double {
            val start = pos
            if (pos < source.length && (source[pos] == '-' || source[pos] == '+')) pos++
            while (pos < source.length) {
                val c = source[pos]
                if (c.isDigit() || c == '.' || c == 'e' || c == 'E' ||
                    ((c == '+' || c == '-') && pos > start && (source[pos - 1] == 'e' || source[pos - 1] == 'E'))
                ) {
                    pos++
                } else {
                    break
                }
            }
            val text = source.substring(start, pos)
            return text.toDoubleOrNull() ?: throw IllegalArgumentException("bad number: $text")
        }

        private fun parseString(): String {
            val quote = source[pos++]
            val builder = StringBuilder()
            while (pos < source.length) {
                val c = source[pos++]
                when {
                    c == quote -> return builder.toString()
                    c == '\\' -> {
                        if (pos >= source.length) throw IllegalArgumentException("unterminated escape")
                        val escape = source[pos++]
                        when (escape) {
                            'u' -> {
                                val code = readHex(4)
                                if (code in 0xD800..0xDBFF &&
                                    pos + 5 < source.length &&
                                    source[pos] == '\\' &&
                                    source[pos + 1] == 'u'
                                ) {
                                    val saved = pos
                                    pos += 2
                                    val low = readHex(4)
                                    if (low in 0xDC00..0xDFFF) {
                                        builder.append(code.toChar())
                                        builder.append(low.toChar())
                                    } else {
                                        pos = saved
                                        builder.append(code.toChar())
                                    }
                                } else {
                                    builder.append(code.toChar())
                                }
                            }
                            'x' -> builder.append(readHex(2).toChar())
                            'n' -> builder.append('\n')
                            'r' -> builder.append('\r')
                            't' -> builder.append('\t')
                            'b' -> builder.append('\b')
                            'f' -> builder.append('\u000C')
                            'v' -> builder.append('\u000B')
                            '0' -> builder.append('\u0000')
                            '\n' -> Unit
                            '\r' -> {
                                if (pos < source.length && source[pos] == '\n') pos++
                            }
                            else -> builder.append(escape)
                        }
                    }
                    else -> builder.append(c)
                }
            }
            throw IllegalArgumentException("unterminated string")
        }

        private fun readHex(count: Int): Int {
            if (pos + count > source.length) throw IllegalArgumentException("short hex escape")
            val text = source.substring(pos, pos + count)
            pos += count
            return text.toIntOrNull(16) ?: throw IllegalArgumentException("bad hex escape: $text")
        }

        private fun parseIdentifier(): String {
            val start = pos
            while (pos < source.length) {
                val c = source[pos]
                if (c.isLetterOrDigit() || c == '_' || c == '$') pos++ else break
            }
            if (pos == start) throw IllegalArgumentException("expected identifier at $pos")
            return source.substring(start, pos)
        }

        private fun peek(): Char? = if (pos < source.length) source[pos] else null

        private fun expect(c: Char) {
            if (pos >= source.length || source[pos] != c) {
                throw IllegalArgumentException("expected $c at $pos")
            }
            pos++
        }

        private fun skipWhitespace() {
            while (pos < source.length && source[pos].isWhitespace()) pos++
        }

        private fun truthy(value: JsValue): Boolean = when (value) {
            is JsValue.Bool -> value.value
            is JsValue.Num -> value.value != 0.0
            is JsValue.Str -> value.value.isNotEmpty()
            JsValue.Null -> false
            is JsValue.Obj, is JsValue.Arr -> true
        }
    }
}

private fun findMatching(text: String, start: Int, open: Char, close: Char): Int {
    if (start !in text.indices || text[start] != open) return -1
    var depth = 0
    var index = start
    var quote: Char? = null
    var escaped = false
    while (index < text.length) {
        val c = text[index]
        if (quote != null) {
            if (escaped) {
                escaped = false
            } else if (c == '\\') {
                escaped = true
            } else if (c == quote) {
                quote = null
            }
        } else {
            when (c) {
                '"', '\'' -> quote = c
                open -> depth++
                close -> {
                    depth--
                    if (depth == 0) return index
                }
            }
        }
        index++
    }
    return -1
}
