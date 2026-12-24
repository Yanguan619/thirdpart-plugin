package com.dsh.vbz.plugin.tencentcomic

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.util.Base64

/**
 * 腾讯动漫公开章节页（桌面版）解析：
 *
 * 1. 取最后一个 `window[...] = <表达式>;` 且键求值为 `nonce` 的右侧表达式；
 * 2. 用 [TencentComicJs] 受限求值得到 nonce 字符串；
 * 3. 取最后一个 `var DATA = '...'` 的字符串字面量（噪声 Base64）；
 * 4. 按页面 JS / Mihon 同款算法去噪：nonce 匹配 `\d+[a-zA-Z]+`，倒序
 *    `raw.delete(offset .. offset+letters)`，offset = 数字 & 255；
 * 5. Base64 解码为 JSON（[TencentComicReaderChapterData]）。
 *
 * 只解析公开页面；不请求登录/付费接口，不执行远程 JS，不访问网络。
 * 失败一律抛 [TencentComicException]，由调用方转成可读提示并回退官方 WebView。
 */
object TencentComicReaderParser {
    private const val MAX_DATA_LENGTH = 128 * 1024
    private const val MAX_EXPRESSION_SCAN_LENGTH = 16 * 1024
    private const val MAX_KEY_LENGTH = 256

    private val json = Json {
        ignoreUnknownKeys = true
    }

    private val NOISE_TOKEN = Regex("""\d+[a-zA-Z]+""")
    private val ERROR_PAGE_TITLE = "<title>错误提示 - 腾讯动漫</title>"

    /** 章节页错误页（章节不存在/下架）或缺少阅读数据。 */
    fun isErrorPage(html: String): Boolean = html.contains(ERROR_PAGE_TITLE)

    /** 免费公开章判定：`canRead == true` 且不是 VIP 锁定；缺失字段按锁定处理。 */
    fun isReadable(data: TencentComicReaderChapterData): Boolean {
        val chapter = data.chapter
        return chapter.canRead == true && chapter.vipStatus != 2
    }

    /** 提取并求值 nonce 表达式；页面缺少可识别 nonce 时抛 [TencentComicException]。 */
    fun evaluateNonce(html: String): String {
        val expression = extractNonceExpression(html)
            ?: throw TencentComicException("章节页面缺少阅读校验信息，请稍后重试。")
        return try {
            TencentComicJs.evaluateToString(expression)
        } catch (e: TencentComicJsException) {
            throw TencentComicException("章节页面校验表达式无法识别，请稍后重试。", e)
        }
    }

    /** 解析完整公开章节页：nonce → 去噪 → Base64 → JSON。 */
    fun parseChapter(html: String): TencentComicReaderChapterData {
        if (isErrorPage(html)) {
            throw TencentComicException("章节不存在或已下架，请稍后重试。")
        }
        val nonce = evaluateNonce(html)
        val payload = extractDataPayload(html)
            ?: throw TencentComicException("章节页面缺少阅读数据，请稍后重试。")
        val cleaned = stripNoise(payload, nonce)
        if (cleaned.isEmpty()) {
            throw TencentComicException("章节数据为空，请稍后重试。")
        }
        val bytes = try {
            Base64.getDecoder().decode(cleaned.filterNot { it.isWhitespace() })
        } catch (e: IllegalArgumentException) {
            throw TencentComicException("章节数据解码失败，请稍后重试。", e)
        }
        val text = String(bytes, Charsets.UTF_8)
        return try {
            json.decodeFromString(TencentComicReaderChapterData.serializer(), text)
        } catch (e: SerializationException) {
            throw TencentComicException("章节数据格式异常，请稍后重试。", e)
        } catch (e: IllegalArgumentException) {
            throw TencentComicException("章节数据格式异常，请稍后重试。", e)
        } catch (_: StackOverflowError) {
            throw TencentComicException("章节数据格式异常，请稍后重试。")
        }
    }

    /**
     * 提取最后一条 `window[key] = rhs;` 中 key 求值为 `nonce` 的 rhs 表达式。
     * 只做字符串扫描 + 键表达式受限求值；不执行页面脚本。
     */
    fun extractNonceExpression(html: String): String? {
        var searchFrom = 0
        var result: String? = null
        while (searchFrom < html.length) {
            val start = html.indexOf("window", searchFrom)
            if (start < 0) break
            searchFrom = start + "window".length
            var p = searchFrom
            while (p < html.length && html[p].isWhitespace()) p += 1
            if (p >= html.length || html[p] != '[') continue
            val keyEnd = findMatchingBracket(html, p)
            if (keyEnd < 0) continue
            if (keyEnd - p > MAX_KEY_LENGTH) {
                searchFrom = p + 1
                continue
            }
            val keyExpression = html.substring(p + 1, keyEnd).trim()
            var q = keyEnd + 1
            while (q < html.length && html[q].isWhitespace()) q += 1
            if (q >= html.length || html[q] != '=') continue
            if (q + 1 < html.length && html[q + 1] == '=') continue
            val rhsStart = q + 1
            val rhsEnd = findStatementEnd(html, rhsStart)
            if (rhsEnd < 0) {
                searchFrom = rhsStart
                continue
            }
            val rhs = html.substring(rhsStart, rhsEnd).trim()
            val key = try {
                TencentComicJs.evaluateToString(keyExpression)
            } catch (_: TencentComicJsException) {
                null
            }
            if (key == "nonce" && rhs.isNotEmpty()) {
                result = rhs
                searchFrom = rhsEnd + 1
            } else {
                searchFrom = rhsStart
            }
        }
        return result
    }

    /**
     * 提取最后一个 `var DATA = '...'` 的字符串字面量内容（不清洗、不实体解码）。
     * 实测 `DATA` 与 `PRELOAD_NUM` 之间只有该字符串与逗号；这里直接读到闭合引号，
     * 避免把后续脚本误算入 DATA。
     */
    fun extractDataPayload(html: String): String? {
        val marker = "var DATA"
        val start = html.lastIndexOf(marker)
        if (start < 0) return null
        var p = start + marker.length
        while (p < html.length && html[p].isWhitespace()) p += 1
        if (p >= html.length || html[p] != '=') return null
        p += 1
        while (p < html.length && html[p].isWhitespace()) p += 1
        if (p >= html.length) return null
        val quote = html[p]
        if (quote != '\'' && quote != '"') return null
        val end = html.indexOf(quote, p + 1)
        if (end < 0) return null
        if (end - p - 1 > MAX_DATA_LENGTH) {
            throw TencentComicException("章节数据过大，已停止解析。")
        }
        return html.substring(p + 1, end)
    }

    /**
     * 去掉 DATA 中的噪声字符：nonce 中每个 `\d+[a-zA-Z]+` 片段给出
     * `offset = 数字 & 255`、`noise = 字母部分`，从后往前从 raw 中删除对应字符。
     * 越界按 JS `splice` 语义截断（offset 超出长度时不删除）。
     */
    fun stripNoise(raw: String, nonce: String): String {
        val tokens = NOISE_TOKEN.findAll(nonce).map { it.value }.toList()
        if (tokens.isEmpty()) return raw
        val builder = StringBuilder(raw)
        for (index in tokens.indices.reversed()) {
            val token = tokens[index]
            val digitEnd = token.indexOfFirst { it.isLetter() }
            if (digitEnd <= 0) continue
            var offset = 0
            for (i in 0 until digitEnd) {
                offset = (offset * 10 + (token[i] - '0')) and 255
            }
            val noiseLength = token.length - digitEnd
            if (offset < builder.length && noiseLength > 0) {
                val end = minOf(builder.length, offset + noiseLength)
                builder.delete(offset, end)
            }
        }
        return builder.toString()
    }

    /** 从 `[` 开始找配对的 `]`；跳过字符串与转义；只扫描有限长度。 */
    private fun findMatchingBracket(html: String, start: Int): Int {
        var depth = 0
        var i = start
        val limit = minOf(html.length, start + MAX_KEY_LENGTH + 2)
        var quote: Char? = null
        while (i < limit) {
            val ch = html[i]
            if (quote != null) {
                if (ch == '\\') {
                    i += 2
                    continue
                }
                if (ch == quote) quote = null
                i += 1
                continue
            }
            when (ch) {
                '\'', '"' -> quote = ch
                '[' -> depth += 1
                ']' -> {
                    depth -= 1
                    if (depth == 0) return i
                }
            }
            i += 1
        }
        return -1
    }

    /**
     * 从赋值右侧开始扫描到顶层 `;`（或在顶层遇到 `</script>`）。
     * 跳过字符串字面量并跟踪括号深度；超长返回 -1（调用方跳过该候选）。
     */
    private fun findStatementEnd(html: String, start: Int): Int {
        var i = start
        val limit = minOf(html.length, start + MAX_EXPRESSION_SCAN_LENGTH + 1)
        var quote: Char? = null
        var paren = 0
        var bracket = 0
        var brace = 0
        while (i < limit) {
            val ch = html[i]
            if (quote != null) {
                if (ch == '\\') {
                    i += 2
                    continue
                }
                if (ch == quote) quote = null
                i += 1
                continue
            }
            when (ch) {
                '\'', '"' -> quote = ch
                '(' -> paren += 1
                ')' -> if (paren > 0) paren -= 1
                '[' -> bracket += 1
                ']' -> if (bracket > 0) bracket -= 1
                '{' -> brace += 1
                '}' -> if (brace > 0) brace -= 1
                ';' -> if (paren == 0 && bracket == 0 && brace == 0) return i
                '<' -> if (paren == 0 && bracket == 0 && brace == 0 &&
                    html.startsWith("</script", i)
                ) {
                    return i
                }
            }
            i += 1
        }
        return -1
    }
}
