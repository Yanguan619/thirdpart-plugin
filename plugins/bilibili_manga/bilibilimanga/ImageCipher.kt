package com.dsh.vbz.plugin.bilibilimanga

import java.io.IOException
import java.security.GeneralSecurityException
import java.security.PrivateKey
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * H5 ImageToken 返回的带 `cpx` 参数的图片解密（移植自 Mihon/Keiyoushi 的公开实现）。
 *
 * 布局：1 字节 mode，接着是插入了 69 个 marker 字节的图片；marker 4..68 是服务端 P-256 公钥。
 * 图片头部用 ECDH 共享密钥按 `cpx` 给出的 IV 做 AES 加密，其余为明文。
 */
object ImageCipher {
    fun decrypt(encrypted: ByteArray, cpx: ByteArray, ts: Long, privateKey: PrivateKey): ByteArray {
        val imageLength = encrypted.size - 1 - MARKER_COUNT
        if (imageLength <= MARKER_COUNT) throw IOException("Image too short to decrypt")
        val mode = MODES[encrypted[0].toInt()] ?: throw IOException("Unknown image mode ${encrypted[0]}")
        val markers = markerPositions(imageLength, ts - imageLength - MARKER_COUNT)

        val serverKey = ByteArray(SERVER_KEY_SIZE) { encrypted[1 + markers[SERVER_KEY_MARKER + it]] }
        val image = ByteArray(imageLength)
        var outIndex = 0
        var start = 0
        for (marker in markers) {
            val length = marker - start
            encrypted.copyInto(image, outIndex, 1 + start, 1 + start + length)
            outIndex += length
            start = marker + 1
        }
        val tailLength = encrypted.size - 1 - start
        encrypted.copyInto(image, outIndex, 1 + start, 1 + start + tailLength)

        val iv = IvParameterSpec(cpx.copyOfRange(mode.ivOffset, mode.ivOffset + 16))
        val headLength = minOf(mode.encryptedLength, imageLength)
        val cipher = Cipher.getInstance(mode.transformation)
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(sharedSecret(serverKey, privateKey), "AES"),
            iv
        )
        val plainHead = cipher.doFinal(image, 0, headLength)
        return ByteArray(plainHead.size + imageLength - headLength).also {
            plainHead.copyInto(it, 0)
            image.copyInto(it, plainHead.size, headLength, imageLength)
        }
    }

    private fun markerPositions(range: Int, seed: Long): IntArray {
        var state = seed and 0xFFFFFFFFL
        val positions = LinkedHashSet<Int>()
        while (positions.size < MARKER_COUNT) {
            state = (state * 1664525L + 1013904223L) and 0xFFFFFFFFL
            positions += (state.toDouble() / 4294967296.0 * range).toInt()
        }
        return positions.toIntArray().apply { sort() }
    }

    private fun sharedSecret(serverKey: ByteArray, privateKey: PrivateKey): ByteArray =
        try {
            KeyAgreement.getInstance("ECDH").run {
                init(privateKey)
                doPhase(Ece.rawToPublicKey(serverKey), true)
                generateSecret()
            }
        } catch (e: GeneralSecurityException) {
            throw IOException("Image decryption failed", e)
        } catch (e: IllegalArgumentException) {
            throw IOException("Image decryption failed", e)
        }

    private class Mode(val transformation: String, val ivOffset: Int, val encryptedLength: Int)

    private val MODES = mapOf(
        3 to Mode("AES/CTR/NoPadding", 25, 25600),
        6 to Mode("AES/CBC/PKCS5Padding", 33, 21520),
        7 to Mode("AES/CTR/NoPadding", 25, 25600),
        8 to Mode("AES/CTR/NoPadding", 31, 25600),
    )

    private const val MARKER_COUNT = 69
    private const val SERVER_KEY_MARKER = 4
    private const val SERVER_KEY_SIZE = 65
}
