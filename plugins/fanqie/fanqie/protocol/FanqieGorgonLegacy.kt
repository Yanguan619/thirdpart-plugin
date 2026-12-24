package com.dsh.vbz.plugin.fanqie.protocol

import java.security.MessageDigest
import java.util.concurrent.ThreadLocalRandom

/**
 * 旧版 8404 `x-gorgon` 请求签名。
 *
 * 参考实现只在设备注册链路（`registerkey` 与 `app_alert_check`）打开它；
 * 播放 V5 门走 `FanqieV5Gorgon`。算法与参考 `sign/gorgon.rs` 的
 * `generate_x_gorgon` 线协议一致，输出小写十六进制。
 */
object FanqieGorgonLegacy {
    fun generateXGorgon(
        param: String,
        timestampSec: Long = System.currentTimeMillis() / 1000,
        random: ByteArray? = null
    ): String {
        val rnd = random?.takeIf { it.size >= 2 }
            ?: ByteArray(2).also { bytes ->
                val randomInt = ThreadLocalRandom.current().nextInt()
                bytes[0] = (randomInt and 0xFF).toByte()
                bytes[1] = ((randomInt ushr 8) and 0xFF).toByte()
            }
        val md5 = MessageDigest.getInstance("MD5").digest(param.toByteArray(Charsets.UTF_8))
        val data = ByteArray(16)
        System.arraycopy(md5, 0, data, 0, 4)
        data[4] = 0
        data[5] = 0
        data[6] = 0
        data[7] = 0
        data[8] = 0
        data[9] = 1
        data[10] = 7
        data[11] = 4
        val ts = (timestampSec and 0xFFFFFFFFL).toInt()
        data[12] = (ts ushr 24).toByte()
        data[13] = (ts ushr 16).toByte()
        data[14] = (ts ushr 8).toByte()
        data[15] = ts.toByte()

        val table = LongArray(256) { it.toLong() }
        val r1 = rnd[0].toLong() and 0xFFL
        val r2 = rnd[1].toLong() and 0xFFL
        val key = longArrayOf(74L, 0L, 22L, r2, 71L, 108L, 0L, r1)

        var j = 0L
        for (i in 0 until 256) {
            j = (j + table[i] + key[i and 7]) and 0xFFFFFFFFL
            j = j and 255L
            table[i] = table[j.toInt()]
        }

        val dlen = data.size
        var k = 0L
        for (i in 1..dlen) {
            val x = (i - 1).toLong()
            val idx = ((((x xor 1L) + (x and 1L)) shl 1) and 255L).toInt()
            val tableVal = table[idx]
            val xorVal = k xor tableVal
            k = (((k or tableVal) shl 1) - xorVal) and 0xFFFFFFFFL
            val idx2 = (k and 255L).toInt()
            val tableVal2 = table[idx2]
            table[idx] = tableVal2
            table[idx2] = tableVal2
            val encIdx = ((tableVal2 or tableVal2) + (tableVal2 and tableVal2)).and(255L).toInt()
            data[i - 1] = ((data[i - 1].toLong() and 0xFFL) xor table[encIdx]).toByte()
        }

        val w2 = 0xFFFFFFAAL
        val w3 = 85L
        val w4 = 51L
        val lenInv = dlen.toLong().inv() and 0xFFFFFFFFL
        for (i in 1..dlen) {
            var value = data[i - 1].toLong() and 0xFFL
            value = ((value shr 4) and 15L) or ((value and 15L) shl 4)
            data[i - 1] = (value and 255L).toByte()
            if (i == dlen) {
                data[i - 1] = (value xor (data[0].toLong() and 0xFFL)).toByte()
            } else {
                val next = data[i].toLong() and 0xFFL
                data[i - 1] = ((value or next) - (value and next)).toByte()
            }
            value = data[i - 1].toLong() and 0xFFL
            val t1 = w2 and (value shl 1)
            val t2 = w3 and (value shr 1)
            value = t1 or t2
            val t3 = value shl 2
            val t4 = w4 and (value shr 2)
            var mix = (t3 and 0xFFFFFFCFL) or t4
            val high = (mix shr 4) and 15L
            val low = mix and 268435455L
            mix = (low shl 4) or high
            value = mix xor lenInv
            data[i - 1] = (value and 255L).toByte()
        }

        val out = ByteArray(6 + data.size)
        out[0] = 132.toByte()
        out[1] = 4
        out[2] = rnd[0]
        out[3] = rnd[1]
        out[4] = 0
        out[5] = 0
        System.arraycopy(data, 0, out, 6, data.size)
        return FanqieCrypto.bytesToHex(out)
    }
}
