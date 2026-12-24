package com.dsh.vbz.plugin.samanhua

import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import kotlin.random.Random

/**
 * 飒漫画 H5 公开搜索签名（纯 Kotlin，无 JS 引擎、无账号态）。
 *
 * 来源（2026-12-20 复核）：
 * - `http://www.samanhua.com/_nuxt/219c8ea.js` 的 axios 请求拦截器
 *   （`client: web-kumanhua-pc`、`timeStamp`、`nonce`、`sign`、`telDeviceNo`）；
 * - MD5 实现位于 `http://www.samanhua.com/_nuxt/a151f8c.js` 模块 49（blueimp-md5，输出小写 hex）；
 * - `nonce` 生成位于 `/_nuxt/a151f8c.js` 模块 96（16 位 `[0-9A-Za-z]` 随机串）；
 * - `telDeviceNo` 来自 `/_nuxt/219c8ea.js` 的 `getMacId()`（cookie `samanhua-mac-id`，
 *   值形如 UUID v4；匿名场景仅作为随机设备标识，不是登录凭据）。
 *
 * 实测核对：用 2026-12-20 在官网页面捕获的 axios 请求
 * `GET /kuman-es/esSearch/webCartoonSearch?keyWord=斗罗大陆&pageSize=3&pageNum=1`
 * （timeStamp=1797703375919, nonce=9K7Bu1qhlYptZ6pB）复算得到
 * `sign=dc7fa77e1adeb3bab8f888d14ca3580b`，与官网 H5 实际发出的 `sign` 头逐字符一致。
 *
 * 注意：前端拦截器只把「按 key 排序后的参数值」用 `&` 拼接（不含 `key=`），
 * 不是 `key=value` 形式；`video-scout` 简报里的固定向量按 `key=value` 计算，与
 * 现场 H5 请求不一致，这里以实际 H5 请求为准并在单测里覆盖该现场向量。
 *
 * 签名仅用于匿名公开搜索；不发送 token，不读取/注入任何 Cookie。当前（2026-12-20）
 * 该接口对官网 H5 自身也返回 404，客户端会给出可读降级提示。
 */
object SaMangaSigner {
    /** 前端硬编码的公开 appKey（不是账号密钥）。 */
    const val APP_KEY = "9e7f4577d68c0e3b4f"
    const val SEARCH_PATH = SaMangaSite.SEARCH_PATH
    const val NONCE_LENGTH = 16

    private const val NONCE_ALPHABET =
        "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"

    data class SignedSearch(
        val timeStamp: Long,
        val nonce: String,
        val sign: String,
        val telDeviceNo: String,
        val canonical: String
    )

    /** 小写 32 位 MD5 hex（UTF-8），等价前端 blueimp-md5 的默认输出。 */
    fun md5Hex(input: String): String {
        val digest = MessageDigest.getInstance("MD5").digest(input.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val v = byte.toInt() and 0xFF
            out.append(HEX[v ushr 4])
            out.append(HEX[v and 0x0F])
        }
        return out.toString()
    }

    /** 16 位 `[0-9A-Za-z]` 随机串；字符集与前端模块 96 默认一致（数字 + 大小写字母）。 */
    fun nonce(length: Int = NONCE_LENGTH, random: Random = Random.Default): String {
        require(length > 0) { "nonce 长度必须大于 0" }
        val out = StringBuilder(length)
        repeat(length) {
            out.append(NONCE_ALPHABET[random.nextInt(NONCE_ALPHABET.length)])
        }
        return out.toString()
    }

    /** 匿名设备标识：等价前端 `getMacId()` 生成的 UUID v4（仅内存持有，不落盘、不复用登录态）。 */
    fun newDeviceId(): String = UUID.randomUUID().toString()

    /**
     * 生成待签名串（不含 token；匿名请求不追加 token）。
     *
     * `params` 按 key 字典序排序、过滤 null/空串，把**值**用 `&` 连接；
     * 空参数时以 APP_KEY 开头，否则 `值串 + "&" + APP_KEY`；
     * 之后依次追加 `&timeStamp&nonce&path`（以及可选 token）。
     */
    fun canonicalString(
        params: Map<String, Any?>,
        path: String,
        timeStamp: Long,
        nonce: String,
        token: String? = null
    ): String {
        val values = params.entries
            .filter { (_, value) -> value != null && jsString(value).isNotEmpty() }
            .sortedBy { it.key }
            .map { (_, value) -> jsString(value) }
        val joined = values.joinToString("&")
        val builder = StringBuilder()
        if (joined.isEmpty()) {
            builder.append(APP_KEY)
        } else {
            builder.append(joined).append('&').append(APP_KEY)
        }
        builder.append('&').append(timeStamp)
        builder.append('&').append(nonce)
        builder.append('&').append(path)
        if (!token.isNullOrEmpty()) builder.append('&').append(token)
        return builder.toString()
    }

    /** 双重 MD5：`md5Hex(md5Hex(r).substring(1).uppercase())`，最终小写 hex。 */
    fun signCanonical(canonical: String): String {
        val inner = md5Hex(canonical)
        return md5Hex(inner.substring(1).uppercase(Locale.ROOT))
    }

    /** 搜索接口的待签名参数（keyWord/pageSize/pageNum）。 */
    fun searchParams(keyword: String, pageSize: Int, pageNum: Int): Map<String, Any?> =
        linkedMapOf("keyWord" to keyword, "pageSize" to pageSize, "pageNum" to pageNum)

    fun signForSearch(
        keyword: String,
        pageSize: Int,
        pageNum: Int,
        timeStamp: Long,
        nonce: String,
        token: String? = null
    ): String = signCanonical(
        canonicalString(searchParams(keyword, pageSize, pageNum), SEARCH_PATH, timeStamp, nonce, token)
    )

    /**
     * 生成一次搜索的签名与请求头。
     *
     * `deviceId` 由调用方在内存中固定复用；失败/重试时不轮换 nonce 之外的设备标识，
     * 不切换账号态。`nonce` 每次请求重新生成。
     */
    fun signSearch(
        keyword: String,
        pageSize: Int,
        pageNum: Int,
        timeStamp: Long,
        nonce: String,
        deviceId: String,
        token: String? = null
    ): SignedSearch {
        val canonical = canonicalString(
            searchParams(keyword, pageSize, pageNum),
            SEARCH_PATH,
            timeStamp,
            nonce,
            token
        )
        return SignedSearch(
            timeStamp = timeStamp,
            nonce = nonce,
            sign = signCanonical(canonical),
            telDeviceNo = deviceId,
            canonical = canonical
        )
    }

    private fun jsString(value: Any?): String = when (value) {
        null -> ""
        is String -> value
        is Number, is Boolean -> value.toString()
        is Map<*, *> -> value.entries.joinToString(",", "{", "}") { (k, v) ->
            "\"${escapeJson(k.toString())}\":${jsonValue(v)}"
        }
        is List<*> -> value.joinToString(",", "[", "]") { jsonValue(it) }
        else -> value.toString()
    }

    private fun jsonValue(value: Any?): String = when (value) {
        null -> "null"
        is String -> "\"${escapeJson(value)}\""
        is Number, is Boolean -> value.toString()
        is Map<*, *>, is List<*> -> jsString(value)
        else -> "\"${escapeJson(value.toString())}\""
    }

    private fun escapeJson(value: String): String = buildString(value.length) {
        for (c in value) {
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
    }

    private const val HEX = "0123456789abcdef"
}
