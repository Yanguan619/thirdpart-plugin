package com.dsh.vbz.plugin.bilibilimanga

/**
 * 哔哩哔哩漫画 H5 阅读器的 `ultra_sign` 参数（移植自 Mihon/Keiyoushi 的公开实现）。
 *
 * 三段哈希（查询串、请求体、掩码请求体）生成 29 字节种子，再取两次哈希得到 48 个字符，
 * 最后把时间戳的 11 位十六进制写入固定位置。仅用于官方公开页面所用的匿名请求，
 * 不涉及账号态、登录、付费或 DRM。
 */
object UltraSign {
    fun sign(body: String, ts: Long): String {
        val queryHash = hash(SIGNED_QUERY + ts.toString(16))
        val bodyHash = hash(body + (ts ushr 7).toString(2))
        val maskedBodyHash = hash(
            maskBody(
                body.encodeToByteArray(),
                if (ts % 2 == 0L) ALPHABET_EVEN_TS else ALPHABET_ODD_TS
            )
        )

        val seed = seed(ts, queryHash, bodyHash, maskedBodyHash)
        val first = hash(seed + queryHash.byteAt(7) + bodyHash.byteAt(29))
        val second = hash(seed + maskedBodyHash.byteAt(31))
        val sign = (first.take(24) + second.take(24)).toCharArray()

        val tsHex = ts.toString(16).padStart(TS_POSITIONS.size, '0')
        TS_POSITIONS.forEachIndexed { i, position -> sign[position] = tsHex[i] }
        return String(sign)
    }

    private fun seed(ts: Long, queryHash: String, bodyHash: String, maskedBodyHash: String): ByteArray {
        fun tsByte(shift: Int) = (ts ushr shift).toByte()
        return byteArrayOf(
            1, tsByte(23), 0, 0, 0, 2, bodyHash.byteAt(11), 0, 0, 5, 0, 0, tsByte(24), 7, tsByte(15), 7, 2,
            maskedBodyHash.byteAt(19), queryHash.byteAt(23), tsByte(8), 1, 1, 0, 6, 5, 0, 4, bodyHash.byteAt(7), tsByte(31),
        )
    }

    private fun String.byteAt(index: Int) = this[index].code.toByte()

    internal fun hash(input: String) = hash(input.encodeToByteArray())

    internal fun hash(input: ByteArray): String {
        var a = 0xDEADBEEF.toInt()
        var b = 0x12345678
        var c = 0xABCDEF01.toInt()
        var d = 0xFEEDCAFE.toInt()
        val padded = pad(input)
        for (offset in padded.indices step 4) {
            val word = padded.readIntLittleEndian(offset)
            val t1 = choose(b, a, d) + c + word
            val t2 = word + b + (t1 xor a xor d)
            val t3 = a + word + choose(t2, t1, d)
            d = (word + d + (t2 xor t1 xor t3)).rotateLeft(11)
            a = t3.rotateLeft(3)
            c = t1.rotateLeft(5)
            b = t2.rotateLeft(7)
        }
        return buildString {
            for (word in intArrayOf(c, b, a, d)) {
                for (shift in 28 downTo 0 step 4) append(HASH_ALPHABET[(word ushr shift) and 15])
            }
        }
    }

    private fun choose(selector: Int, x: Int, y: Int) = (selector and x) or (selector.inv() and y)

    private fun pad(input: ByteArray): ByteArray {
        val padded = input.copyOf(((input.size + 9) / 64 + 1) * 64)
        padded[input.size] = 0x80.toByte()
        val bits = input.size.toLong() * 8
        for (i in 0 until 8) padded[padded.size - 8 + i] = (bits ushr (8 * i)).toByte()
        return padded
    }

    private fun ByteArray.readIntLittleEndian(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or
            ((this[offset + 1].toInt() and 0xFF) shl 8) or
            ((this[offset + 2].toInt() and 0xFF) shl 16) or
            ((this[offset + 3].toInt() and 0xFF) shl 24)

    private fun maskBody(body: ByteArray, alphabet: String): String {
        val padding = (3 - body.size % 3) % 3
        val stream = keystream(body.size)
        val bytes = ByteArray(body.size + padding)
        for (i in body.indices) bytes[i] = (body[i].toInt() xor stream[i].toInt()).toByte()
        return buildString {
            for (i in bytes.indices step 3) {
                val group = ((bytes[i].toInt() and 0xFF) shl 16) or
                    ((bytes[i + 1].toInt() and 0xFF) shl 8) or
                    (bytes[i + 2].toInt() and 0xFF)
                for (shift in 18 downTo 0 step 6) append(alphabet[(group ushr shift) and 63])
            }
            repeat(padding) { append('=') }
        }
    }

    private fun keystream(length: Int): ByteArray {
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + RC4_KEY[i % RC4_KEY.size] + s[i]) and 255
            val swapped = s[j]
            s[j] = s[i]
            s[i] = swapped xor i
        }
        var i = 0
        j = 0
        return ByteArray(length) {
            i = (i + 1) and 255
            j = (j + s[i]) and 255
            val swapped = s[i]
            s[i] = s[j]
            s[j] = swapped
            s[(s[i] + s[j] + 1) and 255].toByte()
        }
    }

    private const val SIGNED_QUERY = "a810devicepcnov27platformweb"
    private val RC4_KEY = intArrayOf(1, 3, 7)
    private const val ALPHABET_EVEN_TS = "UalVqQk8T7+5oJxC6MzIniWDrc3XERGN/wdLyp90mf2tHuvsgeSjZbBF1KAOPhY4"
    private const val ALPHABET_ODD_TS = "zI3XZb8T7+5opF1KJxUaBqQk90mf6MlVCEceSjAOPhY42RGN/wdLytHuvsgniWDr"
    private val HASH_ALPHABET = "0123456789abcdef".map {
        "br5NH9CxpvJzmEt3OqoF7jgWMIZ2UnASfc8K6XaLYylT1eVBGh4sdQkDwRP0ui"[it.code % 62]
    }
    private val TS_POSITIONS = intArrayOf(41, 37, 23, 29, 13, 19, 5, 47, 7, 11, 17)
}
