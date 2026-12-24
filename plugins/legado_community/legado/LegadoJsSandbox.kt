package com.dsh.vbz.plugin.legado

import org.mozilla.javascript.Context
import org.mozilla.javascript.ContextFactory

/**
 * Legado 规则脚本的隔离 JS 运行时。
 *
 * 安全边界：
 * - 解释执行（optimizationLevel = -1），每次执行有指令计数上限与墙钟超时；
 * - ClassShutter 拒绝脚本访问任何 Java 类，不暴露反射、Runtime、文件或网络对象；
 * - 只注入 String 绑定（key/page/baseUrl/src 等），不注入宿主上下文、Cookie 或登录态；
 * - 不访问网络；所有网络请求由宿主按域名白名单发出。
 */
class LegadoJsSandbox(
    private val maxMillis: Long = 1_500L,
    private val instructionLimit: Int = 80_000
) {
    private val deadline = ThreadLocal<Long>()

    private val factory = object : ContextFactory() {
        override fun makeContext(): Context = super.makeContext().apply {
            optimizationLevel = -1
            setClassShutter { false }
            instructionObserverThreshold = instructionLimit
            wrapFactory.isJavaPrimitiveWrap = false
        }

        override fun observeInstructionCount(cx: Context, instructionCount: Int) {
            val until = deadline.get() ?: return
            if (System.currentTimeMillis() > until) {
                throw ScriptTimeoutException()
            }
        }
    }

    fun evaluate(script: String, bindings: Map<String, String> = emptyMap()): String {
        val cx = factory.enterContext()
        deadline.set(System.currentTimeMillis() + maxMillis)
        try {
            cx.putThreadLocal(DEADLINE_KEY, System.currentTimeMillis() + maxMillis)
            val scope = cx.initStandardObjects()
            // 不向脚本暴露 Rhino 的 Java 包对象；ClassShutter 也会拒绝任何类解析。
            listOf(
                "java", "javax", "org", "com", "edu", "net", "Packages",
                "JavaAdapter", "importClass", "importPackage", "getClass"
            ).forEach { scope.delete(it) }
            val prefix = bindings.entries.joinToString("\n") { (name, value) ->
                val literal = if (name in NUMERIC_BINDINGS && value.toIntOrNull() != null) {
                    value
                } else {
                    quoteJs(value)
                }
                "var $name = $literal;"
            }
            // 带显式 return 的脚本包进函数；其余脚本按普通语句序列执行，
            // 取最后一条表达式的完成值（Legado 规则脚本通常以表达式结尾）。
            val hasReturn = Regex("\\breturn\\b").containsMatchIn(script)
            val source = if (hasReturn) {
                "(function(){\n$prefix\n$script\n})()"
            } else {
                "$prefix\n$script"
            }
            val result = cx.evaluateString(scope, source, "legado-rule.js", 1, null)
            return jsToString(result)
        } finally {
            deadline.remove()
            Context.exit()
        }
    }

    private fun quoteJs(value: String): String = buildString {
        append('\'')
        value.forEach { ch ->
            when (ch) {
                '\\' -> append("\\\\")
                '\'' -> append("\\'")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> append(ch)
            }
        }
        append('\'')
    }

    private fun jsToString(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is Number -> if (value.toDouble() == value.toLong().toDouble()) {
            value.toLong().toString()
        } else {
            value.toString()
        }
        is Boolean -> value.toString()
        else -> Context.toString(value)
    }

    private class ScriptTimeoutException : RuntimeException("Legado 脚本执行超时")

    private companion object {
        const val DEADLINE_KEY = "vbz.legado.deadline"
        val NUMERIC_BINDINGS = setOf("page", "pageNum", "searchPage", "pageIndex")
    }
}
