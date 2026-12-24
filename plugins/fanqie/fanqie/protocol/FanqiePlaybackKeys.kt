package com.dsh.vbz.plugin.fanqie.protocol

/**
 * 音频/视频加密流的公开元数据解密常量与方法。
 *
 * `spade_a` 是服务端下发的 CENC 密钥封装；只在内存中派生出 16 字节内容密钥，
 * 不落盘、不写入日志。算法与官方客户端协议对齐。
 */
object FanqiePlaybackKeys {
    private const val SPADE_BASE64_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** 从 `encrypt_info.spade_a` 派生 CENC-AES-CTR 内容密钥；失败返回 null。 */
    fun deriveSpadeContentKey(value: String): ByteArray? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        val raw = decodeBase64Lenient(trimmed) ?: return null
        if (raw.size < 3) return null
        val outLen = raw.size - ((raw[0].toInt() xor raw[1].toInt() xor raw[2].toInt()) and 0xFF) + 0x2F
        if (outLen < 33 || outLen + 1 > raw.size) return null
        val src = raw.copyOfRange(1, 1 + outLen)
        val buf = ByteArray(src.size)
        var prevA: Int = 0x55
        var prevB: Int = 0xF6
        for (i in src.indices) {
            val cur = src[i].toInt() and 0xFF
            val keep: Int
            if (i and 1 == 1) {
                keep = cur
            } else {
                keep = prevA
                prevA = prevB
                prevB = cur
            }
            val value2 = ((prevA xor cur) - Integer.bitCount(i) - 0x15) and 0xFF
            buf[i] = value2.toByte()
            prevA = keep
        }
        val keyHex = String(buf, 1, 32, Charsets.US_ASCII)
        if (!keyHex.matches(Regex("[0-9a-fA-F]{32}"))) return null
        return FanqieCrypto.hexToBytes(keyHex)
    }

    /** 视频模型的 `key_seed`（base64）解码；用于解开 spade 密文形式的播放地址。 */
    fun decodeKeySeed(value: String): ByteArray? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        return decodeBase64Lenient(trimmed)
    }

    /**
     * 解开 spade 密文播放地址（base64 解出以 `a8 00 01 00` 开头）。
     * 失败返回 null；只在内存中处理。
     */
    fun decryptSpadeUrl(value: String, keySeed: ByteArray): String? {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return null
        val raw = decodeBase64Lenient(trimmed) ?: return null
        if (raw.size < 5 || (raw[0].toInt() and 0xFF) != 168 || raw[2].toInt() != 1 || raw[3].toInt() != 0) {
            return null
        }
        val cipherLen = (raw.size - 4) / 16 * 16
        if (cipherLen <= 0) return null
        val cipherData = raw.copyOfRange(4, 4 + cipherLen)
        val h1 = FanqieCrypto.sha512(keySeed)
        val seed = h1 + SPADE_CONSTANTS
        val h2 = FanqieCrypto.sha512(seed)
        val out = runCatching {
            val plain = FanqieCrypto.aesCbcDecrypt(cipherData, h2.copyOfRange(0, 16), h2.copyOfRange(16, 32))
            FanqieCrypto.pkcs7UnpadStrict(plain, 16)
        }.getOrNull() ?: return null
        return out.toString(Charsets.UTF_8).trimEnd('\u0000')
    }

    private val SPADE_CONSTANTS = intArrayOf(
        77, 212, 194, 230, 184, 49, 98, 9, 14, 82, 179, 199, 166, 115, 59, 164, 28, 178, 70, 43,
        130, 154, 181, 138, 25, 107, 57, 219, 87, 23, 117, 36, 244, 155, 175, 127, 8, 232, 214,
        141, 38, 167, 46, 55, 193, 169, 90, 47, 31, 5, 165, 24, 146, 174, 242, 148, 151, 50, 182,
        42, 56, 170, 221, 88
    ).map { it.toByte() }.toByteArray()

    private fun decodeBase64Lenient(value: String): ByteArray? {
        val cleaned = value.filterNot { it == '\r' || it == '\n' }
        val pad = (4 - cleaned.length % 4) % 4
        val padded = cleaned + "=".repeat(pad)
        return runCatching { FanqieCrypto.base64Decode(padded) }.getOrNull()
    }
}
