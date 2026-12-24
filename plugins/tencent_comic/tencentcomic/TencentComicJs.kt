package com.dsh.vbz.plugin.tencentcomic

/**
 * 腾讯动漫章节页 nonce 的**受限、纯 Kotlin** 求值器。
 *
 * 背景：公开桌面章节页里 `window["no"+"nce"] = <表达式>;` 是一条浏览器探测表达式，
 * 实测只由字符串拼接、算术/位运算/比较/三元/布尔、`parseInt`、`Math.pow/round`、
 * `'123'.substring(2)`、`'1'.charCodeAt()-45`、以及 `document`/`window` 真值探测组成。
 * 本文件只实现这个公开表达式子集：
 *
 * - 不调用任何 JS 引擎、`ScriptEngine`、WebView、反射或字节码生成；
 * - `eval(x)` 只接受字符串并交给同一个受限解析器，不是真实 JS eval；
 * - `document` / `window` 是惰性真值桩，不读取 DOM、Cookie、登录态或任何真实数据；
 * - 白名单外的标识符、属性、语法一律抛 [TencentComicJsException]（失败即回退官方页面）；
 * - 表达式长度、token 数、递归深度、求值步数均有上限。
 *
 * 算法来源：`https://ac.qq.com/ComicView/index/id/531490/cid/1` 等公开章节页
 * （2026-12-20 匿名抓取），以及 Mihon 扩展 `tencentcomics__TencentComics.kt` 中同款
 * 浏览器桩思路。详见 `PLUGIN_REPORT.md`。
 */
object TencentComicJs {
    private const val MAX_EXPRESSION_LENGTH = 16_384
    private const val MAX_TOKENS = 3_000
    private const val MAX_EVAL_DEPTH = 8
    private const val MAX_STEPS = 5_000
    private const val MAX_STRING_LENGTH = 16_384
    private const val MAX_CHAIN_OPERATORS = 64
    private const val MAX_PARSE_DEPTH = 16

    /**
     * 按 JS 表达式求值并转成字符串（等价于 `String(result)`）。
     * 仅支持公开 nonce 表达式实际出现的语法；其它输入抛出 [TencentComicJsException]。
     */
    fun evaluateToString(expression: String): String {
        val value = evaluate(expression)
        if (value is JsUndefined) return "undefined"
        if (value is JsNull) return "null"
        return toStringValue(value, "表达式结果")
    }

    /** 求值一条表达式；供同包单测直接核对 JS 语义。 */
    fun evaluate(expression: String): JsValue {
        val budget = EvalBudget()
        return try {
            evaluate(expression, depth = 0, budget = budget)
        } catch (_: StackOverflowError) {
            // 极端嵌套/长链表达式不得导致崩溃；按不支持处理，上层回退可读提示。
            throw TencentComicJsException("nonce 表达式过于复杂")
        }
    }

    private fun evaluate(expression: String, depth: Int, budget: EvalBudget): JsValue {
        if (depth > MAX_EVAL_DEPTH) {
            throw TencentComicJsException("nonce 表达式嵌套过深")
        }
        if (expression.length > MAX_EXPRESSION_LENGTH) {
            throw TencentComicJsException("nonce 表达式过长")
        }
        val tokens = Lexer(expression).tokenize()
        val parsed = Parser(tokens).parse()
        val context = EvalContext(depth = depth, budget = budget)
        return Evaluator(context).eval(parsed)
    }

    // ---------------------------------------------------------------------
    // 值模型
    // ---------------------------------------------------------------------

    /** 受限 JS 值；只含表达式需要的原始值与惰性浏览器桩。 */
    sealed interface JsValue

    object JsUndefined : JsValue

    object JsNull : JsValue

    data class JsBool(val value: Boolean) : JsValue

    data class JsNum(val value: Double) : JsValue

    data class JsStr(val value: String) : JsValue

    /** `document` 真值桩：不读取真实 DOM/Cookie，只用于存在性探测。 */
    object JsDocument : JsValue

    /** `window`/`this` 真值桩：只暴露少量白名单属性（如 `Array`）。 */
    object JsWindow : JsValue

    /** `Math` 真值桩。 */
    object JsMath : JsValue

    /** 全局内建函数/构造器（`parseInt`、`eval`、`Array` 等）。 */
    data class JsBuiltin(val name: String) : JsValue

    /** 已绑定接收者的方法（如 `'123'.substring`、`Math.pow`）。 */
    data class JsMethod(val receiver: JsValue, val name: String) : JsValue

    // ---------------------------------------------------------------------
    // 异常与预算
    // ---------------------------------------------------------------------

    private class EvalBudget {
        var steps = 0

        fun tick() {
            steps += 1
            if (steps > MAX_STEPS) throw TencentComicJsException("nonce 表达式过于复杂")
        }
    }

    private class EvalContext(val depth: Int, val budget: EvalBudget) {
        fun tick() = budget.tick()

        fun nested(): EvalContext {
            if (depth >= MAX_EVAL_DEPTH) throw TencentComicJsException("nonce 表达式嵌套过深")
            return EvalContext(depth + 1, budget)
        }
    }

    // ---------------------------------------------------------------------
    // 词法
    // ---------------------------------------------------------------------

    private enum class TokenType { NUMBER, STRING, IDENT, PUNCT, EOF }

    private data class Token(val type: TokenType, val text: String, val pos: Int)

    private class Lexer(private val source: String) {
        private var index = 0
        private val tokens = ArrayList<Token>()

        fun tokenize(): List<Token> {
            while (index < source.length) {
                skipWhitespace()
                if (index >= source.length) break
                val start = index
                val ch = source[index]
                when {
                    ch.isDigit() || (ch == '.' && index + 1 < source.length && source[index + 1].isDigit()) ->
                        readNumber(start)
                    ch == '\'' || ch == '"' -> readString(start, ch)
                    isIdentStart(ch) -> readIdent(start)
                    else -> readPunct(start)
                }
                if (tokens.size > MAX_TOKENS) {
                    throw TencentComicJsException("nonce 表达式 token 过多")
                }
            }
            tokens.add(Token(TokenType.EOF, "", source.length))
            return tokens
        }

        private fun skipWhitespace() {
            while (index < source.length && source[index].isWhitespace()) index += 1
        }

        private fun readNumber(start: Int) {
            if (source[index] == '0' && index + 1 < source.length &&
                (source[index + 1] == 'x' || source[index + 1] == 'X')
            ) {
                index += 2
                val hexStart = index
                while (index < source.length && source[index].isHexDigit()) index += 1
                if (index == hexStart) throw TencentComicJsException("非法十六进制数字")
                tokens.add(Token(TokenType.NUMBER, source.substring(start, index), start))
                return
            }
            while (index < source.length && source[index].isDigit()) index += 1
            if (index < source.length && source[index] == '.') {
                index += 1
                while (index < source.length && source[index].isDigit()) index += 1
            }
            if (index < source.length && (source[index] == 'e' || source[index] == 'E')) {
                val save = index
                index += 1
                if (index < source.length && (source[index] == '+' || source[index] == '-')) index += 1
                val digitsStart = index
                while (index < source.length && source[index].isDigit()) index += 1
                if (index == digitsStart) index = save
            }
            tokens.add(Token(TokenType.NUMBER, source.substring(start, index), start))
        }

        private fun readString(start: Int, quote: Char) {
            index += 1
            val builder = StringBuilder()
            while (index < source.length) {
                val ch = source[index]
                if (ch == quote) {
                    index += 1
                    if (builder.length > MAX_STRING_LENGTH) {
                        throw TencentComicJsException("nonce 表达式字符串过长")
                    }
                    tokens.add(Token(TokenType.STRING, builder.toString(), start))
                    return
                }
                if (ch == '\\') {
                    index += 1
                    if (index >= source.length) break
                    val esc = source[index]
                    index += 1
                    when (esc) {
                        'n' -> builder.append('\n')
                        'r' -> builder.append('\r')
                        't' -> builder.append('\t')
                        'b' -> builder.append('\b')
                        'f' -> builder.append('\u000C')
                        'v' -> builder.append('\u000B')
                        '0' -> builder.append('\u0000')
                        '\\' -> builder.append('\\')
                        '\'' -> builder.append('\'')
                        '"' -> builder.append('"')
                        'x' -> {
                            val hex = readFixedHex(2) ?: throw TencentComicJsException("非法字符转义")
                            builder.append(hex.toChar())
                        }
                        'u' -> {
                            val hex = readFixedHex(4) ?: throw TencentComicJsException("非法字符转义")
                            builder.append(hex.toChar())
                        }
                        else -> builder.append(esc)
                    }
                } else {
                    if (ch == '\n' || ch == '\r') {
                        throw TencentComicJsException("字符串未闭合")
                    }
                    builder.append(ch)
                    index += 1
                }
            }
            throw TencentComicJsException("字符串未闭合")
        }

        private fun readFixedHex(count: Int): Int? {
            if (index + count > source.length) return null
            val text = source.substring(index, index + count)
            if (!text.all { it.isHexDigit() }) return null
            index += count
            return text.toIntOrNull(16)
        }

        private fun readIdent(start: Int) {
            while (index < source.length && isIdentPart(source[index])) index += 1
            tokens.add(Token(TokenType.IDENT, source.substring(start, index), start))
        }

        private fun readPunct(start: Int) {
            val three = if (index + 3 <= source.length) source.substring(index, index + 3) else ""
            val two = if (index + 2 <= source.length) source.substring(index, index + 2) else ""
            val op = when {
                three == ">>>" || three == "===" || three == "!==" -> three
                two in MULTI_PUNCT -> two
                else -> {
                    val single = source[index].toString()
                    if (single in SINGLE_PUNCT) single else null
                }
            } ?: throw TencentComicJsException("nonce 表达式包含不支持的字符：${source[index]}")
            index += op.length
            tokens.add(Token(TokenType.PUNCT, op, start))
        }

        private fun Char.isHexDigit(): Boolean =
            this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

        private fun isIdentStart(ch: Char): Boolean = ch == '_' || ch == '$' || ch.isLetter()

        private fun isIdentPart(ch: Char): Boolean = isIdentStart(ch) || ch.isDigit()
    }

    // ---------------------------------------------------------------------
    // 语法树与解析器（优先级与 JS 一致）
    // ---------------------------------------------------------------------

    private sealed interface Expr

    private data class NumLit(val value: Double) : Expr

    private data class StrLit(val value: String) : Expr

    private data class BoolLit(val value: Boolean) : Expr

    private object NullLit : Expr

    private object UndefinedLit : Expr

    private data class Ident(val name: String) : Expr

    private data class Unary(val op: String, val operand: Expr) : Expr

    private data class Binary(val op: String, val left: Expr, val right: Expr) : Expr

    private data class Conditional(val condition: Expr, val thenBranch: Expr, val elseBranch: Expr) : Expr

    private data class Member(val target: Expr, val name: String) : Expr

    private data class Index(val target: Expr, val index: Expr) : Expr

    private data class Call(val callee: Expr, val args: List<Expr>) : Expr

    private class Parser(private val tokens: List<Token>) {
        private var pos = 0
        private var depth = 0

        fun parse(): Expr {
            val expr = parseConditional()
            if (peek().type != TokenType.EOF) {
                throw TencentComicJsException("nonce 表达式含多余内容：${peek().text}")
            }
            return expr
        }

        private fun peek(): Token = tokens[pos]

        private fun next(): Token {
            val token = tokens[pos]
            if (token.type != TokenType.EOF) pos += 1
            return token
        }

        private fun matchPunct(vararg ops: String): String? {
            val token = peek()
            if (token.type == TokenType.PUNCT && token.text in ops) {
                pos += 1
                return token.text
            }
            return null
        }

        private fun expectPunct(op: String) {
            val actual = matchPunct(op) ?: throw TencentComicJsException("nonce 表达式缺少 $op")
            if (actual != op) throw TencentComicJsException("nonce 表达式缺少 $op")
        }

        private fun parseConditional(): Expr {
            val condition = parseBinary(1)
            if (matchPunct("?") != null) {
                enter()
                val thenBranch = parseConditional()
                expectPunct(":")
                val elseBranch = parseConditional()
                leave()
                return Conditional(condition, thenBranch, elseBranch)
            }
            return condition
        }

        private fun parseBinary(minPrecedence: Int): Expr {
            var left = parseUnary()
            var chain = 0
            while (true) {
                val token = peek()
                if (token.type != TokenType.PUNCT) break
                val precedence = BINARY_PRECEDENCE[token.text] ?: break
                if (precedence < minPrecedence) break
                chain += 1
                if (chain > MAX_CHAIN_OPERATORS) {
                    throw TencentComicJsException("nonce 表达式运算符链过长")
                }
                next()
                enter()
                val right = parseBinary(precedence + 1)
                leave()
                left = Binary(token.text, left, right)
            }
            return left
        }

        private fun parseUnary(): Expr {
            val token = peek()
            if (token.type == TokenType.PUNCT && token.text in UNARY_OPS) {
                next()
                enter()
                val operand = parseUnary()
                leave()
                return Unary(token.text, operand)
            }
            return parsePostfix()
        }

        private fun parsePostfix(): Expr {
            var expr = parsePrimary()
            while (true) {
                val token = peek()
                when {
                    token.type == TokenType.PUNCT && token.text == "." -> {
                        next()
                        val name = next()
                        if (name.type != TokenType.IDENT) {
                            throw TencentComicJsException("nonce 表达式属性名无效")
                        }
                        expr = Member(expr, name.text)
                    }
                    token.type == TokenType.PUNCT && token.text == "[" -> {
                        next()
                        enter()
                        val index = parseConditional()
                        leave()
                        expectPunct("]")
                        expr = Index(expr, index)
                    }
                    token.type == TokenType.PUNCT && token.text == "(" -> {
                        next()
                        enter()
                        val args = ArrayList<Expr>()
                        if (matchPunct(")") == null) {
                            while (true) {
                                args.add(parseConditional())
                                if (matchPunct(",") != null) continue
                                expectPunct(")")
                                break
                            }
                        }
                        leave()
                        expr = Call(expr, args)
                    }
                    else -> break
                }
            }
            return expr
        }

        private fun parsePrimary(): Expr {
            val token = next()
            return when (token.type) {
                TokenType.NUMBER -> {
                    val value = when {
                        token.text.startsWith("0x") || token.text.startsWith("0X") ->
                            token.text.substring(2).toLongOrNull(16)?.toDouble()
                        else -> token.text.toDoubleOrNull()
                    } ?: throw TencentComicJsException("非法数字：${token.text}")
                    NumLit(value)
                }
                TokenType.STRING -> StrLit(token.text)
                TokenType.IDENT -> when (token.text) {
                    "true" -> BoolLit(true)
                    "false" -> BoolLit(false)
                    "null" -> NullLit
                    "undefined" -> UndefinedLit
                    "this" -> Ident("window")
                    else -> Ident(token.text)
                }
                TokenType.PUNCT -> {
                    if (token.text == "(") {
                        enter()
                        val expr = parseConditional()
                        leave()
                        expectPunct(")")
                        expr
                    } else {
                        throw TencentComicJsException("nonce 表达式语法不支持：${token.text}")
                    }
                }
                TokenType.EOF -> throw TencentComicJsException("nonce 表达式不完整")
            }
        }

        private fun enter() {
            depth += 1
            if (depth > MAX_PARSE_DEPTH) throw TencentComicJsException("nonce 表达式嵌套过深")
        }

        private fun leave() {
            depth -= 1
        }
    }

    // ---------------------------------------------------------------------
    // 求值
    // ---------------------------------------------------------------------

    private class Evaluator(private val context: EvalContext) {
        fun eval(expr: Expr): JsValue {
            context.tick()
            return when (expr) {
                is NumLit -> JsNum(expr.value)
                is StrLit -> JsStr(expr.value)
                is BoolLit -> JsBool(expr.value)
                NullLit -> JsNull
                UndefinedLit -> JsUndefined
                is Ident -> resolveIdentifier(expr.name)
                is Unary -> evalUnary(expr)
                is Binary -> evalBinary(expr)
                is Conditional -> {
                    val condition = eval(expr.condition)
                    if (truthy(condition)) eval(expr.thenBranch) else eval(expr.elseBranch)
                }
                is Member -> resolveProperty(eval(expr.target), expr.name)
                is Index -> {
                    val target = eval(expr.target)
                    val index = eval(expr.index)
                    if (target is JsStr && index is JsNum) {
                        val i = index.value.toInt()
                        if (i in target.value.indices) JsStr(target.value[i].toString()) else JsUndefined
                    } else {
                        val name = when (index) {
                            is JsStr -> index.value
                            is JsNum -> numberToString(index.value)
                            else -> throw TencentComicJsException("不支持的属性索引")
                        }
                        resolveProperty(target, name)
                    }
                }
                is Call -> evalCall(expr)
            }
        }

        private fun resolveIdentifier(name: String): JsValue = when (name) {
            "document" -> JsDocument
            "window", "self", "globalThis" -> JsWindow
            "Math" -> JsMath
            "Array" -> JsBuiltin("Array")
            "parseInt", "parseFloat", "Number", "String", "Boolean", "isNaN", "eval" ->
                JsBuiltin(name)
            "NaN" -> JsNum(Double.NaN)
            "Infinity" -> JsNum(Double.POSITIVE_INFINITY)
            "undefined" -> JsUndefined
            else -> throw TencentComicJsException("不支持的标识符：$name")
        }

        private fun resolveProperty(target: JsValue, name: String): JsValue = when (target) {
            is JsStr -> when (name) {
                "length" -> JsNum(target.value.length.toDouble())
                "charCodeAt", "charAt", "substring", "substr", "slice", "indexOf",
                "toString", "valueOf", "trim", "toLowerCase", "toUpperCase" ->
                    JsMethod(target, name)
                else -> throw TencentComicJsException("不支持的字符串属性：$name")
            }
            is JsNum -> when (name) {
                "toString", "valueOf" -> JsMethod(target, name)
                else -> throw TencentComicJsException("不支持的数字属性：$name")
            }
            is JsBool -> when (name) {
                "toString", "valueOf" -> JsMethod(target, name)
                else -> throw TencentComicJsException("不支持的布尔属性：$name")
            }
            is JsWindow -> when (name) {
                "Array" -> JsBuiltin("Array")
                "document" -> JsDocument
                "Math" -> JsMath
                "window", "self", "globalThis", "top", "parent" -> JsWindow
                "parseInt", "parseFloat", "Number", "String", "Boolean", "isNaN", "eval" ->
                    JsBuiltin(name)
                "undefined" -> JsUndefined
                "NaN" -> JsNum(Double.NaN)
                "Infinity" -> JsNum(Double.POSITIVE_INFINITY)
                else -> throw TencentComicJsException("不支持的 window 属性：$name")
            }
            is JsDocument -> when (name) {
                "children", "body", "documentElement", "head" -> JsDocument
                "getElementsByTagName", "getElementsByClassName", "querySelector",
                "querySelectorAll", "getElementById", "createElement",
                "addEventListener", "removeEventListener" -> JsMethod(target, name)
                else -> throw TencentComicJsException("不支持的 document 属性：$name")
            }
            is JsMath -> when (name) {
                "pow", "round", "floor", "ceil", "abs", "min", "max", "sqrt", "trunc", "sign" ->
                    JsMethod(target, name)
                "PI" -> JsNum(Math.PI)
                "E" -> JsNum(Math.E)
                else -> throw TencentComicJsException("不支持的 Math 属性：$name")
            }
            is JsBuiltin, is JsMethod, is JsUndefined, JsNull ->
                throw TencentComicJsException("不支持的属性访问：$name")
        }

        private fun evalUnary(expr: Unary): JsValue {
            val operand = eval(expr.operand)
            return when (expr.op) {
                "!" -> JsBool(!truthy(operand))
                "+" -> JsNum(toNumber(operand))
                "-" -> JsNum(-toNumber(operand))
                "~" -> JsNum(toInt32(toNumber(operand)).toDouble())
                else -> throw TencentComicJsException("不支持的一元运算符：${expr.op}")
            }
        }

        private fun evalBinary(expr: Binary): JsValue {
            if (expr.op == "&&") {
                val left = eval(expr.left)
                return if (!truthy(left)) left else eval(expr.right)
            }
            if (expr.op == "||") {
                val left = eval(expr.left)
                return if (truthy(left)) left else eval(expr.right)
            }
            val left = eval(expr.left)
            val right = eval(expr.right)
            return when (expr.op) {
                "+" -> {
                    if (left is JsStr || right is JsStr) {
                        JsStr(toStringValue(left, "拼接") + toStringValue(right, "拼接"))
                    } else {
                        JsNum(toNumber(left) + toNumber(right))
                    }
                }
                "-" -> JsNum(toNumber(left) - toNumber(right))
                "*" -> JsNum(toNumber(left) * toNumber(right))
                "/" -> JsNum(toNumber(left) / toNumber(right))
                "%" -> JsNum(toNumber(left) % toNumber(right))
                "&" -> JsNum((toInt32(toNumber(left)) and toInt32(toNumber(right))).toDouble())
                "|" -> JsNum((toInt32(toNumber(left)) or toInt32(toNumber(right))).toDouble())
                "^" -> JsNum((toInt32(toNumber(left)) xor toInt32(toNumber(right))).toDouble())
                "<<" -> JsNum((toInt32(toNumber(left)) shl (toUint32(toNumber(right)) and 31L).toInt()).toDouble())
                ">>" -> JsNum((toInt32(toNumber(left)) shr (toUint32(toNumber(right)) and 31L).toInt()).toDouble())
                ">>>" -> JsNum(
                    (toUint32(toNumber(left)) ushr (toUint32(toNumber(right)) and 31L).toInt()).toDouble()
                )
                "<", ">", "<=", ">=" -> JsBool(compare(expr.op, left, right))
                "==" -> JsBool(looseEquals(left, right))
                "!=" -> JsBool(!looseEquals(left, right))
                "===" -> JsBool(strictEquals(left, right))
                "!==" -> JsBool(!strictEquals(left, right))
                else -> throw TencentComicJsException("不支持的二元运算符：${expr.op}")
            }
        }

        private fun compare(op: String, left: JsValue, right: JsValue): Boolean {
            if (left is JsStr && right is JsStr) {
                val cmp = left.value.compareTo(right.value)
                return when (op) {
                    "<" -> cmp < 0
                    ">" -> cmp > 0
                    "<=" -> cmp <= 0
                    ">=" -> cmp >= 0
                    else -> false
                }
            }
            val a = toNumber(left)
            val b = toNumber(right)
            if (a.isNaN() || b.isNaN()) return false
            return when (op) {
                "<" -> a < b
                ">" -> a > b
                "<=" -> a <= b
                ">=" -> a >= b
                else -> false
            }
        }

        private fun evalCall(expr: Call): JsValue {
            val rawCallee = expr.callee
            val callee: JsValue = when (rawCallee) {
                // 先解析成员得到绑定方法，再求参数；接收者只求值一次。
                is Member -> resolveProperty(eval(rawCallee.target), rawCallee.name)
                is Index -> {
                    val target = eval(rawCallee.target)
                    val index = eval(rawCallee.index)
                    val name = when (index) {
                        is JsStr -> index.value
                        is JsNum -> numberToString(index.value)
                        else -> throw TencentComicJsException("不支持的属性索引")
                    }
                    resolveProperty(target, name)
                }
                else -> eval(rawCallee)
            }
            val args = expr.args.map { eval(it) }
            return when (callee) {
                is JsBuiltin -> callBuiltin(callee.name, args)
                is JsMethod -> callMethod(callee, args)
                JsDocument -> JsDocument
                else -> throw TencentComicJsException("表达式包含不可调用的目标")
            }
        }

        private fun callBuiltin(name: String, args: List<JsValue>): JsValue = when (name) {
            "eval" -> {
                if (args.isEmpty()) {
                    JsUndefined
                } else {
                    val argument = args[0]
                    if (argument !is JsStr) {
                        throw TencentComicJsException("eval 仅支持字符串表达式")
                    }
                    if (argument.value.length > MAX_EXPRESSION_LENGTH) {
                        throw TencentComicJsException("eval 表达式过长")
                    }
                    val nestedContext = context.nested()
                    val parsed = Parser(Lexer(argument.value).tokenize()).parse()
                    Evaluator(nestedContext).eval(parsed)
                }
            }
            "parseInt" -> {
                if (args.isEmpty()) {
                    JsNum(Double.NaN)
                } else {
                    val radix = args.getOrNull(1)?.takeIf { it !is JsUndefined }?.let {
                        toInt32(toNumber(it))
                    }
                    JsNum(jsParseInt(args[0], radix))
                }
            }
            "parseFloat" -> JsNum(jsParseFloat(args.getOrNull(0) ?: JsUndefined))
            "Number" -> JsNum(if (args.isEmpty()) 0.0 else toNumber(args[0]))
            "String" -> {
                if (args.isEmpty()) {
                    JsStr("")
                } else {
                    JsStr(toStringValue(args[0], "String()"))
                }
            }
            "Boolean" -> JsBool(args.isNotEmpty() && truthy(args[0]))
            "isNaN" -> JsBool(args.isEmpty() || toNumber(args[0]).isNaN())
            "Array" -> throw TencentComicJsException("不支持调用 Array()")
            else -> throw TencentComicJsException("不支持的内建函数：$name")
        }

        private fun callMethod(method: JsMethod, args: List<JsValue>): JsValue {
            return when (val receiver = method.receiver) {
                is JsStr -> callStringMethod(receiver.value, method.name, args)
                is JsNum -> when (method.name) {
                    "toString" -> {
                        val radix = args.firstOrNull()?.takeIf { it !is JsUndefined }?.let {
                            toInt32(toNumber(it))
                        }
                        if (radix == null || radix == 10) JsStr(numberToString(receiver.value))
                        else if (radix in 2..36 && receiver.value == Math.floor(receiver.value) &&
                            !receiver.value.isNaN() && !receiver.value.isInfinite() &&
                            kotlin.math.abs(receiver.value) < 9.007199254740992E15
                        ) {
                            JsStr(java.lang.Long.toString(receiver.value.toLong(), radix))
                        } else {
                            throw TencentComicJsException("不支持的数字进制转换")
                        }
                    }
                    "valueOf" -> receiver
                    else -> throw TencentComicJsException("不支持的数字方法：${method.name}")
                }
                is JsBool -> when (method.name) {
                    "toString" -> JsStr(if (receiver.value) "true" else "false")
                    "valueOf" -> receiver
                    else -> throw TencentComicJsException("不支持的布尔方法：${method.name}")
                }
                JsDocument -> when (method.name) {
                    "getElementsByTagName", "getElementsByClassName", "querySelector",
                    "querySelectorAll", "getElementById", "createElement",
                    "addEventListener", "removeEventListener" -> JsDocument
                    else -> throw TencentComicJsException("不支持的 document 方法：${method.name}")
                }
                JsMath -> callMathMethod(method.name, args)
                JsWindow -> throw TencentComicJsException("不支持调用 window 方法：${method.name}")
                is JsBuiltin, is JsMethod, is JsUndefined, JsNull ->
                    throw TencentComicJsException("不支持的调用：${method.name}")
            }
        }

        private fun callStringMethod(value: String, name: String, args: List<JsValue>): JsValue {
            return when (name) {
                "toString", "valueOf" -> JsStr(value)
                "charCodeAt" -> {
                    val index = if (args.isEmpty() || args[0] is JsUndefined) 0 else toInteger(args[0])
                    if (index < 0 || index >= value.length) JsNum(Double.NaN)
                    else JsNum(value[index].code.toDouble())
                }
                "charAt" -> {
                    val index = if (args.isEmpty() || args[0] is JsUndefined) 0 else toInteger(args[0])
                    JsStr(if (index in value.indices) value[index].toString() else "")
                }
                "substring" -> {
                    val length = value.length
                    var start = if (args.isEmpty() || args[0] is JsUndefined) 0 else toInteger(args[0])
                    var end = if (args.size < 2 || args[1] is JsUndefined) length else toInteger(args[1])
                    start = start.coerceIn(0, length)
                    end = end.coerceIn(0, length)
                    if (start > end) {
                        val temp = start
                        start = end
                        end = temp
                    }
                    JsStr(value.substring(start, end))
                }
                "substr" -> {
                    val length = value.length
                    var start = if (args.isEmpty() || args[0] is JsUndefined) 0 else toInteger(args[0])
                    if (start < 0) start = maxOf(length + start, 0)
                    val count = if (args.size < 2 || args[1] is JsUndefined) length - start
                    else toInteger(args[1]).coerceAtLeast(0)
                    if (start >= length || count <= 0) JsStr("")
                    else JsStr(value.substring(start, minOf(length, start + count)))
                }
                "slice" -> {
                    val length = value.length
                    var start = if (args.isEmpty() || args[0] is JsUndefined) 0 else toInteger(args[0])
                    var end = if (args.size < 2 || args[1] is JsUndefined) length else toInteger(args[1])
                    if (start < 0) start = maxOf(length + start, 0)
                    if (end < 0) end = maxOf(length + end, 0)
                    start = start.coerceIn(0, length)
                    end = end.coerceIn(0, length)
                    if (start >= end) JsStr("") else JsStr(value.substring(start, end))
                }
                "indexOf" -> {
                    val search = args.getOrNull(0)?.let { toStringValue(it, "indexOf") } ?: "undefined"
                    val from = if (args.size < 2 || args[1] is JsUndefined) 0
                    else toInteger(args[1]).coerceIn(0, value.length)
                    JsNum(value.indexOf(search, from).toDouble())
                }
                "trim" -> JsStr(value.trim())
                "toLowerCase" -> JsStr(value.lowercase())
                "toUpperCase" -> JsStr(value.uppercase())
                else -> throw TencentComicJsException("不支持的字符串方法：$name")
            }
        }

        private fun callMathMethod(name: String, args: List<JsValue>): JsValue {
            val numbers = args.map { toNumber(it) }
            val first = numbers.getOrNull(0) ?: Double.NaN
            val result = when (name) {
                "pow" -> Math.pow(first, numbers.getOrNull(1) ?: Double.NaN)
                "round" -> Math.floor(first + 0.5)
                "floor" -> Math.floor(first)
                "ceil" -> Math.ceil(first)
                "abs" -> Math.abs(first)
                "sqrt" -> Math.sqrt(first)
                "trunc" -> if (first >= 0) Math.floor(first) else Math.ceil(first)
                "sign" -> when {
                    first.isNaN() -> Double.NaN
                    first > 0 -> 1.0
                    first < 0 -> -1.0
                    else -> first
                }
                "min" -> if (numbers.isEmpty()) Double.POSITIVE_INFINITY
                else if (numbers.any { it.isNaN() }) Double.NaN else numbers.min()
                "max" -> if (numbers.isEmpty()) Double.NEGATIVE_INFINITY
                else if (numbers.any { it.isNaN() }) Double.NaN else numbers.max()
                else -> throw TencentComicJsException("不支持的 Math 方法：$name")
            }
            return JsNum(result)
        }
    }

    // ---------------------------------------------------------------------
    // JS 语义辅助
    // ---------------------------------------------------------------------

    private fun truthy(value: JsValue): Boolean = when (value) {
        is JsBool -> value.value
        is JsNum -> value.value != 0.0 && !value.value.isNaN()
        is JsStr -> value.value.isNotEmpty()
        JsUndefined, JsNull -> false
        JsDocument, JsWindow, JsMath, is JsBuiltin, is JsMethod -> true
    }

    private fun toNumber(value: JsValue): Double = when (value) {
        is JsNum -> value.value
        is JsStr -> stringToNumber(value.value)
        is JsBool -> if (value.value) 1.0 else 0.0
        JsNull -> 0.0
        JsUndefined -> Double.NaN
        JsDocument, JsWindow, JsMath, is JsBuiltin, is JsMethod ->
            throw TencentComicJsException("表达式包含不支持的数值转换")
    }

    private fun toStringValue(value: JsValue, where: String): String = when (value) {
        is JsStr -> value.value
        is JsNum -> numberToString(value.value)
        is JsBool -> if (value.value) "true" else "false"
        JsNull -> "null"
        JsUndefined -> "undefined"
        JsDocument, JsWindow, JsMath, is JsBuiltin, is JsMethod ->
            throw TencentComicJsException("$where 不支持对象转字符串")
    }

    private fun stringToNumber(text: String): Double {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return 0.0
        if (trimmed == "Infinity" || trimmed == "+Infinity") return Double.POSITIVE_INFINITY
        if (trimmed == "-Infinity") return Double.NEGATIVE_INFINITY
        if (trimmed.startsWith("0x") || trimmed.startsWith("0X")) {
            return trimmed.substring(2).toLongOrNull(16)?.toDouble() ?: Double.NaN
        }
        return trimmed.toDoubleOrNull() ?: Double.NaN
    }

    private fun toInteger(value: JsValue): Int {
        val number = toNumber(value)
        if (number.isNaN()) return 0
        if (number == 0.0 || number.isInfinite()) return 0
        return number.toLong().coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
    }

    private fun toInt32(number: Double): Int {
        if (number.isNaN() || number.isInfinite() || number == 0.0) return 0
        val truncated = number.toLong()
        val unsigned = truncated and 0xFFFFFFFFL
        return unsigned.toInt()
    }

    private fun toUint32(number: Double): Long {
        if (number.isNaN() || number.isInfinite() || number == 0.0) return 0L
        return number.toLong() and 0xFFFFFFFFL
    }

    private fun numberToString(value: Double): String {
        if (value.isNaN()) return "NaN"
        if (value.isInfinite()) return if (value > 0) "Infinity" else "-Infinity"
        if (value == 0.0) return "0"
        if (value == Math.floor(value) && kotlin.math.abs(value) < 1.0E21) {
            return value.toLong().toString()
        }
        return value.toString().removeSuffix(".0")
    }

    private fun strictEquals(left: JsValue, right: JsValue): Boolean = when {
        left is JsNum && right is JsNum -> left.value == right.value
        left is JsStr && right is JsStr -> left.value == right.value
        left is JsBool && right is JsBool -> left.value == right.value
        left is JsNull && right is JsNull -> true
        left is JsUndefined && right is JsUndefined -> true
        left is JsDocument && right is JsDocument -> true
        left is JsWindow && right is JsWindow -> true
        left is JsMath && right is JsMath -> true
        left is JsBuiltin && right is JsBuiltin -> left.name == right.name
        else -> false
    }

    private fun looseEquals(left: JsValue, right: JsValue): Boolean {
        // null/undefined 只与彼此宽松相等，不与数字/布尔/字符串隐式转换。
        if (left is JsNull || left is JsUndefined || right is JsNull || right is JsUndefined) {
            return (left is JsNull && right is JsUndefined) || (left is JsUndefined && right is JsNull)
        }
        if (left is JsNum && right is JsNum) return left.value == right.value
        if (left is JsStr && right is JsStr) return left.value == right.value
        if (left is JsBool || right is JsBool ||
            left is JsNum || right is JsNum ||
            left is JsStr || right is JsStr
        ) {
            val a = toNumber(left)
            val b = toNumber(right)
            return a == b
        }
        return strictEquals(left, right)
    }

    private fun jsParseInt(value: JsValue, radixArg: Int?): Double {
        var text = when (value) {
            is JsStr -> value.value
            is JsNum -> numberToString(value.value)
            is JsBool -> if (value.value) "true" else "false"
            JsNull -> "null"
            JsUndefined -> "undefined"
            else -> throw TencentComicJsException("parseInt 参数不支持")
        }.trim()
        var sign = 1.0
        if (text.startsWith("-")) {
            sign = -1.0
            text = text.substring(1)
        } else if (text.startsWith("+")) {
            text = text.substring(1)
        }
        var radix = when {
            radixArg == null || radixArg == 0 -> 10
            radixArg in 2..36 -> radixArg
            else -> return Double.NaN
        }
        if (radix == 16 && (text.startsWith("0x") || text.startsWith("0X"))) {
            text = text.substring(2)
        } else if (radix == 10 && radixArg == null &&
            (text.startsWith("0x") || text.startsWith("0X"))
        ) {
            radix = 16
            text = text.substring(2)
        }
        var index = 0
        var acc = 0.0
        while (index < text.length) {
            val digit = digitValue(text[index])
            if (digit < 0 || digit >= radix) break
            acc = acc * radix + digit
            index += 1
        }
        if (index == 0) return Double.NaN
        return sign * acc
    }

    private fun jsParseFloat(value: JsValue): Double {
        val text = when (value) {
            is JsStr -> value.value
            is JsNum -> numberToString(value.value)
            is JsBool -> if (value.value) "true" else "false"
            JsNull -> "null"
            JsUndefined -> "undefined"
            else -> throw TencentComicJsException("parseFloat 参数不支持")
        }.trim()
        val match = FLOAT_PREFIX.find(text) ?: return Double.NaN
        return match.value.toDoubleOrNull() ?: Double.NaN
    }

    private fun digitValue(ch: Char): Int = when (ch) {
        in '0'..'9' -> ch - '0'
        in 'a'..'z' -> ch - 'a' + 10
        in 'A'..'Z' -> ch - 'A' + 10
        else -> -1
    }

    private val FLOAT_PREFIX = Regex("""^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?""")

    private val BINARY_PRECEDENCE = mapOf(
        "||" to 1,
        "&&" to 2,
        "|" to 3,
        "^" to 4,
        "&" to 5,
        "==" to 6,
        "!=" to 6,
        "===" to 6,
        "!==" to 6,
        "<" to 7,
        ">" to 7,
        "<=" to 7,
        ">=" to 7,
        "<<" to 8,
        ">>" to 8,
        ">>>" to 8,
        "+" to 9,
        "-" to 9,
        "*" to 10,
        "/" to 10,
        "%" to 10
    )

    private val UNARY_OPS = setOf("!", "~", "+", "-")

    private val MULTI_PUNCT = setOf("==", "!=", "<=", ">=", "&&", "||", "<<", ">>")

    private val SINGLE_PUNCT = setOf(
        "+", "-", "*", "/", "%", "&", "|", "^", "~", "!", "<", ">",
        "?", ":", "(", ")", "[", "]", ".", ","
    )
}

/** nonce 表达式受限求值失败（语法不支持、白名单外标识符/属性、超限等）。 */
class TencentComicJsException(message: String) : Exception(message)
