package com.dsh.vbz.plugin.fanqie.protocol

import java.io.ByteArrayOutputStream

internal data class V5ProcessState(val nonce: String, val startedMs: Long)

internal data class V5Entropy(
    val helios: Int,
    val medusaNonce: Int,
    val packed: Int,
    val message: Int
)

internal data class V5AnonymousEntropy(
    val gorgon: Int,
    val helios: Int,
    val envLaunch: Long,
    val envPid: Long,
    val message: Int,
    val medusaNonce: Int,
    val packed: Int
)

/** V5 x-medusa 信封（旧播放门与匿名增强门各一套字段布局）。 */
internal object FanqieV5Medusa {
    private const val OS_VERSION = "12"
    private const val DEVICE_TYPE = "PGT-AN10"
    private const val DEVICE_BRAND = "HONOR"
    private const val VERSION_NAME = "7.4.3.32"
    private const val CHANNEL = "vivo_8662_64"
    private const val LICENSE = 646_637_794L
    private const val APP_ID = 8662L
    private const val VERSION_MINOR = "v04.10.03.04-bugfix"
    private const val VERSION_PLAYER = "v04.10.03-ml-android"
    private const val DETECT_JSON =
        "{\"cmr\":16777216,\"cmr2\":16777216,\"un_h\":11,\"vpn\":0,\"kd\":0,\"dyn\":\"\",\"do\":1,\"tk\":true}"

    private val MAGIC = byteArrayOf(
        0x2d, 0x4b, 0x4f, 0xca.toByte(), 0x49, 0x75, 0x0d, 0x43,
        0x3f, 0xb5.toByte(), 0xae.toByte(), 0x2c, 0x22, 0x6d, 0xcc.toByte(), 0x56
    )

    private fun commonEnvelope(
        message: ByteArray,
        flags: ByteArray,
        queryHash: ByteArray,
        f13: ByteArray,
        ts: Int,
        medusaNonce: Int,
        packed: Int
    ): String {
        val seedInput = FanqieV5Primitives.signKey +
            FanqieV5Primitives.le32(medusaNonce) +
            FanqieV5Primitives.signKey
        val seedHash = FanqieCrypto.sm3(seedInput)
        val high = (medusaNonce ushr 16) and 0xFF
        val seedWord = ((high shl 11) or (medusaNonce ushr 24)) xor (high ushr 5) xor high
        val seed = FanqieV5Primitives.le32(seedWord.inv())

        val transformed = (flags + FanqieV5Primitives.xmxor(message, seedHash))
            .reversedArray()
        for (index in transformed.indices) {
            transformed[index] = (transformed[index].toInt() xor (seed[3 - (index and 3)].toInt() and 0xFF)).toByte()
        }
        val check = 0x1800_0001 or
            ((((queryHash[0].toInt() and 0xFF) and 63) shl 14)) or
            ((((f13[0].toInt() and 0xFF) and 63) shl 8))
        val packedBytes = ByteArrayOutputStream().apply {
            write(0xca)
            write(FanqieV5Primitives.le32(packed))
            write(FanqieV5Primitives.le32(check))
            write(transformed)
            write((medusaNonce ushr 16) and 0xFF)
            write((medusaNonce ushr 24) and 0xFF)
        }.toByteArray()
        val key = FanqieCrypto.md5(FanqieV5Primitives.signKey.copyOfRange(0, 16))
        val iv = FanqieCrypto.md5(FanqieV5Primitives.signKey.copyOfRange(16, 32))
        val encrypted = AesV5(key, ts).encrypt(packedBytes, iv)
        val timestamp = FanqieV5Primitives.le32(ts)
        val head = FanqieV5Primitives.le32(5) + MAGIC
        val prefix = ByteArray(head.size) { index ->
            (head[index].toInt() xor (timestamp[index and 3].toInt() and 0xFF)).toByte()
        }
        val envelope = prefix + byteArrayOf(
            medusaNonce.toByte(),
            (medusaNonce ushr 8).toByte(),
            0,
            1
        )
        return FanqieCrypto.base64Encode(envelope + encrypted)
    }

    fun buildMedusa(
        queryHash: ByteArray,
        bodyMd5: ByteArray,
        ts: Int,
        identity: FanqieV5Signer.V5Identity,
        state: V5ProcessState,
        entropy: V5Entropy
    ): String {
        val appId = APP_ID.toString()
        val license = LICENSE.toString()
        val f13 = FanqieV5Primitives.hashF13V5(queryHash, bodyMd5, ts)
        val flags = ByteArray(8)
        val device = FanqieV5Primitives.proto(
            listOf(
                FanqieV5Primitives.sint(1, 1),
                FanqieV5Primitives.sint(2, 2),
                FanqieV5Primitives.text(3, appId),
                FanqieV5Primitives.text(4, identity.deviceId),
                FanqieV5Primitives.text(5, state.nonce),
                FanqieV5Primitives.text(6, "!noperm!"),
                FanqieV5Primitives.text(12, "Asia/Shanghai,8"),
                FanqieV5Primitives.text(13, "zh_CN"),
                FanqieV5Primitives.text(22, OS_VERSION),
                FanqieV5Primitives.sint(25, state.startedMs),
                FanqieV5Primitives.text(30, DEVICE_TYPE),
                FanqieV5Primitives.text(31, "HONOR"),
                FanqieV5Primitives.text(32, DEVICE_TYPE),
                FanqieV5Primitives.text(34, "HONOR")
            )
        )
        val environment = FanqieV5Primitives.proto(
            listOf(
                FanqieV5Primitives.text(6, VERSION_MINOR),
                FanqieV5Primitives.text(8, CHANNEL),
                FanqieV5Primitives.bytes(12, device),
                FanqieV5Primitives.text(14, VERSION_NAME)
            )
        )
        val nested15 = FanqieV5Primitives.proto(
            listOf(
                FanqieV5Primitives.sint(1, 1),
                FanqieV5Primitives.sint(2, 1),
                FanqieV5Primitives.sint(3, 1),
                FanqieV5Primitives.sint(5, 1)
            )
        )
        val message = FanqieV5Primitives.proto(
            listOf(
                FanqieV5Primitives.bytes(1, MAGIC),
                FanqieV5Primitives.sint(2, 5),
                FanqieV5Primitives.sint(3, entropy.message.toLong() and 0xFFFF_FFFFL),
                FanqieV5Primitives.text(4, appId),
                FanqieV5Primitives.text(5, identity.deviceId),
                FanqieV5Primitives.text(6, license),
                FanqieV5Primitives.text(7, VERSION_NAME),
                FanqieV5Primitives.text(8, VERSION_PLAYER),
                FanqieV5Primitives.sint(9, 0x040a_0300L),
                FanqieV5Primitives.bytes(10, flags),
                FanqieV5Primitives.sint(12, ts.toLong() and 0xFFFF_FFFFL),
                FanqieV5Primitives.bytes(13, f13),
                FanqieV5Primitives.bytes(14, queryHash.copyOfRange(0, 6)),
                FanqieV5Primitives.bytes(15, nested15),
                FanqieV5Primitives.sint(17, ts.toLong() and 0xFFFF_FFFFL),
                FanqieV5Primitives.text(20, "none"),
                FanqieV5Primitives.sint(21, 377),
                FanqieV5Primitives.bytes(23, environment),
                FanqieV5Primitives.text(24, DETECT_JSON)
            )
        )
        return commonEnvelope(message, flags, queryHash, f13, ts, entropy.medusaNonce, entropy.packed)
    }

    private fun anonymousToken(nonce: String): String {
        if (nonce.length == 25 && nonce.startsWith("A")) return nonce
        if (nonce.length >= 24) return "A" + nonce.substring(0, 24)
        return "A" + nonce + "A".repeat(24 - nonce.length)
    }

    fun buildAnonymousMedusa(
        queryHash: ByteArray,
        bodyMd5: ByteArray,
        ts: Int,
        nowMs: Long,
        identity: FanqieV5Signer.AnonymousV5Identity,
        state: V5ProcessState,
        entropy: V5AnonymousEntropy
    ): String {
        val appId = APP_ID.toString()
        val license = LICENSE.toString()
        val f13 = FanqieV5Primitives.hashF13V5(queryHash, bodyMd5, ts)
        val secToken = anonymousToken(state.nonce)
        val flags = byteArrayOf(0x44, 0x80.toByte(), 0, 0, 0, 0, 0, 0)
        val device = FanqieV5Primitives.proto(
            listOf(
                FanqieV5Primitives.sint(1, 1),
                FanqieV5Primitives.sint(2, 2),
                FanqieV5Primitives.text(3, appId),
                FanqieV5Primitives.text(4, identity.deviceId),
                FanqieV5Primitives.text(5, secToken),
                FanqieV5Primitives.text(6, "!noperm!"),
                FanqieV5Primitives.sint(7, -888888),
                FanqieV5Primitives.sint(8, -888888),
                FanqieV5Primitives.sint(9, 3),
                FanqieV5Primitives.sint(10, -888888),
                FanqieV5Primitives.text(11, "!notset!"),
                FanqieV5Primitives.text(12, "Asia/Shanghai,8"),
                FanqieV5Primitives.text(13, "zh_CN"),
                FanqieV5Primitives.sint(14, 4),
                FanqieV5Primitives.f32(16, 0f),
                FanqieV5Primitives.f32(17, 0f),
                FanqieV5Primitives.f32(18, 0f),
                FanqieV5Primitives.f32(19, 0f),
                FanqieV5Primitives.f32(20, 0f),
                FanqieV5Primitives.f32(21, 0f),
                FanqieV5Primitives.text(22, OS_VERSION),
                FanqieV5Primitives.sint(23, 41),
                FanqieV5Primitives.sint(24, 36),
                FanqieV5Primitives.sint(25, state.startedMs),
                FanqieV5Primitives.sint(26, state.startedMs),
                FanqieV5Primitives.sint(27, state.startedMs),
                FanqieV5Primitives.sint(28, nowMs),
                FanqieV5Primitives.sint(29, -1),
                FanqieV5Primitives.text(30, DEVICE_TYPE),
                FanqieV5Primitives.text(31, DEVICE_BRAND),
                FanqieV5Primitives.text(32, DEVICE_TYPE),
                FanqieV5Primitives.text(33, DEVICE_TYPE),
                FanqieV5Primitives.text(34, DEVICE_BRAND),
                FanqieV5Primitives.text(35, DEVICE_BRAND),
                FanqieV5Primitives.text(36, DEVICE_BRAND),
                FanqieV5Primitives.sint(38, 31)
            )
        )
        val env13 = FanqieV5Primitives.proto(
            listOf(
                FanqieV5Primitives.sint(1, ts.toLong() and 0xFFFF_FFFFL),
                FanqieV5Primitives.sint(2, -2),
                FanqieV5Primitives.sint(4, 200)
            )
        )
        val environment = FanqieV5Primitives.proto(
            listOf(
                FanqieV5Primitives.sint(1, entropy.envLaunch),
                FanqieV5Primitives.sint(2, 247_235_599),
                FanqieV5Primitives.sint(3, 247_235_596),
                FanqieV5Primitives.sint(5, 7),
                FanqieV5Primitives.text(6, VERSION_MINOR),
                FanqieV5Primitives.sint(7, entropy.envPid),
                FanqieV5Primitives.text(8, CHANNEL),
                FanqieV5Primitives.bytes(12, device),
                FanqieV5Primitives.bytes(13, env13),
                FanqieV5Primitives.text(14, VERSION_NAME)
            )
        )
        val nested = FanqieV5Primitives.proto(
            listOf(
                FanqieV5Primitives.sint(1, 305),
                FanqieV5Primitives.sint(2, 4),
                FanqieV5Primitives.sint(3, 694_367),
                FanqieV5Primitives.sint(5, 1_621_072_674)
            )
        )
        val message = FanqieV5Primitives.proto(
            listOf(
                FanqieV5Primitives.bytes(1, MAGIC),
                FanqieV5Primitives.sint(2, 5),
                FanqieV5Primitives.sint(3, entropy.message.toLong() and 0xFFFF_FFFFL),
                FanqieV5Primitives.text(4, appId),
                FanqieV5Primitives.text(5, identity.deviceId),
                FanqieV5Primitives.text(6, license),
                FanqieV5Primitives.text(7, VERSION_NAME),
                FanqieV5Primitives.text(8, VERSION_PLAYER),
                FanqieV5Primitives.sint(9, 0x040a_0300L),
                FanqieV5Primitives.bytes(10, flags),
                FanqieV5Primitives.sint(12, ts.toLong() and 0xFFFF_FFFFL),
                FanqieV5Primitives.bytes(13, f13),
                FanqieV5Primitives.bytes(14, queryHash.copyOfRange(0, 6)),
                FanqieV5Primitives.bytes(15, nested),
                FanqieV5Primitives.text(16, secToken),
                FanqieV5Primitives.sint(17, ts.toLong() and 0xFFFF_FFFFL),
                FanqieV5Primitives.text(20, "none"),
                FanqieV5Primitives.sint(21, 312),
                FanqieV5Primitives.bytes(23, environment),
                FanqieV5Primitives.text(24, DETECT_JSON)
            )
        )
        return commonEnvelope(message, flags, queryHash, f13, ts, entropy.medusaNonce, entropy.packed)
    }
}
