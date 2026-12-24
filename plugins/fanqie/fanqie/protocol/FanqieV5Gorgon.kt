package com.dsh.vbz.plugin.fanqie.protocol

/**
 * V5 请求的 x-gorgon 变体（8404 方案）。用于匿名播放身份注册与 V5 播放取流。
 * 线协议常量不含凭据；调用方提供时间戳与随机 nonce。
 */
object FanqieV5Gorgon {
    fun generateV5Gorgon(query: String, body: ByteArray, ts: Int, nonce: Int): String {
        val data = ByteArray(20)
        System.arraycopy(FanqieCrypto.md5(query.encodeToByteArray()), 0, data, 0, 4)
        System.arraycopy(FanqieCrypto.md5(body), 0, data, 4, 4)
        // 8..11 保持 0
        writeLe32(data, 12, 67_503_104)
        data[16] = (ts ushr 24).toByte()
        data[17] = (ts ushr 16).toByte()
        data[18] = (ts ushr 8).toByte()
        data[19] = ts.toByte()

        val key = intArrayOf(
            0x4A, 0x40, 0x16, (nonce ushr 8) and 0xFF, 0x47, 0x6C, 1, nonce and 0xFF
        )
        val table = IntArray(256) { it }
        var j = 0
        for (index in 0 until 256) {
            j = (j + table[index] + key[index % 8]) and 255
            table[index] = table[j]
        }
        j = 0
        for (index in data.indices) {
            j = (j + table[index + 1]) and 255
            val value = table[j]
            table[index + 1] = value
            data[index] = (data[index].toInt() xor table[(value * 2) and 255]).toByte()
        }
        for (index in data.indices) {
            val value = rotl4(data[index].toInt() and 0xFF)
            val next = if (index + 1 < data.size) data[index + 1].toInt() and 0xFF else data[0].toInt() and 0xFF
            val mixed = ((next xor value).let { Integer.reverse(it) ushr 24 } xor 20) and 0xFF
            data[index] = mixed.inv().toByte()
        }
        val out = StringBuilder(6 + data.size * 2)
        out.append("8404")
        for (byte in intArrayOf(nonce and 0xFF, (nonce ushr 8) and 0xFF, 0x40, 1)) {
            appendHex(out, byte)
        }
        data.forEach { appendHex(out, it.toInt() and 0xFF) }
        return out.toString()
    }

    private fun rotl4(value: Int): Int = ((value shl 4) or (value ushr 4)) and 0xFF

    private fun appendHex(out: StringBuilder, value: Int) {
        out.append("0123456789abcdef"[value ushr 4])
        out.append("0123456789abcdef"[value and 15])
    }

    private fun writeLe32(out: ByteArray, off: Int, value: Int) {
        out[off] = value.toByte()
        out[off + 1] = (value ushr 8).toByte()
        out[off + 2] = (value ushr 16).toByte()
        out[off + 3] = (value ushr 24).toByte()
    }
}
