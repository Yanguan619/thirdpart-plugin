package com.dsh.vbz.plugin.bilibilimanga

import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * H5 签名接口返回的 `bytesData`：JSON 经 AES-192-CBC 加密。
 *
 * 密钥来自匿名 buvid3 与请求的 id 字段（`comic_id`、`ep_id` 或 `urls`），IV 为密钥前 16 字节。
 */
object BytesData {
    fun decrypt(data: ByteArray, buvid3: String, idField: String): String {
        val key = key(buvid3, idField)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(key.copyOf(16)))
        return cipher.doFinal(data).decodeToString()
    }

    internal fun key(buvid3: String, idField: String): ByteArray {
        val buvid = buvid3.encodeToByteArray().filterIndexed { i, _ -> i % 2 == 0 }.take(18).toByteArray()
        val id = idField.encodeToByteArray().takeLast(3).toByteArray()
        val key = buvid + "web".encodeToByteArray() + id
        return key + ByteArray(24 - key.size) { '='.code.toByte() }
    }
}
