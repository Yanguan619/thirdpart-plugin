package com.dsh.vbz.plugin.fanqie.protocol

import java.net.URLDecoder
import java.security.MessageDigest

/**
 * 通用请求签名：x-khronos / x-ladon / x-argus（551 档）/ x-ss-stub。
 *
 * 仅复现官方客户端匿名请求的线协议字段，不携带账号、Cookie 或用户标识。
 */
object FanqieArgusSigner {
    private const val ARGUS_SIGN_KEY_HEX =
        "fc78e0a9657a0c748ce51559903ccf03510e51d3cff232d71343e88a321c5304"
    private const val ARGUS_AES_KEY_HEX = "d31e3718288a1027baab59f146a09a9c"
    private const val ARGUS_AES_IV_HEX = "ea180a0336ed352fcd24e4d50018ae54"

    private val signKey = FanqieCrypto.hexToBytes(ARGUS_SIGN_KEY_HEX)
    private val aesKey = FanqieCrypto.hexToBytes(ARGUS_AES_KEY_HEX)
    private val aesIv = FanqieCrypto.hexToBytes(ARGUS_AES_IV_HEX)

    const val DEFAULT_AID = 1967L
    const val DEFAULT_LICENSE_ID = 1_611_921_764L
    const val VERSION_NAME = "v04.04.05-ov-android"

    enum class ArgusBeanStyle { PHP55, SIG_MGR, BEAN_551 }

    data class ArgusParams(
        val queryString: String,
        val stubHex: String,
        val timestamp: Long,
        val aid: Long = DEFAULT_AID,
        val licenseId: Long = DEFAULT_LICENSE_ID,
        val deviceId: String,
        val installId: String = "",
        val style: ArgusBeanStyle = ArgusBeanStyle.BEAN_551,
        val randField: Int
    )

    data class HeaderOpts(
        val stubBody: ByteArray? = null,
        val skipLadon: Boolean = false,
        val skipArgus: Boolean = false,
        val skipStub: Boolean = false,
        val installIdField16: String = "",
        /** 参考实现仅设备注册链路（Registrar）打开旧版 x-gorgon。 */
        val includeGorgon: Boolean = false
    )

    /** 生成一组签名头（与 Rust `Manager::generate_headers` 对齐）。 */
    fun generateHeaders(
        queryString: String,
        postData: ByteArray?,
        opts: HeaderOpts = HeaderOpts(),
        timestampSec: Long = System.currentTimeMillis() / 1000,
        ladonRandom: ByteArray = FanqieCrypto.randomBytes(4),
        argusRand: Int = FanqieCrypto.randomInt()
    ): List<Pair<String, String>> {
        val aid = queryParam(queryString, "aid")?.toLongOrNull() ?: DEFAULT_AID
        val stubSource = opts.stubBody ?: postData
        var stubHex = ""
        if (!opts.skipStub && stubSource != null && stubSource.isNotEmpty()) {
            stubHex = FanqieCrypto.md5Hex(stubSource)
        }
        val headers = ArrayList<Pair<String, String>>()
        headers += "x-ss-req-ticket" to (timestampSec * 1000).toString()
        headers += "x-khronos" to timestampSec.toString()
        if (!opts.skipLadon) {
            headers += "x-ladon" to ladonEncrypt(timestampSec, DEFAULT_LICENSE_ID, aid, ladonRandom)
        }
        if (!opts.skipArgus) {
            headers += "x-argus" to argusGetSign(
                ArgusParams(
                    queryString = queryString,
                    stubHex = stubHex,
                    timestamp = timestampSec,
                    aid = aid,
                    licenseId = DEFAULT_LICENSE_ID,
                    deviceId = queryParam(queryString, "device_id").orEmpty(),
                    installId = opts.installIdField16,
                    style = ArgusBeanStyle.BEAN_551,
                    randField = argusRand
                )
            )
        }
        if (stubHex.isNotEmpty()) headers += "x-ss-stub" to stubHex
        if (opts.includeGorgon) {
            headers += "x-gorgon" to FanqieGorgonLegacy.generateXGorgon(queryString, timestampSec)
        }
        return headers
    }

    fun queryParam(queryString: String, name: String): String? {
        if (queryString.isEmpty()) return null
        for (pair in queryString.split('&')) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val rawKey = if (eq >= 0) pair.substring(0, eq) else pair
            val rawValue = if (eq >= 0) pair.substring(eq + 1) else ""
            val key = FormCodec.decode(rawKey)
            if (key == name) return FormCodec.decode(rawValue)
        }
        return null
    }

    private object FormCodec {
        fun decode(value: String): String = try {
            URLDecoder.decode(value, Charsets.UTF_8.name())
        } catch (_: Exception) {
            value
        }
    }

    // ---------------------------------------------------------------------
    // Protobuf（Argus bean；varint 按 32 位截断，与线协议一致）
    // ---------------------------------------------------------------------

    class ProtoBuf {
        private sealed interface Field {
            data class Varint(val idx: Int, val value: Long) : Field
            data class Bytes(val idx: Int, val data: ByteArray) : Field
        }

        private val fields = ArrayList<Field>()

        fun putVarint(idx: Int, value: Long): ProtoBuf {
            fields += Field.Varint(idx, value)
            return this
        }

        fun putUtf8(idx: Int, value: String): ProtoBuf {
            fields += Field.Bytes(idx, value.encodeToByteArray())
            return this
        }

        fun putBytes(idx: Int, data: ByteArray): ProtoBuf {
            fields += Field.Bytes(idx, data)
            return this
        }

        fun putProtobuf(idx: Int, nested: ProtoBuf): ProtoBuf {
            fields += Field.Bytes(idx, nested.toBuf())
            return this
        }

        fun toBuf(): ByteArray {
            val out = ArrayList<Byte>()
            for (field in fields) {
                when (field) {
                    is Field.Varint -> {
                        writeVarint32(out, (field.idx.toLong() shl 3) or 0L)
                        writeVarint32(out, field.value)
                    }
                    is Field.Bytes -> {
                        writeVarint32(out, (field.idx.toLong() shl 3) or 2L)
                        writeVarint32(out, field.data.size.toLong())
                        field.data.forEach { out += it }
                    }
                }
            }
            return out.toByteArray()
        }

        private fun writeVarint32(out: ArrayList<Byte>, raw: Long) {
            var v = raw and 0xFFFF_FFFFL
            while (v >= 128) {
                out += ((v and 0x7F) or 0x80).toByte()
                v = v ushr 7
            }
            out += (v and 0x7F).toByte()
        }
    }

    // ---------------------------------------------------------------------
    // Argon / Simon / SM3 helpers
    // ---------------------------------------------------------------------

    private fun sm3Prefix6(msg: ByteArray): ByteArray =
        FanqieCrypto.sm3(msg).copyOfRange(0, 6)

    fun argusBodyHash(stubHex: String): ByteArray {
        if (stubHex.isEmpty()) return sm3Prefix6(ByteArray(16))
        val raw = runCatching { FanqieCrypto.hexToBytes(stubHex) }.getOrDefault(ByteArray(0))
        return sm3Prefix6(raw)
    }

    fun argusQueryHash(query: String): ByteArray {
        if (query.isEmpty()) return sm3Prefix6(ByteArray(16))
        return sm3Prefix6(query.encodeToByteArray())
    }

    fun argusEncryptEncPb(data: ByteArray, length: Int): ByteArray {
        val buf = ByteArray(length)
        val n = minOf(data.size, length)
        System.arraycopy(data, 0, buf, 0, n)
        val xorKey = data.copyOfRange(0, minOf(8, data.size))
        for (i in 8 until length) {
            val src = if (i < data.size) data[i] else 0
            buf[i] = (src.toInt() xor (xorKey[i % 8].toInt() and 0xFF)).toByte()
        }
        buf.reverse()
        return buf
    }

    private fun simonKeyList(): LongArray {
        val out = LongArray(4)
        for (i in 0 until 4) {
            var v = 0L
            for (j in 0 until 8) {
                v = v or ((signKey[i * 8 + j].toLong() and 0xFF) shl (j * 8))
            }
            out[i] = v
        }
        return out
    }

    private val simonKeys: LongArray by lazy { simonKeyList() }

    private fun simonEncryptPadded(protobuf: ByteArray): ByteArray {
        val out = ByteArray(protobuf.size)
        val blocks = protobuf.size / 16
        for (i in 0 until blocks) {
            val off = i * 16
            var a = 0L
            var b = 0L
            for (j in 0 until 8) {
                a = a or ((protobuf[off + j].toLong() and 0xFF) shl (j * 8))
                b = b or ((protobuf[off + 8 + j].toLong() and 0xFF) shl (j * 8))
            }
            val ct = simonEnc(longArrayOf(a, b), simonKeys)
            for (j in 0 until 8) {
                out[off + j] = ((ct[0] ushr (j * 8)) and 0xFF).toByte()
                out[off + 8 + j] = ((ct[1] ushr (j * 8)) and 0xFF).toByte()
            }
        }
        return out
    }

    private const val SIMON_Z = 0x3DC9_4C3A_046D_678BL

    private fun simonExpandKey(key: LongArray): LongArray {
        val expanded = LongArray(72)
        for (i in 0 until 4) expanded[i] = key[i]
        for (i in 4 until 72) {
            var tmp = java.lang.Long.rotateRight(expanded[i - 1], 3)
            tmp = tmp xor expanded[i - 3]
            tmp = tmp xor java.lang.Long.rotateRight(tmp, 1)
            val notVal = expanded[i - 4].inv()
            val bitVal = (SIMON_Z ushr ((i - 4) % 62)) and 1L
            expanded[i] = notVal xor tmp xor bitVal xor 3L
        }
        return expanded
    }

    fun simonEnc(pt: LongArray, k: LongArray): LongArray {
        val key = simonExpandKey(k)
        var xi = pt[0]
        var xi1 = pt[1]
        for (roundKey in key) {
            val tmp = xi1
            val f = java.lang.Long.rotateLeft(xi1, 1) and java.lang.Long.rotateLeft(xi1, 8)
            xi1 = xi xor f xor java.lang.Long.rotateLeft(xi1, 2) xor roundKey
            xi = tmp
        }
        return longArrayOf(xi, xi1)
    }

    fun simonKeyExpansionLast(key: LongArray): LongArray {
        val expanded = simonExpandKey(key)
        return expanded.copyOfRange(68, 72)
    }

    // ---------------------------------------------------------------------
    // Argus
    // ---------------------------------------------------------------------

    private const val ARGUS_551_MAGIC8 = 0xF2
    private val ARGUS_551_MAGIC = byteArrayOf(
        0xf2.toByte(), 0xf7.toByte(), 0xfc.toByte(), 0xff.toByte(),
        0xf2.toByte(), 0xf7.toByte(), 0xfc.toByte(), 0xff.toByte()
    )
    private val ARGUS_551_TAIL9 = byteArrayOf(
        0xea.toByte(), 0xfb.toByte(), 0x2c, 0xfe.toByte(), 0x85.toByte(),
        0x68, 0x51, 0x91.toByte(), 0x54
    )

    fun argusEncrypt(bean: ProtoBuf): String {
        val protobuf = FanqieCrypto.pkcs7Pad(bean.toBuf())
        val encPb = simonEncryptPadded(protobuf)
        val bBuffer = argusEncryptEncPb(encPb, protobuf.size + 8).toMutableList()
        bBuffer += 'a'.code.toByte()
        bBuffer += 'o'.code.toByte()
        val padded = FanqieCrypto.pkcs7Pad(bBuffer.toByteArray())
        val out = FanqieCrypto.aesCbcEncrypt(padded, aesKey, aesIv)
        return FanqieCrypto.base64Encode(out)
    }

    fun argusEncrypt551(bean: ProtoBuf): String {
        val protobuf = FanqieCrypto.pkcs7Pad(bean.toBuf())
        val encPb = simonEncryptPadded(protobuf)
        val un = ByteArray(8 + encPb.size + 9)
        System.arraycopy(ARGUS_551_MAGIC, 0, un, 0, 8)
        System.arraycopy(encPb, 0, un, 8, encPb.size)
        System.arraycopy(ARGUS_551_TAIL9, 0, un, 8 + encPb.size, 9)
        val buf = ByteArray(un.size)
        System.arraycopy(ARGUS_551_MAGIC, 0, buf, 0, 8)
        for (i in 8 until un.size) {
            buf[i] = (un[i].toInt() xor (ARGUS_551_MAGIC[i % 8].toInt() and 0xFF)).toByte()
        }
        buf.reverse()
        val withAo = buf + byteArrayOf('a'.code.toByte(), 'o'.code.toByte())
        val padded = FanqieCrypto.pkcs7Pad(withAo)
        val out = FanqieCrypto.aesCbcEncrypt(padded, aesKey, aesIv)
        val raw = byteArrayOf(0xf2.toByte(), 0x81.toByte()) + out
        return FanqieCrypto.base64Encode(raw)
    }

    fun argusGetSign(p: ArgusParams): String {
        val aid = if (p.aid == 0L) DEFAULT_AID else p.aid
        val licenseId = if (p.licenseId == 0L) DEFAULT_LICENSE_ID else p.licenseId
        val randField = if (p.randField == 0) FanqieCrypto.randomInt() else p.randField

        val bean = ProtoBuf()
        bean.putVarint(1, 1_077_940_818L)
        bean.putVarint(2, 2)
        bean.putVarint(3, randField.toLong())
        bean.putUtf8(4, aid.toString())
        bean.putUtf8(5, p.deviceId)
        bean.putUtf8(6, licenseId.toString())
        bean.putUtf8(7, queryParam(p.queryString, "version_name").orEmpty())
        when (p.style) {
            ArgusBeanStyle.BEAN_551 -> {
                bean.putUtf8(8, VERSION_NAME)
                bean.putVarint(9, 134_744_640L)
                bean.putBytes(10, ByteArray(8))
                bean.putVarint(11, 0)
            }
            ArgusBeanStyle.SIG_MGR -> {
                bean.putUtf8(8, VERSION_NAME)
                bean.putVarint(9, 134_744_640L)
                bean.putUtf8(10, "")
                bean.putUtf8(11, "0")
            }
            ArgusBeanStyle.PHP55 -> {
                bean.putUtf8(8, "")
                bean.putVarint(9, 0)
                bean.putUtf8(10, "")
                bean.putUtf8(11, "")
            }
        }
        bean.putVarint(12, p.timestamp shl 1)
        bean.putBytes(13, argusBodyHash(p.stubHex))
        bean.putBytes(14, argusQueryHash(p.queryString))

        val sub15 = ProtoBuf()
            .putVarint(1, 1)
            .putVarint(2, 1)
            .putVarint(3, 1)
            .putVarint(7, 0xC792_ECCC)
        bean.putProtobuf(15, sub15)
        bean.putUtf8(16, p.installId)
        bean.putUtf8(20, "none")
        bean.putVarint(21, 738)
        val sub23 = ProtoBuf()
            .putUtf8(1, "NX551J")
            .putVarint(2, 8196)
            .putVarint(4, 0x80E0_D800L)
        bean.putProtobuf(23, sub23)
        bean.putVarint(25, 2)
        return if (p.style == ArgusBeanStyle.BEAN_551) argusEncrypt551(bean) else argusEncrypt(bean)
    }

    // ---------------------------------------------------------------------
    // Ladon
    // ---------------------------------------------------------------------

    fun ladonExpandHashTable(md5Hex: String): ByteArray {
        val ht = ByteArray(288)
        val bytes = md5Hex.encodeToByteArray()
        val prefixLen = minOf(32, bytes.size)
        System.arraycopy(bytes, 0, ht, 0, prefixLen)

        fun load(off: Int): Long {
            var v = 0L
            for (j in 0 until 8) v = v or ((ht[off + j].toLong() and 0xFF) shl (j * 8))
            return v
        }

        val temp = ArrayList<Long>()
        for (i in 0 until 4) temp += load(i * 8)
        var bufB0 = temp[0]
        var bufB8 = temp[1]
        temp.removeAt(0)
        temp.removeAt(0)
        for (i in 0 until 34) {
            val x9 = bufB0
            var x8 = bufB8
            x8 = java.lang.Long.rotateRight(x8, 8)
            x8 += x9
            x8 = x8 xor i.toLong()
            temp.add(x8)
            val rorX9 = java.lang.Long.rotateLeft(x9, 3)
            x8 = x8 xor rorX9
            for (j in 0 until 8) {
                ht[(i + 1) * 8 + j] = ((x8 ushr (j * 8)) and 0xFF).toByte()
            }
            bufB0 = x8
            bufB8 = temp[0]
            temp.removeAt(0)
        }
        return ht
    }

    fun ladonEncryptBlock(ht: ByteArray, block: ByteArray, off: Int = 0): ByteArray {
        var data0 = 0L
        var data1 = 0L
        for (i in 0 until 8) {
            data0 = data0 or ((block[off + i].toLong() and 0xFF) shl (i * 8))
            data1 = data1 or ((block[off + 8 + i].toLong() and 0xFF) shl (i * 8))
        }
        for (i in 0 until 34) {
            var hash = 0L
            for (j in 0 until 8) hash = hash or ((ht[i * 8 + j].toLong() and 0xFF) shl (j * 8))
            val rotated = java.lang.Long.rotateRight(data1, 8)
            val sum = data0 + rotated
            data1 = hash xor sum
            val rotated0 = java.lang.Long.rotateLeft(data0, 3)
            data0 = data1 xor rotated0
        }
        val out = ByteArray(16)
        for (i in 0 until 8) {
            out[i] = ((data0 ushr (i * 8)) and 0xFF).toByte()
            out[8 + i] = ((data1 ushr (i * 8)) and 0xFF).toByte()
        }
        return out
    }

    fun ladonEncryptRaw(md5Hex: String, data: ByteArray): ByteArray {
        val ht = ladonExpandHashTable(md5Hex)
        val size = data.size
        val newSize = size + (16 - size % 16)
        val padVal = (newSize - size).toByte()
        val input = ByteArray(newSize) { padVal }
        System.arraycopy(data, 0, input, 0, size)
        val out = ByteArray(newSize)
        for (i in 0 until newSize / 16) {
            val block = ladonEncryptBlock(ht, input, i * 16)
            System.arraycopy(block, 0, out, i * 16, 16)
        }
        return out
    }

    fun ladonEncrypt(khronos: Long, lcId: Long, aid: Long, randomBytes: ByteArray): String {
        val data = "$khronos-$lcId-$aid".encodeToByteArray()
        val keygen = randomBytes + aid.toString().encodeToByteArray()
        val md5Hex = FanqieCrypto.md5Hex(keygen)
        val encrypted = ladonEncryptRaw(md5Hex, data)
        return FanqieCrypto.base64Encode(randomBytes + encrypted)
    }
}
