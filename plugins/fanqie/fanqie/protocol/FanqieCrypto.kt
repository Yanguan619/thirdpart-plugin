package com.dsh.vbz.plugin.fanqie.protocol

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 番茄官方客户端协议用到的纯密码学工具。
 *
 * 全部在内存中完成，不读写文件、不调用随机设备以外的系统能力；随机数只用于
 * 协议要求的随机字段（Ladon 临时键、Argus 随机数、设备指纹）。算法参数沿用
 * novel-sound 公开历史实现中的线协议常量，未携带任何账号/登录态。
 */
object FanqieCrypto {
    const val BLOCK_SIZE = 16
    const val MAX_GUNZIP_BYTES = 16 * 1024 * 1024

    private val random = SecureRandom()

    fun randomBytes(size: Int): ByteArray = ByteArray(size).also { random.nextBytes(it) }

    fun randomHexLower(size: Int): String {
        val chars = "0123456789abcdef"
        val bytes = randomBytes(size)
        return buildString(size) { bytes.forEach { append(chars[(it.toInt() and 0xFF) % 16]) } }
    }

    fun randomAlnum(size: Int): String {
        val chars = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        val bytes = randomBytes(size)
        return buildString(size) { bytes.forEach { append(chars[(it.toInt() and 0xFF) % chars.length]) } }
    }

    fun randomUuidV4(): String {
        val b = randomBytes(16)
        b[6] = ((b[6].toInt() and 0x0F) or 0x40).toByte()
        b[8] = ((b[8].toInt() and 0x3F) or 0x80).toByte()
        val hex = bytesToHex(b)
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-" +
            "${hex.substring(16, 20)}-${hex.substring(20, 32)}"
    }

    fun randomInt(): Int = random.nextInt()

    fun randomBoolean(): Boolean = random.nextBoolean()

    fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.length % 2 == 0) { "hex length must be even" }
        return ByteArray(clean.length / 2) { i ->
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            require(hi >= 0 && lo >= 0) { "invalid hex" }
            ((hi shl 4) or lo).toByte()
        }
    }

    fun bytesToHex(bytes: ByteArray, upper: Boolean = false): String {
        val digits = if (upper) "0123456789ABCDEF" else "0123456789abcdef"
        return buildString(bytes.size * 2) {
            bytes.forEach { b ->
                val v = b.toInt() and 0xFF
                append(digits[v ushr 4])
                append(digits[v and 0x0F])
            }
        }
    }

    fun base64Encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun base64Decode(value: String): ByteArray = Base64.getDecoder().decode(value)

    fun base64UrlNoPadEncode(bytes: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    fun md5(data: ByteArray): ByteArray = MessageDigest.getInstance("MD5").digest(data)

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    fun sha512(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-512").digest(data)

    fun md5Hex(data: ByteArray): String = bytesToHex(md5(data))

    // ---------------------------------------------------------------------
    // SM3
    // ---------------------------------------------------------------------

    fun sm3(data: ByteArray): ByteArray {
        val iv = intArrayOf(
            0x7380166f, 0x4914b2b9, 0x172442d7, 0xda8a0600.toInt(),
            0xa96f30bc.toInt(), 0x163138aa, 0xe38dee4d.toInt(), 0xb0fb0e4e.toInt()
        )
        val origLen = data.size
        val padded = ByteArrayOutputStream(origLen + 72).apply {
            write(data)
            write(0x80)
            val reserve = (origLen % 64) + 1
            var rangeEnd = 56
            if (rangeEnd < reserve) rangeEnd += 64
            repeat(rangeEnd - reserve) { write(0) }
            val bitLen = origLen.toLong() * 8
            for (i in 7 downTo 0) write(((bitLen ushr (i * 8)) and 0xFF).toInt())
        }.toByteArray()

        var v = iv.copyOf()
        val block = ByteArray(64)
        var offset = 0
        while (offset < padded.size) {
            System.arraycopy(padded, offset, block, 0, 64)
            v = sm3Compress(v, block)
            offset += 64
        }
        val out = ByteArray(32)
        for (i in 0 until 8) {
            val word = v[i]
            out[i * 4] = (word ushr 24).toByte()
            out[i * 4 + 1] = (word ushr 16).toByte()
            out[i * 4 + 2] = (word ushr 8).toByte()
            out[i * 4 + 3] = word.toByte()
        }
        return out
    }

    private fun sm3Rotl(value: Int, k: Int): Int = Integer.rotateLeft(value, k and 31)

    private fun sm3P0(x: Int): Int = x xor sm3Rotl(x, 9) xor sm3Rotl(x, 17)

    private fun sm3P1(x: Int): Int = x xor sm3Rotl(x, 15) xor sm3Rotl(x, 23)

    private fun sm3Compress(v: IntArray, block: ByteArray): IntArray {
        val w = IntArray(68)
        for (i in 0 until 16) {
            w[i] = ((block[i * 4].toInt() and 0xFF) shl 24) or
                ((block[i * 4 + 1].toInt() and 0xFF) shl 16) or
                ((block[i * 4 + 2].toInt() and 0xFF) shl 8) or
                (block[i * 4 + 3].toInt() and 0xFF)
        }
        for (j in 16 until 68) {
            w[j] = sm3P1(w[j - 16] xor w[j - 9] xor sm3Rotl(w[j - 3], 15)) xor
                sm3Rotl(w[j - 13], 7) xor w[j - 6]
        }
        val w1 = IntArray(64) { w[it] xor w[it + 4] }

        var a = v[0]; var b = v[1]; var c = v[2]; var d = v[3]
        var e = v[4]; var f = v[5]; var g = v[6]; var h = v[7]

        for (j in 0 until 64) {
            val tj = if (j < 16) 0x79cc4519 else 0x7a879d8a
            val ss1 = sm3Rotl(
                sm3Rotl(a, 12) + e + sm3Rotl(tj, j),
                7
            )
            val ss2 = ss1 xor sm3Rotl(a, 12)
            val ff = if (j < 16) a xor b xor c else (a and b) or (a and c) or (b and c)
            val gg = if (j < 16) e xor f xor g else (e and f) or (e.inv() and g)
            val tt1 = ff + d + ss2 + w1[j]
            val tt2 = gg + h + ss1 + w[j]
            d = c
            c = sm3Rotl(b, 9)
            b = a
            a = tt1
            h = g
            g = sm3Rotl(f, 19)
            f = e
            e = sm3P0(tt2)
        }
        return intArrayOf(a xor v[0], b xor v[1], c xor v[2], d xor v[3],
            e xor v[4], f xor v[5], g xor v[6], h xor v[7])
    }

    // ---------------------------------------------------------------------
    // AES / padding / gzip
    // ---------------------------------------------------------------------

    fun pkcs7Pad(data: ByteArray, blockSize: Int = BLOCK_SIZE): ByteArray {
        val pad = blockSize - (data.size % blockSize)
        val out = data.copyOf(data.size + pad)
        for (i in data.size until out.size) out[i] = pad.toByte()
        return out
    }

    fun pkcs7UnpadLoose(data: ByteArray, blockSize: Int = BLOCK_SIZE): ByteArray {
        if (data.isEmpty()) return data
        val pad = data.last().toInt() and 0xFF
        if (pad in 1..blockSize && pad <= data.size) return data.copyOf(data.size - pad)
        return data
    }

    fun pkcs7UnpadStrict(data: ByteArray, blockSize: Int = BLOCK_SIZE): ByteArray {
        require(data.isNotEmpty()) { "pkcs7: empty input" }
        require(data.size % blockSize == 0) { "pkcs7: input not block aligned" }
        val pad = data.last().toInt() and 0xFF
        require(pad in 1..blockSize && pad <= data.size) { "pkcs7: invalid pad length $pad" }
        for (i in data.size - pad until data.size) {
            require((data[i].toInt() and 0xFF) == pad) { "pkcs7: pad bytes disagree" }
        }
        return data.copyOf(data.size - pad)
    }

    fun aesCbcEncrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        require(data.size % BLOCK_SIZE == 0) { "aes-cbc input not block aligned" }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    fun aesCbcDecrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
        require(data.size % BLOCK_SIZE == 0) { "aes-cbc input not block aligned" }
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    fun gzip(data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(data) }
        return out.toByteArray()
    }

    fun gunzipCapped(data: ByteArray, limit: Int = MAX_GUNZIP_BYTES): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPInputStream(ByteArrayInputStream(data)).use { input ->
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > limit) throw IllegalArgumentException("gzip output exceeds $limit bytes")
                out.write(buffer, 0, read)
            }
        }
        return out.toByteArray()
    }

    /**
     * 对应线上 `upstream.Decrypt`：base64 -> [iv:16][ct] -> AES-128-CBC ->
     * 宽松去填充 -> 若以 gzip 魔数开头则解压。secret_key 是 registerkey 返回的
     * 16 字节 hex。
     */
    fun decryptUpstream(encryptedB64: String, secretKeyHex: String): ByteArray {
        val raw = base64Decode(encryptedB64)
        require(raw.size >= 16) { "ciphertext too short: ${raw.size}" }
        val key = hexToBytes(secretKeyHex)
        require(key.size == 16) { "bad secret key" }
        val iv = raw.copyOfRange(0, 16)
        val ct = raw.copyOfRange(16, raw.size)
        require(ct.size % BLOCK_SIZE == 0) { "ciphertext not block-aligned: ${ct.size}" }
        val plain = pkcs7UnpadLoose(aesCbcDecrypt(ct, key, iv))
        if (plain.size >= 2 && plain[0] == 0x1F.toByte() && plain[1] == 0x8B.toByte()) {
            return gunzipCapped(plain)
        }
        return plain
    }

    /**
     * 番茄漫画图片：`[iv:12][ciphertext][tag:16]`，AES-256-GCM 无 AAD。
     * 只在内存中解密，不落盘。
     */
    fun decryptMangaImage(data: ByteArray, key: ByteArray): ByteArray {
        require(data.size >= 28) { "image too short" }
        require(key.size == 32) { "bad key length" }
        val iv = data.copyOfRange(0, 12)
        val ctAndTag = data.copyOfRange(12, data.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), javax.crypto.spec.GCMParameterSpec(128, iv))
        return cipher.doFinal(ctAndTag)
    }
}
