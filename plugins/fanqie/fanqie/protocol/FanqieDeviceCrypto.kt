package com.dsh.vbz.plugin.fanqie.protocol

/**
 * 番茄官方客户端匿名设备注册的密码学封装。
 *
 * 仅实现线协议：TTEncrypt 请求/响应、registerkey 密文与设备 ID 变换。
 * 不持久化密钥或设备身份，调用方只在内存中保存/使用注册结果。
 */
object FanqieDeviceCrypto {
    private const val TT_FIXED_STRING_B64 =
        "TdTC5rgxYgkOUrPHpnM7pByyRiuCmrWKGWs521cXdST0m69/COjWjSanLjfBqVovHwWlGJKu8pSXMrYqOKrdWA=="
    private val TT_MAGIC = byteArrayOf(0x74, 0x63, 0x05, 0x10, 0x00, 0x00)
    private const val REGISTER_KEY_MASTER_HEX = "ac25c67ddd8f38c1b37a2348828e222e"
    private const val REGISTER_KEY_REQ_KEY_B64 = "rCXGfd2POMGzeiNIgo4iLg=="
    private const val MAX_RESPONSE_GUNZIP = 4 * 1024 * 1024
    private const val MIN_RESPONSE_LEN = 38 + 64 + 16

    private val fixedString: ByteArray by lazy { FanqieCrypto.base64Decode(TT_FIXED_STRING_B64) }

    private fun derive(seed: ByteArray): Pair<ByteArray, ByteArray> {
        val inner = FanqieCrypto.sha512(seed)
        val outer = java.security.MessageDigest.getInstance("SHA-512").apply {
            update(inner)
            update(fixedString)
        }.digest()
        return outer.copyOfRange(0, 16) to outer.copyOfRange(16, 32)
    }

    /** 输出 `magic || random32 || AES-128-CBC(PKCS7(SHA512(data) || data))`。 */
    fun ttEncrypt(data: ByteArray, randomBytes32: ByteArray? = null): ByteArray {
        val random = randomBytes32 ?: FanqieCrypto.randomBytes(32)
        require(random.size == 32) { "ttEncrypt random must be 32 bytes" }
        val (key, iv) = derive(random)
        val hashed = FanqieCrypto.sha512(data) + data
        val encrypted = FanqieCrypto.aesCbcEncrypt(FanqieCrypto.pkcs7Pad(hashed), key, iv)
        return TT_MAGIC + random + encrypted
    }

    /** 统一 gzip 前 10 字节头，供 TTEncrypt V5 对压缩后的包体签名。 */
    fun normalizeTtEncryptGzipHeader(data: ByteArray): ByteArray {
        require(data.size >= 10 && data[0] == 0x1F.toByte() && data[1] == 0x8B.toByte()) {
            "TTEncrypt gzip body is invalid"
        }
        val out = data.copyOf()
        out[0] = 0x1F
        out[1] = 0x8B.toByte()
        out[2] = 8
        for (i in 3 until 10) out[i] = 0
        return out
    }

    /** 解密 TTEncrypt V5 响应并校验内层 SHA-512，再解压 gzip。 */
    fun ttDecryptResponse(data: ByteArray): ByteArray {
        require(
            data.size >= MIN_RESPONSE_LEN &&
                TT_MAGIC.indices.all { data[it] == TT_MAGIC[it] } &&
                (data.size - 38) % FanqieCrypto.BLOCK_SIZE == 0
        ) { "TTEncrypt response envelope is invalid" }
        val seed = data.copyOfRange(6, 38)
        val (key, iv) = derive(seed)
        val plain = FanqieCrypto.pkcs7UnpadStrict(
            FanqieCrypto.aesCbcDecrypt(data.copyOfRange(38, data.size), key, iv)
        )
        require(plain.size >= 64) { "TTEncrypt response payload is invalid" }
        val expected = FanqieCrypto.sha512(plain.copyOfRange(64, plain.size))
        require(expected.contentEquals(plain.copyOfRange(0, 64))) {
            "TTEncrypt response checksum mismatch"
        }
        return FanqieCrypto.gunzipCapped(plain.copyOfRange(64, plain.size), MAX_RESPONSE_GUNZIP)
    }

    /** registerkey 响应 `data.key`：base64(iv || AES-128-CBC(PKCS7(secret))) → 16 字节密钥。 */
    fun decryptRegisterKey(encryptedKeyB64: String): ByteArray {
        val data = FanqieCrypto.base64Decode(encryptedKeyB64)
        require(data.size >= 16) { "registerkey data too short: ${data.size}" }
        val iv = data.copyOfRange(0, 16)
        val ct = data.copyOfRange(16, data.size)
        require(ct.isNotEmpty()) { "registerkey ciphertext empty" }
        require(ct.size % FanqieCrypto.BLOCK_SIZE == 0) {
            "registerkey ciphertext not block-aligned"
        }
        val key = FanqieCrypto.hexToBytes(REGISTER_KEY_MASTER_HEX)
        val plain = FanqieCrypto.aesCbcDecrypt(ct, key, iv)
        return FanqieCrypto.pkcs7UnpadStrict(plain)
    }

    /** `base64(iv || AES-128-CBC(PKCS7(hex2bin(reverseHex(deviceId)))))`。 */
    fun encryptRegisterKeyRequest(deviceId: String, iv: ByteArray? = null): String {
        val key = FanqieCrypto.base64Decode(REGISTER_KEY_REQ_KEY_B64)
        require(key.size == 16) { "registerkey req key len ${key.size}" }
        val useIv = iv ?: FanqieCrypto.randomBytes(16)
        require(useIv.size == 16) { "registerkey iv must be 16 bytes" }
        val raw = FanqieCrypto.hexToBytes(reverseHex(deviceId))
        val encrypted = FanqieCrypto.aesCbcEncrypt(FanqieCrypto.pkcs7Pad(raw), key, useIv)
        return FanqieCrypto.base64Encode(useIv + encrypted)
    }

    /** 十进制设备 ID 左补零到 32 个十六进制字符后，按字节对反转。 */
    fun reverseHex(deviceId: String): String {
        val value = deviceId.toULongOrNull() ?: error("device_id is not numeric: $deviceId")
        val hex = value.toString(16).padStart(32, '0')
        val out = StringBuilder(32)
        var i = hex.length
        while (i >= 2) {
            out.append(hex[i - 2])
            out.append(hex[i - 1])
            i -= 2
        }
        return out.toString()
    }
}
