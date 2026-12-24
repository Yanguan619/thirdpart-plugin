package com.dsh.vbz.plugin.bilibilimanga

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec

/**
 * P-256 公钥与 H5 阅读器使用的未压缩 raw 点格式互转（0x04 || X(32) || Y(32)）。
 */
object Ece {
    fun publicKeyToRaw(key: ECPublicKey): ByteArray {
        val out = ByteArray(65)
        out[0] = 0x04
        key.w.affineX.toFixed(32).copyInto(out, 1)
        key.w.affineY.toFixed(32).copyInto(out, 33)
        return out
    }

    fun rawToPublicKey(raw: ByteArray): ECPublicKey {
        require(raw.size == 65 && raw[0].toInt() == 0x04) { "无效的 P-256 公钥" }
        val x = BigInteger(1, raw.copyOfRange(1, 33))
        val y = BigInteger(1, raw.copyOfRange(33, 65))
        val params = AlgorithmParameters.getInstance("EC").apply {
            init(ECGenParameterSpec("secp256r1"))
        }.getParameterSpec(ECParameterSpec::class.java)
        val spec = ECPublicKeySpec(ECPoint(x, y), params)
        return KeyFactory.getInstance("EC").generatePublic(spec) as ECPublicKey
    }

    private fun BigInteger.toFixed(size: Int): ByteArray {
        val bytes = toByteArray()
        val out = ByteArray(size)
        if (bytes.size > size) {
            bytes.copyInto(out, 0, bytes.size - size, bytes.size)
        } else {
            bytes.copyInto(out, size - bytes.size, 0, bytes.size)
        }
        return out
    }
}
