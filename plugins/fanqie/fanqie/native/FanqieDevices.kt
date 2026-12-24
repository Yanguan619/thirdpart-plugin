package com.dsh.vbz.plugin.fanqie.native

import com.dsh.vbz.plugin.fanqie.protocol.FanqieArgusSigner
import com.dsh.vbz.plugin.fanqie.protocol.FanqieCrypto
import com.dsh.vbz.plugin.fanqie.protocol.FanqieDeviceCrypto
import com.dsh.vbz.plugin.fanqie.protocol.FanqieV5Gorgon
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicReference

/** 通用匿名设备身份（仅在内存中保存，不落盘）。 */
data class FanqieNativeDevice(
    val deviceId: String,
    val installId: String,
    val secretKey: String,
    val cdid: String,
    val openudid: String
)

/** 匿名播放身份（与通用设备池分离，只在内存中保存，TTL 2 小时）。 */
data class FanqiePlaybackDevice(
    val deviceId: String,
    val installId: String,
    val cdid: String,
    val openudid: String,
    val clientudid: String,
    val egdi: String = ""
)

private val json = Json { ignoreUnknownKeys = true; isLenient = true }

internal fun parseIntOrZero(value: JsonElement?): Int =
    (value as? JsonPrimitive)?.let { it.intOrNull ?: it.contentOrNull?.toIntOrNull() } ?: 0

internal fun parseLongOrZero(value: JsonElement?): Long =
    (value as? JsonPrimitive)?.let {
        it.contentOrNull?.toLongOrNull()
    } ?: 0L

internal fun pickString(obj: JsonObject, vararg keys: String): String {
    for (key in keys) {
        val element = obj[key] ?: continue
        when (element) {
            is JsonPrimitive -> {
                val text = element.contentOrNull?.trim().orEmpty()
                if (text.isNotEmpty()) return text
            }
            is JsonObject -> {
                val text = pickString(element, "text", "title", "name")
                if (text.isNotEmpty()) return text
            }
            else -> Unit
        }
    }
    return ""
}

internal fun parseResponseJson(response: FanqieNativeResponse): JsonElement {
    val raw = if (response.body.size >= 6 &&
        response.body[0] == 0x74.toByte() && response.body[1] == 0x63.toByte() &&
        response.body[2] == 0x05.toByte() && response.body[3] == 0x10.toByte()
    ) {
        FanqieDeviceCrypto.ttDecryptResponse(response.body)
    } else {
        response.body
    }
    return json.parseToJsonElement(raw.toString(Charsets.UTF_8))
}

/** 通用匿名设备注册：device_register -> app_alert_check -> privilege -> registerkey。 */
class FanqieDeviceRegistrar(
    private val transport: FanqieNativeTransport,
    private val alertSettleMillis: Long = 0L,
    private val registerKeyRetryDelayMillis: Long = 1_000L,
    private val nowMillis: () -> Long = { System.currentTimeMillis() }
) {
    suspend fun register(): FanqieNativeDevice {
        val openudid = FanqieCrypto.randomHexLower(16)
        val cdid = FanqieCrypto.randomUuidV4()
        val clientUdid = FanqieCrypto.randomUuidV4()
        val uuid = FanqieCrypto.randomUuidV4()
        val romUuid = FanqieCrypto.randomUuidV4()
        val rom = "EMUI-" + FanqieCrypto.randomAlnum(13)
        val romVersion = FanqieCrypto.randomAlnum(2)
        val now = nowMillis()
        val versionCode = "65132"
        val versionName = "6.5.1.32"
        val userAgent = "com.dragon.read/$versionCode (Linux; U; Android 10; zh_CN; MI 12; " +
            "Build/MMB29M; Cronet/TTNetVersion:9ac8d95c 2024-11-25 QuicVersion:3f326df4 2024-11-14)"

        fun urlParams(extra: List<Pair<String, String>> = emptyList()): List<Pair<String, String>> {
            val base = mutableListOf(
                "tt_data" to "a",
                "os_api" to "29",
                "device_type" to "MI 12",
                "ssmix" to "a",
                "manifest_version_code" to versionCode,
                "dpi" to "560",
                "version_name" to versionName,
                "ts" to (nowMillis() / 1000).toString(),
                "cpu_support64" to "true",
                "app_type" to "normal",
                "appTheme" to "light",
                "ac" to "wifi",
                "host_abi" to "arm64-v8a",
                "update_version_code" to versionCode,
                "channel" to "xiaomi_1967_64",
                "_rticket" to nowMillis().toString(),
                "device_platform" to "android",
                "version_code" to versionCode,
                "cdid" to cdid,
                "os" to "android",
                "is_android_pad" to "0",
                "openudid" to openudid,
                "package" to "com.dragon.read",
                "resolution" to "1440*2392",
                "os_version" to "10",
                "language" to "zh",
                "device_brand" to "Xiaomi",
                "need_personal_recommend" to "1",
                "aid" to "1967",
                "minor_status" to "0",
                "app_name" to "novel",
                "mcc_mnc" to "46007"
            )
            for ((k, v) in extra) {
                base.removeAll { it.first == k }
                base += k to v
            }
            return base
        }

        // 1) device_register
        val header = buildJsonObject {
            put("display_name", "番茄小说")
            put("update_version_code", versionCode)
            put("manifest_version_code", versionCode)
            put("aid", 1967)
            put("channel", "xiaomi_1967_64")
            put("package", "com.dragon.read")
            put("app_version", versionName)
            put("version_code", versionCode)
            put("sdk_version", "v04.04.05-ov-android")
            put("sdk_target_version", 29)
            put("os", "Android")
            put("os_version", "10")
            put("os_api", "29")
            put("device_model", "MI 12")
            put("device_brand", "Xiaomi")
            put("device_manufacturer", "Google")
            put("device_category", "phone")
            put("cpu_abi", "arm64-v8a")
            put("release_build", romUuid)
            put("density_dpi", "560")
            put("display_density", "mdpi")
            put("resolution", "1440x2392")
            put("language", "zh")
            put("mac", randomMac())
            put("timezone", 8)
            put("access", "wifi")
            put("not_request_sender", 0)
            put("carrier", "CHINA MOBILE")
            put("mcc_mnc", "46007")
            put("rom", rom)
            put("rom_version", romVersion)
            put("sig_hash", FanqieCrypto.md5Hex(uuid.encodeToByteArray()))
            put("openudid", openudid)
            put("clientudid", clientUdid)
            put("sim_serial_number", buildJsonArray { })
            put("region", "CN")
            put("tz_name", "Asia/Shanghai")
            put("tz_offset", 28800)
            put("sim_region", "cn")
        }
        val payload = buildJsonObject {
            put("magic_tag", "ss_app_log")
            put("header", header)
            put("_gen_time", now)
        }
        val gz = FanqieCrypto.gzip(payload.toString().encodeToByteArray())
        val encrypted = FanqieDeviceCrypto.ttEncrypt(gz)
        val registerQuery = FanqieQuery.sorted(urlParams())
        val registerResp = transport.execute(
            "POST",
            "https://log.snssdk.com/service/2/device_register/?$registerQuery",
            listOf(
                "content-type" to "application/octet-stream;tt-data=a",
                "accept-encoding" to "gzip",
                "user-agent" to userAgent
            ),
            encrypted
        )
        if (registerResp.status != 200) {
            throw FanqieNativeException("设备注册失败（HTTP ${registerResp.status}）")
        }
        val registerRoot = parseResponseJson(registerResp) as? JsonObject
            ?: throw FanqieNativeException("设备注册响应格式异常")
        val deviceId = pickString(registerRoot, "device_id_str", "device_id")
        val installId = pickString(registerRoot, "install_id_str", "install_id")
        if (deviceId.isEmpty() || installId.isEmpty()) {
            throw FanqieNativeException("设备注册未返回有效身份")
        }

        // 2) app_alert_check（非关键路径，失败忽略）
        runCatching {
            val alertQuery = FanqieQuery.sorted(
                urlParams(listOf("device_id" to deviceId, "iid" to installId))
            )
            val headers = mutableListOf(
                "content-type" to "application/octet-stream;tt-data=a",
                "accept-encoding" to "gzip",
                "log-encode-type" to "gzip",
                "x-tt-request-tag" to "t=0;n=1",
                "x-ss-req-ticket" to nowMillis().toString(),
                "sdk-version" to "2",
                "passport-sdk-version" to versionCode,
                "x-vc-bdturing-sdk-version" to "3.7.4.cn",
                "user-agent" to userAgent
            )
            headers += FanqieArgusSigner.generateHeaders(
                queryString = alertQuery,
                postData = null,
                opts = FanqieArgusSigner.HeaderOpts(includeGorgon = true),
                timestampSec = nowMillis() / 1000
            )
            transport.execute(
                "GET",
                "https://ichannel.snssdk.com/service/2/app_alert_check/?$alertQuery",
                headers,
                null
            )
        }

        // 参考实现在 app_alert_check 后等待 2 秒再激活 privilege；注册完成后
        // 调用方才能拿到可用的 secret_key。
        if (alertSettleMillis > 0L) delay(alertSettleMillis)

        // 3) privilege activation（非关键路径）
        runCatching {
            val parts = listOf(
                "aid=1967", "app_name=novelapp", "channel=0", "device_id=$deviceId",
                "device_platform=android", "device_type=MI%2012", "iid=$installId",
                "manifest_version_code=61532", "os_version=0", "update_version_code=61532",
                "version_code=61532", "version_name=6.1.5.32"
            ).sorted()
            val body = buildJsonObject {
                put("add_count_daily", 0)
                put("amount", 2592000)
                put("privilege_id", 7210376203117531962L)
                put("from", 8)
                put("unique_key", nowMillis().toString())
            }.toString().encodeToByteArray()
            transport.execute(
                "POST",
                "https://api5-normal-sinfonlinea.fqnovel.com/reading/user/privilege/add/v/?" +
                    parts.joinToString("&"),
                listOf("content-type" to "application/json"),
                body
            )
        }

        // 4) registerkey
        val secretKey = runCatching { registerKey(deviceId, installId) }.getOrDefault("")
        return FanqieNativeDevice(
            deviceId = deviceId,
            installId = installId,
            secretKey = secretKey.uppercase(),
            cdid = cdid,
            openudid = openudid
        )
    }

    private suspend fun registerKey(deviceId: String, installId: String): String {
        val content = FanqieDeviceCrypto.encryptRegisterKeyRequest(deviceId)
        val parts = listOf(
            "aid=1967", "app_name=novelapp", "channel=0", "device_id=$deviceId",
            "device_platform=android", "iid=$installId", "os_version=0",
            "version_code=6.1.5.32", "version_name=6.1.5.32"
        ).sorted()
        val paramString = parts.joinToString("&")
        val body = buildJsonObject { put("content", content) }
            .toString().encodeToByteArray()
        val compressed = FanqieCrypto.gzip(body)
        val headers = mutableListOf(
            "User-Agent" to "com.dragon.read",
            "Content-Encoding" to "gzip"
        )
        headers += FanqieArgusSigner.generateHeaders(
            queryString = paramString,
            postData = compressed,
            opts = FanqieArgusSigner.HeaderOpts(includeGorgon = true),
            timestampSec = nowMillis() / 1000
        )
        var lastError = "registerkey 未返回密钥"
        for (attempt in 0 until 3) {
            try {
                val resp = transport.execute(
                    "POST",
                    "https://reading.snssdk.com/reading/crypt/registerkey?$paramString",
                    headers,
                    compressed
                )
                if (resp.status != 200) {
                    lastError = "registerkey HTTP ${resp.status}"
                } else {
                    val root = parseResponseJson(resp) as? JsonObject
                    if (root == null) {
                        lastError = "registerkey 响应格式异常"
                    } else {
                        val key = ((root["data"] as? JsonObject)?.get("key") as? JsonPrimitive)
                            ?.contentOrNull.orEmpty()
                        if (key.isNotEmpty()) {
                            val decrypted = FanqieDeviceCrypto.decryptRegisterKey(key)
                            if (decrypted.isNotEmpty()) return FanqieCrypto.bytesToHex(decrypted)
                            lastError = "registerkey 解密结果为空"
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e.message?.takeIf { it.isNotBlank() } ?: "registerkey 请求失败"
            }
            if (attempt < 2 && registerKeyRetryDelayMillis > 0L) delay(registerKeyRetryDelayMillis)
        }
        throw FanqieNativeException(lastError)
    }

    private fun randomMac(): String = (0 until 6).joinToString(":") {
        FanqieCrypto.randomBytes(1)[0].toInt().and(0xFF).toString(16).padStart(2, '0')
    }
}

/**
 * 匿名播放身份注册与进程内缓存（TTL 2 小时、失败冷却 30 秒、空响应刷新间隔 10 分钟）。
 *
 * 与通用设备池分离，身份只放内存，不写盘、不写备份。
 */
class FanqiePlaybackIdentity(
    private val transport: FanqieNativeTransport,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
    private val registerBlockMillis: Long = 30_000L,
    private val ttlMillis: Long = 2 * 60 * 60 * 1000L,
    private val emptyRefreshMillis: Long = 10 * 60 * 1000L
) {
    private data class State(
        val device: FanqiePlaybackDevice? = null,
        val expiresAt: Long = 0,
        val blockedUntil: Long = 0,
        val lastEmptyRefresh: Long = Long.MIN_VALUE
    )

    private val state = AtomicReference(State())
    private val mutex = Mutex()

    suspend fun current(): FanqiePlaybackDevice {
        val snapshot = state.get()
        val now = nowMillis()
        snapshot.device?.let { device ->
            if (now < snapshot.expiresAt) return device
        }
        return mutex.withLock {
            val fresh = state.get()
            fresh.device?.let { device ->
                if (nowMillis() < fresh.expiresAt) return@withLock device
            }
            if (nowMillis() < fresh.blockedUntil) {
                throw FanqieNativeException("匿名播放身份注册冷却中，请稍后重试。")
            }
            try {
                val device = registerOnce()
                state.set(fresh.copy(device = device, expiresAt = nowMillis() + ttlMillis, blockedUntil = 0))
                device
            } catch (e: Exception) {
                state.set(fresh.copy(blockedUntil = nowMillis() + registerBlockMillis))
                throw e
            }
        }
    }

    suspend fun refreshAfterEmpty(failedDeviceId: String): FanqiePlaybackDevice? = mutex.withLock {
        val snapshot = state.get()
        val device = snapshot.device ?: return@withLock null
        if (device.deviceId != failedDeviceId) return@withLock null
        val now = nowMillis()
        if (snapshot.lastEmptyRefresh != Long.MIN_VALUE &&
            now - snapshot.lastEmptyRefresh < emptyRefreshMillis
        ) {
            return@withLock null
        }
        val fresh = registerOnce()
        state.set(
            snapshot.copy(
                device = fresh,
                expiresAt = now + ttlMillis,
                lastEmptyRefresh = now
            )
        )
        fresh
    }

    private suspend fun registerOnce(): FanqiePlaybackDevice {
        val nowMs = nowMillis()
        val stamp = nowMs
        val cdid = FanqieCrypto.randomUuidV4()
        val clientUdid = FanqieCrypto.randomUuidV4()
        val openudid = FanqieCrypto.randomHexLower(16)
        val seed = FanqieCrypto.randomBytes(32)
        val header = buildJsonObject {
            put("aid", 8662)
            put("access", "wifi")
            put("app_version", "7.3.9.32")
            put("app_version_minor", "7.3.9.32")
            put("channel", "xiaomi_8662_64")
            put("device_brand", "Xiaomi")
            put("device_manufacturer", "Xiaomi")
            put("device_model", "23127PN0CC")
            put("device_category", "phone")
            put("device_platform", "android")
            put("os", "Android")
            put("os_api", 34)
            put("os_version", "14")
            put("density_dpi", 460)
            put("display_density", "xxxhdpi")
            put("resolution", "2670x1200")
            put("language", "zh")
            put("timezone", 8)
            put("tz_name", "Asia/Shanghai")
            put("tz_offset", 28800)
            put("region", "CN")
            put("package", "com.phoenix.read")
            put("version_code", 73932)
            put("manifest_version_code", 73932)
            put("update_version_code", 73932)
            put("apk_first_install_time", nowMs)
            put("cdid", cdid)
            put("clientudid", clientUdid)
            put("openudid", openudid)
            put("cpu_abi", "arm64-v8a")
            put("display_name", "红果免费短剧")
            put("sdk_version", "3.7.2")
            put("sdk_target_version", 29)
            put("sdk_flavor", "china")
            put("guest_mode", 0)
            put("is_system_app", 0)
            put("not_request_sender", 0)
            put("oaid_may_support", true)
            put("ipv6_list", buildJsonArray { })
            put("sim_serial_number", buildJsonArray { })
            put("custom", buildJsonObject {
                put("is_android_fold", 0)
                put("filter_warn", 0)
                put("web_ua", "")
                put("is_android_pad", 0)
                put("client_ipv4", "")
            })
            put("device_id", "0")
            put("install_id", "0")
            put("req_id", clientUdid)
            put("oaid", buildJsonObject {
                put("req_id", cdid)
                put("hw_id_version_code", "0")
                put("take_ms", "6")
                put("is_track_limited", "false")
                put("query_times", "1")
                put("id", cdid)
                put("time", (stamp - 200).toString())
            })
        }
        val payload = buildJsonObject {
            put("magic_tag", "ss_app_log")
            put("header", header)
            put("_gen_time", stamp)
        }.toString().encodeToByteArray()
        val compressed = normalizeGzipHeader(FanqieCrypto.gzip(payload))
        val body = FanqieDeviceCrypto.ttEncrypt(compressed, seed)
        val query = FanqieQuery.sorted(
            listOf(
                "ac" to "wifi",
                "aid" to "8662",
                "app_name" to "novelread",
                "cdid" to cdid,
                "channel" to "xiaomi_8662_64",
                "compliance_status" to "0",
                "device_brand" to "Xiaomi",
                "device_platform" to "android",
                "device_type" to "23127PN0CC",
                "dpi" to "460",
                "dragon_device_type" to "phone",
                "host_abi" to "arm64-v8a",
                "is_android_pad_screen" to "0",
                "language" to "zh",
                "manifest_version_code" to "73932",
                "need_personal_recommend" to "1",
                "openudid" to openudid,
                "os" to "android",
                "os_api" to "34",
                "os_version" to "14",
                "package" to "com.phoenix.read",
                "player_so_load" to "1",
                "pv_player" to "73932",
                "resolution" to "1200*2670",
                "ssmix" to "a",
                "tt_data" to "a",
                "ts" to (nowMs / 1000).toString(),
                "update_version_code" to "73932",
                "version_code" to "73932",
                "version_name" to "7.3.9.32",
                "_rticket" to stamp.toString()
            )
        )
        val ts = (nowMs / 1000).toInt()
        val bodyMd5 = FanqieCrypto.md5Hex(body)
        val headers = listOf(
            "User-Agent" to MINI_REEL_UA,
            "Content-Type" to "application/octet-stream;tt-data=a",
            "Accept" to "application/json; charset=utf-8,application/x-protobuf",
            "Content-Encoding" to "gzip",
            "X-Tt-Request-Tag" to "t=0;n=1",
            "Log-Encode-Type" to "gzip",
            "Lc" to "102",
            "Sdk-Version" to "2",
            "Passport-Sdk-Version" to "60755",
            "Passport-Sdk-Settings" to "device_transfer_s_0,device_transfer_ab_1",
            "X-SS-DP" to "8662",
            "X-Vc-Bdturing-Sdk-Version" to "4.0.3.cn",
            "X-Tt-Store-Region" to "cn",
            "X-Tt-Store-Region-Src" to "did",
            "X-Khronos" to ts.toString(),
            "X-Argus" to FanqieCrypto.base64Encode(
                byteArrayOf(ts.toByte(), (ts ushr 8).toByte(), (ts ushr 16).toByte(), (ts ushr 24).toByte())
            ),
            "X-SS-Req-Ticket" to stamp.toString(),
            "X-SS-STUB" to bodyMd5,
            "X-Gorgon" to FanqieV5Gorgon.generateV5Gorgon(query, body, ts, FanqieCrypto.randomInt() and 0xFFFF)
        )
        val resp = transport.execute(
            "POST",
            "https://log5-applog-lq.fqnovel.com/service/2/device_register/?$query",
            headers,
            body
        )
        if (resp.status != 200) throw FanqieNativeException("匿名播放身份注册失败（HTTP ${resp.status}）")
        val root = parseResponseJson(resp) as? JsonObject
            ?: throw FanqieNativeException("匿名播放身份响应格式异常")
        val deviceId = pickString(root, "device_id_str", "device_id")
        val installId = pickString(root, "install_id_str", "install_id")
        if (!validId(deviceId) || !validId(installId)) {
            throw FanqieNativeException("匿名播放身份未返回有效 ID")
        }
        val egdi = pickString(root, "klink_egdi", "egdi")

        // 激活仅尽力尝试，不阻塞播放。
        runCatching {
            val activateQuery = FanqieQuery.sorted(
                listOf(
                    "aid" to "8662",
                    "app_name" to "novelread",
                    "channel" to "xiaomi_8662_64",
                    "device_id" to deviceId,
                    "device_platform" to "android",
                    "iid" to installId,
                    "os" to "android",
                    "_rticket" to nowMillis().toString(),
                    "version_code" to "73932",
                    "version_name" to "7.3.9.32"
                )
            )
            transport.execute(
                "GET",
                "https://log5-applog-lf.fqnovel.com/service/2/app_alert_check/?$activateQuery",
                listOf("User-Agent" to MINI_REEL_UA),
                null
            )
        }
        return FanqiePlaybackDevice(
            deviceId = deviceId,
            installId = installId,
            cdid = cdid,
            openudid = openudid,
            clientudid = clientUdid,
            egdi = egdi
        )
    }

    private fun normalizeGzipHeader(data: ByteArray): ByteArray {
        if (data.size < 10 || data[0] != 0x1F.toByte() || data[1] != 0x8B.toByte()) return data
        val out = data.copyOf()
        val header = byteArrayOf(0x1F, 0x8B.toByte(), 8, 0, 0, 0, 0, 0, 0, 0)
        for (index in header.indices) out[index] = header[index]
        return out
    }

    private fun validId(value: String): Boolean =
        value.isNotEmpty() && value != "0" && value.length <= 32 &&
            value.all { it in '0'..'9' }

    companion object {
        private const val MINI_REEL_UA =
            "com.phoenix.read/73932 (Linux; U; Android 14; zh_CN; 23127PN0CC; Build/UKQ1.230804.001; " +
                "Cronet/TTNetVersion:8d40f833 2026-03-03 QuicVersion:21ac1950 2025-11-18)"
    }
}

class FanqieNativeException(message: String, cause: Throwable? = null) : Exception(message, cause)
