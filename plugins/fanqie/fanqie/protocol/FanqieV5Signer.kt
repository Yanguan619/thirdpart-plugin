package com.dsh.vbz.plugin.fanqie.protocol

import java.util.concurrent.ThreadLocalRandom

/**
 * V5 播放取流签名入口。
 *
 * `signPlaybackV5` 用于 `/novel/player/multi_video_model/player/v1`；
 * `signPlaybackV5Get` 用于同族 GET 门；`signAnonymousPlaybackV5` 用于匿名增强门。
 */
object FanqieV5Signer {
    private const val APP_ID = 8662L
    private const val VERSION_CODE = "74332"
    private const val VERSION_NAME = "7.4.3.32"
    private const val CHANNEL = "vivo_8662_64"
    private const val DEVICE_TYPE = "PGT-AN10"
    private const val OS_VERSION = "12"
    private const val DEVICE_BRAND = "HONOR"
    private const val OS_API = "31"
    private const val RESOLUTION = "1312*2848"
    private const val DPI = "480"
    private const val ANONYMOUS_RESOLUTION = "1920*1080"
    private const val ANONYMOUS_DPI = "280"
    private const val ANONYMOUS_ROM_VERSION = "V417IR+release-keys"
    private const val USER_AGENT =
        "com.phoenix.read/73932 (Linux; U; Android 12; zh_CN_#Hans; PGT-AN10; Build/V417IR;tt-ok/3.12.13.20)"

    data class V5Identity(
        val deviceId: String,
        val installId: String,
        val cdid: String
    )

    data class AnonymousV5Identity(
        val deviceId: String,
        val installId: String,
        val cdid: String,
        val egdi: String = ""
    )

    data class V5Request(
        val url: String,
        val headers: List<Pair<String, String>>
    )

    private object StateHolder {
        val state: V5ProcessState by lazy {
            V5ProcessState(
                nonce = FanqieCrypto.base64UrlNoPadEncode(FanqieCrypto.randomBytes(18)),
                startedMs = System.currentTimeMillis()
            )
        }
    }

    private fun entropy(): V5Entropy {
        val random = ThreadLocalRandom.current()
        return V5Entropy(
            helios = random.nextInt(),
            medusaNonce = random.nextInt(),
            packed = random.nextInt(),
            message = random.nextInt()
        )
    }

    private fun anonymousEntropy(): V5AnonymousEntropy {
        val random = ThreadLocalRandom.current()
        return V5AnonymousEntropy(
            gorgon = random.nextInt(0, 1 shl 16),
            helios = random.nextInt(),
            envLaunch = random.nextLong(0, 21) + 100,
            envPid = random.nextLong(0, 2000) + 10001,
            message = random.nextInt(),
            medusaNonce = random.nextInt(),
            packed = random.nextInt()
        )
    }

    fun anonymousPlaybackQuery(identity: AnonymousV5Identity, ticket: Long): String {
        val pairs = arrayOf(
            "device_platform" to "android",
            "os" to "android",
            "ssmix" to "a",
            "_rticket" to ticket.toString(),
            "cdid" to identity.cdid,
            "channel" to CHANNEL,
            "aid" to "8662",
            "app_name" to "novelread",
            "version_code" to VERSION_CODE,
            "version_name" to VERSION_NAME,
            "manifest_version_code" to VERSION_CODE,
            "update_version_code" to VERSION_CODE,
            "resolution" to ANONYMOUS_RESOLUTION,
            "dpi" to ANONYMOUS_DPI,
            "device_type" to DEVICE_TYPE,
            "device_brand" to DEVICE_BRAND,
            "language" to "zh",
            "os_api" to OS_API,
            "os_version" to OS_VERSION,
            "ac" to "wifi",
            "host_abi" to "arm64-v8a",
            "dragon_device_type" to "phone",
            "pv_player" to VERSION_CODE,
            "compliance_status" to "0",
            "need_personal_recommend" to "1",
            "player_so_load" to "1",
            "is_android_pad_screen" to "0",
            "rom_version" to ANONYMOUS_ROM_VERSION,
            "iid" to identity.installId,
            "device_id" to identity.deviceId
        )
        val query = StringBuilder()
        for ((key, value) in pairs) pushQueryPair(query, key, value)
        if (identity.egdi.isNotEmpty()) pushQueryPair(query, "klink_egdi", identity.egdi)
        return query.toString()
    }

    fun playbackQuery(
        identity: V5Identity,
        ticket: Long,
        appId: String,
        extra: List<Pair<String, String>>
    ): String {
        val pairs = arrayOf(
            "aid" to appId,
            "app_name" to "novelread",
            "version_code" to VERSION_CODE,
            "version_name" to VERSION_NAME,
            "channel" to CHANNEL,
            "device_platform" to "android",
            "device_type" to DEVICE_TYPE,
            "os_version" to OS_VERSION,
            "update_version_code" to VERSION_CODE,
            "iid" to identity.installId,
            "cdid" to identity.cdid,
            "device_id" to identity.deviceId,
            "ac" to "wifi",
            "os" to "android",
            "ssmix" to "a",
            "device_brand" to DEVICE_BRAND,
            "language" to "zh",
            "os_api" to OS_API,
            "manifest_version_code" to VERSION_CODE,
            "resolution" to RESOLUTION,
            "dpi" to DPI,
            "host_abi" to "arm64-v8a",
            "dragon_device_type" to "phone",
            "pv_player" to VERSION_CODE,
            "compliance_status" to "0",
            "need_personal_recommend" to "1",
            "player_so_load" to "1",
            "is_android_pad_screen" to "0"
        )
        val query = StringBuilder()
        for ((key, value) in pairs) pushQueryPair(query, key, value)
        for ((key, value) in extra) pushQueryPair(query, key, value)
        query.append("&_rticket=").append(ticket)
        return query.toString()
    }

    private fun pushQueryPair(query: StringBuilder, key: String, value: String) {
        if (query.isNotEmpty()) query.append('&')
        query.append(encodeComponent(key)).append('=').append(encodeComponent(value))
    }

    private fun encodeComponent(value: String): String {
        val out = StringBuilder(value.length)
        for (byte in value.encodeToByteArray()) {
            val c = byte.toInt() and 0xFF
            if (c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code ||
                c == '-'.code || c == '_'.code || c == '.'.code || c == '*'.code || c == '~'.code
            ) {
                out.append(c.toChar())
            } else {
                out.append('%')
                out.append("0123456789ABCDEF"[c ushr 4])
                out.append("0123456789ABCDEF"[c and 15])
            }
        }
        return out.toString()
    }

    fun signAnonymousPlaybackV5(
        base: String,
        compressedBody: ByteArray,
        identity: AnonymousV5Identity,
        nowMs: Long = System.currentTimeMillis()
    ): V5Request {
        require(base.isNotEmpty()) { "anonymous V5 playback base URL is empty" }
        require('?' !in base && '#' !in base) {
            "anonymous V5 playback base URL must not contain a query or fragment"
        }
        require(identity.deviceId.isNotEmpty() && identity.installId.isNotEmpty() && identity.cdid.isNotEmpty()) {
            "anonymous V5 playback identity is incomplete"
        }
        val ts = (nowMs / 1000).toInt()
        val bodyMd5 = FanqieCrypto.md5(compressedBody)
        val state = StateHolder.state
        for (offset in 0 until 1024L) {
            val ticket = nowMs + offset
            val query = anonymousPlaybackQuery(identity, ticket)
            val queryHash = FanqieCrypto.sm3(query.encodeToByteArray())
            if (FanqieV5Primitives.branchIv(queryHash, bodyMd5, ts) and 15 != 12) continue
            val entropy = anonymousEntropy()
            val medusa = FanqieV5Medusa.buildAnonymousMedusa(
                queryHash, bodyMd5, ts, nowMs, identity, state, entropy
            )
            val headers = listOf(
                "x-khronos" to ts.toString(),
                "x-gorgon" to FanqieV5Gorgon.generateV5Gorgon(query, compressedBody, ts, entropy.gorgon),
                "x-argus" to FanqieCrypto.base64Encode(FanqieV5Primitives.le32(ts)),
                "x-ladon" to FanqieCrypto.base64Encode(be32(ts)),
                "x-helios" to fanqieHelios(ts, entropy.helios),
                "x-medusa" to medusa,
                "x-xs-from-web" to "0",
                "x-ss-stub" to FanqieCrypto.bytesToHex(bodyMd5, upper = true),
                "Content-Type" to "application/json; charset=utf-8",
                "Content-Encoding" to "gzip",
                "User-Agent" to USER_AGENT,
                "Accept" to "application/json"
            )
            return V5Request("$base?$query", headers)
        }
        error("anonymous V5 playback signing could not find the branch-12 ticket")
    }

    fun signPlaybackV5(
        base: String,
        compressedBody: ByteArray,
        identity: V5Identity,
        nowMs: Long = System.currentTimeMillis()
    ): V5Request = signV5Request(base, emptyList(), compressedBody, identity, nowMs)

    fun signPlaybackV5Get(
        base: String,
        extra: List<Pair<String, String>>,
        identity: V5Identity,
        nowMs: Long = System.currentTimeMillis()
    ): V5Request = signV5Request(base, extra, null, identity, nowMs)

    private fun signV5Request(
        base: String,
        extra: List<Pair<String, String>>,
        body: ByteArray?,
        identity: V5Identity,
        nowMs: Long
    ): V5Request {
        require(base.isNotEmpty()) { "V5 playback base URL is empty" }
        require('?' !in base && '#' !in base) {
            "V5 playback base URL must not contain a query or fragment"
        }
        require(identity.deviceId.isNotEmpty() && identity.installId.isNotEmpty() && identity.cdid.isNotEmpty()) {
            "V5 playback identity is incomplete"
        }
        val ts = (nowMs / 1000).toInt()
        val bodyMd5 = FanqieCrypto.md5(body ?: ByteArray(0))
        val state = StateHolder.state
        val appId = APP_ID.toString()
        for (offset in 0 until 1024L) {
            val ticket = nowMs + offset
            val query = playbackQuery(identity, ticket, appId, extra)
            val queryHash = FanqieCrypto.sm3(query.encodeToByteArray())
            if (FanqieV5Primitives.branchIv(queryHash, bodyMd5, ts) and 15 != 12) continue
            val entropy = entropy()
            val medusa = FanqieV5Medusa.buildMedusa(queryHash, bodyMd5, ts, identity, state, entropy)
            val headers = ArrayList<Pair<String, String>>()
            headers += "x-khronos" to ts.toString()
            headers += "x-helios" to fanqieHelios(ts, entropy.helios)
            headers += "x-medusa" to medusa
            headers += "User-Agent" to USER_AGENT
            headers += "Accept" to "application/json"
            if (body != null) {
                headers += "Content-Type" to "application/json; charset=utf-8"
                headers += "Content-Encoding" to "gzip"
                headers += "x-ss-stub" to FanqieCrypto.bytesToHex(bodyMd5, upper = true)
            }
            return V5Request("$base?$query", headers)
        }
        error("V5 playback signing could not find the branch-12 ticket")
    }

    private fun be32(value: Int): ByteArray =
        byteArrayOf((value ushr 24).toByte(), (value ushr 16).toByte(), (value ushr 8).toByte(), value.toByte())
}
