package com.dsh.vbz.plugin.fanqie.native

import co.touchlab.kermit.Logger
import com.dsh.vbz.plugin.fanqie.protocol.FanqieArgusSigner
import com.dsh.vbz.plugin.fanqie.protocol.FanqieCrypto
import com.dsh.vbz.plugin.fanqie.protocol.FanqieV5Signer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicReference

private const val VIDEO_HOST_A = "https://api5-normal-sinfonlinea.fqnovel.com"
private const val VIDEO_HOST_B = "https://api5-normal-sinfonlineb.fqnovel.com"
private const val VIDEO_HOST_C = "https://api5-normal-sinfonlinec.fqnovel.com"
private const val ANONYMOUS_PLAYER_URL =
    "$VIDEO_HOST_A/novel/player/multi_video_model/player/v1/"
private const val V5_PLAYER_URL =
    "$VIDEO_HOST_A/novel/player/multi_video_model/player/v1"
private const val VIDEO_MODEL_PLAYER_PATH = "/novel/player/video_model/v1/"
private const val VIDEO_TAB_PLAYER_PATH = "/reading/bookapi/video_tab/multi_video_model/v1/"

private const val MAX_PLAYBACK_ATTEMPTS = 8
private const val MAX_DEVICE_ATTEMPTS = 3
private const val TRANSIENT_RETRIES = 2
private const val TRANSIENT_BACKOFF_MS = 200L
private const val RETRY_AFTER_CAP_MS = 5_000L
private const val SAME_DOOR_REPROBE_DELAY_MS = 250L
private const val EMPTY_COOLDOWN_MS = 30_000L
private const val ERROR_COOLDOWN_MS = 5_000L
private const val ROTATE_COOLDOWN_SETTLED_MS = 30_000L
private const val ROTATE_COOLDOWN_FAILED_MS = 5_000L
private const val EMPTY_ROTATE_ROUNDS = 2

private enum class PlaybackDoor { ANONYMOUS_V5, V5_PLAYER, VIDEO_MODEL, VIDEO_TAB }

private data class PlaybackRoute(val door: PlaybackDoor, val hostIndex: Int = 0) {
    val host: String
        get() = when (door) {
            PlaybackDoor.VIDEO_MODEL -> if (hostIndex == 1) VIDEO_HOST_C else VIDEO_HOST_A
            PlaybackDoor.VIDEO_TAB -> VIDEO_HOST_B
            else -> VIDEO_HOST_A
        }

    val tag: String
        get() = when (door) {
            PlaybackDoor.ANONYMOUS_V5 -> "anon"
            PlaybackDoor.V5_PLAYER -> "v5"
            PlaybackDoor.VIDEO_MODEL -> if (hostIndex == 1) "model-c" else "model-a"
            PlaybackDoor.VIDEO_TAB -> "tab-b"
        }
}

private val PLAYBACK_ROUTES = listOf(
    PlaybackRoute(PlaybackDoor.ANONYMOUS_V5),
    PlaybackRoute(PlaybackDoor.V5_PLAYER),
    PlaybackRoute(PlaybackDoor.VIDEO_MODEL, 0),
    PlaybackRoute(PlaybackDoor.VIDEO_MODEL, 1),
    PlaybackRoute(PlaybackDoor.VIDEO_TAB, 0)
)

private class PlaybackHealth(
    var lastSuccessMs: Long? = null,
    var blockedUntilMs: Long = 0L,
    var empty: Boolean = false
)

private class PlaybackBodies(
    val anonymous: ByteArray,
    val v5: ByteArray,
    val model: ByteArray
)

private class PlaybackRecovery(val bodies: PlaybackBodies) {
    var pin: String? = null
    val skipRoutes = HashSet<PlaybackRoute>()
    var attempts = 0
    var reprobed = false
    var rotated = false
    var allEmpty = true
}

private enum class DoorOutcome { BODY, EMPTY, FAILED }

private class DoorAttempt(
    val outcome: DoorOutcome,
    val body: ByteArray = ByteArray(0),
    val deviceId: String? = null
)

private class FetchedPlayback(
    val route: PlaybackRoute,
    val raw: ByteArray,
    val deviceId: String?
)

private sealed interface HttpOutcome {
    data class Response(
        val status: Int,
        val body: ByteArray,
        val headers: Map<String, String>
    ) : HttpOutcome

    data object AuthFailed : HttpOutcome
    data object Failed : HttpOutcome
}

/** 漫画正文单路（full/v 或 batch_full/v）的取回结果。 */
private sealed interface MangaFetchOutcome {
    data class Pages(val pages: List<FanqieMangaPage>) : MangaFetchOutcome
    data object EmptyBody : MangaFetchOutcome
    data object Malformed : MangaFetchOutcome
    data object Protected : MangaFetchOutcome
    data object Unparsed : MangaFetchOutcome
    data class Failed(val error: Throwable) : MangaFetchOutcome
}

/**
 * 番茄官方匿名原生接口客户端。
 *
 * 只访问官方 HTTPS 域名；设备/播放身份只在内存保存；不读取或共享 WebView
 * Cookie/token；不绕过验证码、付费或 DRM。
 */
class FanqieNativeApi(
    private val transport: FanqieNativeTransport = OkHttpFanqieNativeTransport(),
    private val registrar: FanqieDeviceRegistrar = FanqieDeviceRegistrar(
        transport = transport,
        alertSettleMillis = 2_000L
    ),
    private val playbackIdentity: FanqiePlaybackIdentity = FanqiePlaybackIdentity(transport),
    private val nowMillis: () -> Long = { System.currentTimeMillis() }
) {
    private val logger = Logger.withTag("FanqieNativeApi")
    private val deviceRef = AtomicReference<FanqieNativeDevice?>(null)
    private val deviceLock = Mutex()
    private val playbackStateLock = Any()
    private val playbackHealth = HashMap<PlaybackRoute, PlaybackHealth>()
    private var playbackEmptyRounds = 0
    private var playbackLastRotateMs: Long? = null
    private var playbackRotateResult: Boolean? = null
    private var playbackRotations = 0

    private suspend fun device(forceFresh: Boolean = false): FanqieNativeDevice {
        if (!forceFresh) deviceRef.get()?.takeIf { it.deviceId.isNotEmpty() }?.let { return it }
        return deviceLock.withLock {
            if (!forceFresh) deviceRef.get()?.takeIf { it.deviceId.isNotEmpty() }?.let { return@withLock it }
            val fresh = registrar.register()
            deviceRef.set(fresh)
            fresh
        }
    }

    private fun substitute(rawUrl: String, dev: FanqieNativeDevice): String {
        // reading724Params 经过 Query 编码后占位符会变成 %7B...%7D，先还原再替换，
        // 否则签名和请求都会带着字面占位符（参考实现 encode_query 也会还原）。
        var url = rawUrl
            .replace("%7Bdevice_id%7D", "{device_id}")
            .replace("%7Binstall_id%7D", "{install_id}")
            .replace("%7Bsecret_key%7D", "{secret_key}")
            .replace("%7Bcdid%7D", "{cdid}")
            .replace("%7Bopenudid%7D", "{openudid}")
        url = url.replace("{device_id}", dev.deviceId)
        url = url.replace("{install_id}", dev.installId)
        url = url.replace("{secret_key}", dev.secretKey)
        url = url.replace("{cdid}", dev.cdid)
        url = url.replace("{openudid}", dev.openudid.ifBlank { dev.deviceId })
        return url
    }

    private fun mergeHeaders(
        base: List<Pair<String, String>>,
        extra: List<Pair<String, String>>
    ): List<Pair<String, String>> {
        val out = ArrayList(base)
        for ((k, v) in extra) {
            out.removeAll { it.first.equals(k, ignoreCase = true) }
            out += k to v
        }
        return out
    }

    private suspend fun deviceSignedRequest(
        urlTemplate: String,
        method: String,
        body: ByteArray?,
        headers: List<Pair<String, String>>,
        retryOnAuth: Boolean = true
    ): ByteArray {
        val dev = device()
        val url = substitute(urlTemplate, dev)
        val query = url.substringAfter('?', "").substringBefore('#')
        val merged = mergeHeaders(
            listOf("User-Agent" to DEFAULT_UA) + headers,
            FanqieArgusSigner.generateHeaders(
                queryString = query,
                postData = body,
                timestampSec = nowMillis() / 1000
            )
        )
        val resp = transport.execute(method, url, merged, body)
        if ((resp.status == 401 || resp.status == 403) && retryOnAuth) {
            device(forceFresh = true)
            return deviceSignedRequest(urlTemplate, method, body, headers, retryOnAuth = false)
        }
        if (resp.status != 200) {
            throw FanqieNativeException("番茄上游请求失败（HTTP ${resp.status}）")
        }
        return decodeFanqieGzipBody(resp.body)
    }

    private suspend fun signedRequest(
        url: String,
        method: String,
        body: ByteArray?,
        headers: List<Pair<String, String>>
    ): FanqieNativeResponse {
        val query = url.substringAfter('?', "").substringBefore('#')
        val merged = mergeHeaders(
            listOf("User-Agent" to DEFAULT_UA) + headers,
            FanqieArgusSigner.generateHeaders(
                queryString = query,
                postData = body,
                timestampSec = nowMillis() / 1000
            )
        )
        val resp = transport.execute(method, url, merged, body)
        if (resp.status != 200) {
            throw FanqieNativeException("番茄上游请求失败（HTTP ${resp.status}）")
        }
        return resp.copy(body = decodeFanqieGzipBody(resp.body))
    }

    private fun reading724Params(
        overrides: List<Pair<String, String>> = emptyList()
    ): List<Pair<String, String>> {
        val base = ArrayList(
            listOf(
                "iid" to "{install_id}",
                "device_id" to "{device_id}",
                "ac" to "wifi",
                "channel" to "xiaomi_1967_64",
                "aid" to "1967",
                "app_name" to "novelapp",
                "version_code" to "72432",
                "version_name" to "7.2.4.32",
                "device_platform" to "android",
                "os" to "android",
                "ssmix" to "a",
                "device_type" to "25053RT47C",
                "device_brand" to "Redmi",
                "language" to "zh",
                "os_api" to "36",
                "os_version" to "16",
                "manifest_version_code" to "72432",
                "resolution" to "1280*2620",
                "dpi" to "520",
                "update_version_code" to "72432",
                "host_abi" to "arm64-v8a",
                "dragon_device_type" to "phone",
                "pv_player" to "72432",
                "compliance_status" to "0",
                "need_personal_recommend" to "1",
                "player_so_load" to "1",
                "is_android_pad_screen" to "0",
                "rom_version" to "miui_V816_OS3.0.9.0.WOLCNXM"
            )
        )
        for ((k, v) in overrides) {
            base.removeAll { it.first == k }
            base += k to v
        }
        return FanqieQuery.sortedDistinct(base)
    }

    // ------------------------------------------------------------------
    // 搜索
    // ------------------------------------------------------------------

    suspend fun search(
        query: String,
        tabType: String,
        offset: String = "0",
        count: String = "0"
    ): FanqieNativeSearchPage {
        val esc = FanqieQuery::escape
        val passback = offset
        val url = "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/search/tab/v?" +
            "bookshelf_search_plan=4&offset=${esc(offset)}&user_is_login=1&bookstore_tab=2" +
            "&passback=${esc(passback)}&query=${esc(query)}&count=${esc(count)}" +
            "&search_source=1&clicked_content=search_history&use_lynx=false&use_correct=true" +
            "&tab_type=${esc(tabType)}" + READING_SEARCH_SUFFIX
        val raw = deviceSignedRequest(
            urlTemplate = url,
            method = "GET",
            body = null,
            headers = listOf("User-Agent" to "com.dragon.read")
        )
        return FanqieNativeParsers.parseSearch(
            raw.toString(Charsets.UTF_8),
            tabType,
            offset
        )
    }

    // ------------------------------------------------------------------
    // 详情 / 目录
    // ------------------------------------------------------------------

    /** channel: "audio" 使用听书详情，其他频道复用官方 legacy 书籍详情。 */
    suspend fun categories(categoryTab: String): List<FanqieNativeCategory> {
        val params = reading724Params(
            listOf(
                "category_tab" to categoryTab,
                "need_hot" to "0",
                "last_chose_tab" to "1",
                "source" to "0",
                "distinct_style" to "0",
                "new_category_tab" to "1",
                "sub_category_tab" to "0",
                "req_scene" to "0",
                "category_tab_v2" to "1",
                "last_choose_tab_v2" to "1"
            )
        )
        val url = "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/new_category/front/v?" +
            FanqieQuery.sorted(params)
        val raw = deviceSignedRequest(
            url,
            "GET",
            null,
            listOf(
                "User-Agent" to "com.dragon.read",
                "Accept" to "application/json"
            )
        )
        return FanqieNativeParsers.parseCategories(raw.toString(Charsets.UTF_8))
    }

    suspend fun detail(bookId: String, channel: String): FanqieNativeDetail {
        val raw: ByteArray = if (channel == "audio") {
            val params = reading724Params(
                listOf("version" to "v3", "book_id" to bookId)
            )
            val url = "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/audio/detail/?" +
                FanqieQuery.sorted(params)
            deviceSignedRequest(url, "GET", null, listOf("User-Agent" to "com.dragon.read"))
        } else if (channel == "short_drama" || channel == "motion_comic") {
            val url = "https://api5-normal-sinfonlineb.fqnovel.com/novel/player/video_detail/v1/?" +
                "iid={install_id}&device_id={device_id}&ac=wifi&channel=update_64&aid=8662" +
                "&app_name=novelread&version_code=71332&version_name=7.1.3.32&device_platform=android" +
                "&os=android&ssmix=a&device_type=25053RT47C&device_brand=Redmi&language=zh" +
                "&os_api=36&os_version=16&manifest_version_code=71332&resolution=1280*2772&dpi=520" +
                "&update_version_code=71332&host_abi=arm64-v8a&dragon_device_type=phone&pv_player=71332" +
                "&compliance_status=0&need_personal_recommend=1&player_so_load=1&is_android_pad_screen=0"
            val body = buildJsonObject {
                put("series_id", bookId)
                put("biz_param", buildJsonObject {
                    put("device_level", 3)
                    put("need_all_video_definition", true)
                    put("need_mp4_align", false)
                    put("source", 5)
                    put("use_os_player", false)
                    put("video_id_type", 1)
                })
            }.toString().encodeToByteArray()
            deviceSignedRequest(
                urlTemplate = url,
                method = "POST",
                body = body,
                headers = listOf(
                    "User-Agent" to "com.phoenix.read/71332 (Linux; U; Android 16; zh_CN; 25053RT47C; " +
                        "Build/BP2A.250605.031.A3; Cronet/TTNetVersion:04657795 2026-01-23 " +
                        "QuicVersion:c67e9834 2025-09-08)",
                    "Accept" to "application/json; charset=utf-8,application/x-protobuf",
                    "Content-Type" to "application/json",
                    "x-xs-from-web" to "0",
                    "sdk-version" to "2"
                )
            )
        } else {
            val url = "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/detail/v?book_id=" +
                FanqieQuery.escape(bookId) + BOOK_DETAIL_LEGACY_SUFFIX
            deviceSignedRequest(url, "GET", null, listOf("User-Agent" to "com.dragon.read"))
        }
        val text = raw.toString(Charsets.UTF_8)
        return FanqieNativeParsers.parseDetail(text, bookId)
            ?: throw FanqieNativeException("作品详情解析失败")
    }

    suspend fun chapters(bookId: String): List<FanqieNativeChapter> {
        val url = "https://api5-normal-sinfonlineb.fqnovel.com/reading/bookapi/directory/all_items/v?" +
            "book_type=0&item_data_list_md5=&catalog_data_md5=&book_id=${FanqieQuery.escape(bookId)}" +
            DIRECTORY_QUERY_SUFFIX
        val raw = deviceSignedRequest(
            url,
            "GET",
            null,
            listOf(
                "User-Agent" to "Mozilla/5.0 (Linux; Android 13)",
                "Accept" to "application/json"
            )
        )
        return FanqieNativeParsers.parseDirectory(raw.toString(Charsets.UTF_8))
            ?: throw FanqieNativeException("目录解析失败")
    }

    // ------------------------------------------------------------------
    // 漫画正文与图片（只内存解密）
    // ------------------------------------------------------------------

    suspend fun mangaPages(itemId: String, bookId: String? = null): List<FanqieMangaPage> {
        val dev = device()
        if (dev.secretKey.isBlank()) {
            throw FanqieNativeException("设备未取得内容解密密钥，无法读取漫画章节")
        }
        val url = "https://reading.snssdk.com/reading/reader/full/v/?" +
            "aid=1967&app_name=novelapp&channel=0&device_platform=android" +
            "&device_id={device_id}&device_type=Honor10&item_id=${FanqieQuery.escape(itemId)}" +
            "&os_version=0&version_code=66.9"
        val primary = fetchMangaOutcome(url, itemId)
        if (primary is MangaFetchOutcome.Pages) return primary.pages
        // 主路径返回空 body / 非 JSON / 缺 data/content / 解析不出图片时，回退到官方
        // batch_full/v（参考 novel-sound content.rs 的 CONTENT_BATCH_URL，DeviceSigned）。
        val fallbackUrl = "https://api5-normal-sinfonlineb.fqnovel.com/reading/reader/batch_full/v?" +
            "aid=1967&app_name=novelapp&channel=0&device_platform=android" +
            "&device_id={device_id}&device_type=Honor10&os_version=0&version_code=66.9" +
            "&book_id=0&item_ids=${FanqieQuery.escape(itemId)}&novel_text_type=1&req_type=1"
        val fallback = fetchMangaOutcome(fallbackUrl, itemId)
        if (fallback is MangaFetchOutcome.Pages) return fallback.pages
        logger.w {
            "fanqie manga unavailable full=${mangaOutcomeLabel(primary)} " +
                "batch=${mangaOutcomeLabel(fallback)}"
        }
        throw mangaFailure(primary, fallback)
    }

    private suspend fun fetchMangaOutcome(url: String, itemId: String): MangaFetchOutcome {
        val raw = try {
            deviceSignedRequest(
                url,
                "GET",
                null,
                listOf("User-Agent" to "com.dragon.read")
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return MangaFetchOutcome.Failed(e)
        }
        val text = raw.toString(Charsets.UTF_8).trim()
        if (text.isEmpty()) return MangaFetchOutcome.EmptyBody
        val root = parseJsonObject(text) ?: return MangaFetchOutcome.Malformed
        val data = root["data"] ?: return MangaFetchOutcome.Malformed
        if (data !is JsonObject && data !is JsonArray) return MangaFetchOutcome.Malformed
        val content = extractMangaContent(data, itemId)
        if (content.isBlank()) return MangaFetchOutcome.Protected
        // 401/403 时 deviceSignedRequest 可能已刷新设备与 secretKey，这里取当前内存设备解密。
        val secretKey = device().secretKey
        if (secretKey.isBlank()) {
            throw FanqieNativeException("设备未取得内容解密密钥，无法读取漫画章节")
        }
        val pages = FanqieNativeMediaParsers.parseMangaPages(content, secretKey)
        return if (pages.isEmpty()) MangaFetchOutcome.Unparsed else MangaFetchOutcome.Pages(pages)
    }

    /**
     * 从 full/v 的 `data.content` 或 batch_full/v 的 `data[itemId].content`
     * （`data` 也可能是数组或直接带 `content` 的对象）提取加密/明文正文。
     */
    private fun extractMangaContent(data: JsonElement, itemId: String): String {
        fun contentOf(obj: JsonObject): String =
            (obj["content"] as? JsonPrimitive)
                ?.takeIf { it !is JsonNull }
                ?.contentOrNull
                ?.trim()
                .orEmpty()

        return when (data) {
            is JsonObject -> contentOf(data).ifBlank {
                (data[itemId] as? JsonObject)?.let { contentOf(it) }.orEmpty()
            }.ifBlank {
                data.values.asSequence()
                    .mapNotNull { it as? JsonObject }
                    .map { contentOf(it) }
                    .firstOrNull { it.isNotBlank() }
                    .orEmpty()
            }
            is JsonArray -> data.asSequence()
                .mapNotNull { it as? JsonObject }
                .map { contentOf(it) }
                .firstOrNull { it.isNotBlank() }
                .orEmpty()
            else -> ""
        }
    }

    private fun mangaFailure(
        primary: MangaFetchOutcome,
        fallback: MangaFetchOutcome
    ): Exception {
        // 任一上游返回了非空但不是正文（可能付费/锁定），保守按受保护章节处理。
        if (primary is MangaFetchOutcome.Protected || fallback is MangaFetchOutcome.Protected) {
            return FanqieMediaProtectedException("本章正文不可用（可能需登录、付费或已锁定）")
        }
        if (primary is MangaFetchOutcome.EmptyBody || fallback is MangaFetchOutcome.EmptyBody) {
            return FanqieNativeException("漫画章节接口返回空响应（HTTP 200），可能被上游风控拦截或本章暂不可用")
        }
        if (primary is MangaFetchOutcome.Unparsed || fallback is MangaFetchOutcome.Unparsed) {
            return FanqieNativeException("漫画图片解析失败")
        }
        val error = (primary as? MangaFetchOutcome.Failed)?.error
            ?: (fallback as? MangaFetchOutcome.Failed)?.error
        if (error != null) {
            val detail = error.message?.takeIf { it.isNotBlank() } ?: "未知错误"
            return FanqieNativeException("漫画章节接口请求失败（$detail）", error)
        }
        return FanqieNativeException("漫画章节响应格式异常")
    }

    private fun mangaOutcomeLabel(outcome: MangaFetchOutcome): String = when (outcome) {
        is MangaFetchOutcome.Pages -> "pages:${outcome.pages.size}"
        MangaFetchOutcome.EmptyBody -> "empty"
        MangaFetchOutcome.Malformed -> "malformed"
        MangaFetchOutcome.Protected -> "protected"
        MangaFetchOutcome.Unparsed -> "unparsed"
        is MangaFetchOutcome.Failed -> "failed"
    }

    suspend fun mangaImage(url: String, keyHex: String?): ByteArray {
        if (!FanqieNativeHosts.isOfficialMediaUrl(url)) {
            throw FanqieNativeException("图片地址不在官方域名白名单内")
        }
        val resp = transport.execute(
            "GET",
            url,
            listOf(
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36",
                "Accept" to "image/avif,image/webp,image/apng,image/*,*/*;q=0.8"
            ),
            null
        )
        if (resp.status != 200) throw FanqieNativeException("图片加载失败（HTTP ${resp.status}）")
        return if (!keyHex.isNullOrBlank()) {
            FanqieCrypto.decryptMangaImage(resp.body, FanqieCrypto.hexToBytes(keyHex))
        } else {
            resp.body
        }
    }

    // ------------------------------------------------------------------
    // 听书流
    // ------------------------------------------------------------------

    /** 下载官方白名单媒体到内存（用于 CENC 解密后经回环代理交给 Media3，不落盘）。 */
    suspend fun mediaBytes(url: String): ByteArray {
        if (!FanqieNativeHosts.isOfficialMediaUrl(url)) {
            throw FanqieNativeException("媒体地址不在官方域名白名单内")
        }
        val resp = transport.execute(
            "GET",
            url,
            listOf(
                "User-Agent" to "Mozilla/5.0 (Linux; Android 13)",
                "Accept-Encoding" to "identity"
            ),
            null
        )
        if (resp.status != 200) throw FanqieNativeException("媒体下载失败 HTTP ${resp.status}")
        if (resp.body.isEmpty()) throw FanqieNativeException("媒体响应为空")
        return resp.body
    }

    suspend fun audioStream(
        bookId: String,
        itemId: String,
        toneId: String = "0"
    ): FanqieAudioStream {
        val params = reading724Params(
            listOf(
                "book_id" to bookId,
                "item_ids" to itemId,
                "tone_id" to toneId,
                "req_type" to "0",
                "is_local_book" to "false"
            )
        )
        val url = "https://api5-normal-sinfonlineb.fqnovel.com/reading/reader/audio/playinfo/?" +
            FanqieQuery.sorted(params)
        val raw = deviceSignedRequest(
            url,
            "GET",
            null,
            listOf("User-Agent" to "com.dragon.read")
        )
        return FanqieNativeMediaParsers.parsePlayinfo(raw.toString(Charsets.UTF_8), itemId)
            ?: throw FanqieNativeException("未获取到音频地址（本章可能需要登录、购买或暂不可用）")
    }

    // ------------------------------------------------------------------
    // 视频流（短剧/漫剧，匿名播放身份 V5 签名）
    // ------------------------------------------------------------------

    suspend fun videoStream(videoId: String): FanqieVideoStream {
        val bodies = buildPlaybackBodies(videoId)
        val recovery = PlaybackRecovery(bodies)
        while (recovery.attempts < MAX_PLAYBACK_ATTEMPTS) {
            val before = recovery.attempts
            val fetched = fetchPlaybackModel(videoId, recovery)
            if (fetched != null) {
                fetched.deviceId?.let { recovery.pin = it }
                val text = fetched.raw.toString(Charsets.UTF_8)
                val root = parseJsonObject(text)
                if (root == null || upstreamResponseIsFailure(root)) {
                    playbackFailed(fetched.route, nowMillis(), empty = false)
                    logger.w {
                        "fanqie playback route=${fetched.route.tag} result=failed body_len=${fetched.raw.size}"
                    }
                    continue
                }
                val models = FanqieNativeMediaParsers.parseVideoModels(text, videoId)
                val stream = FanqieNativeMediaParsers.extractVideoStream(models)
                if (stream != null) {
                    playbackSuccess(fetched.route, nowMillis())
                    playbackNoteRound(false)
                    logger.i {
                        "fanqie playback route=${fetched.route.tag} result=ok attempts=${recovery.attempts}"
                    }
                    return stream
                }
                logger.w {
                    "fanqie playback route=${fetched.route.tag} result=no_stream body_len=${fetched.raw.size}"
                }
                continue
            }
            if (recovery.attempts > before) continue
            if (recovery.rotated) break
            val now = nowMillis()
            val canRotate = playbackRotationPaced(now) &&
                (playbackExhausted(now) || playbackRotateDue(now))
            if (!canRotate || recovery.attempts >= MAX_PLAYBACK_ATTEMPTS) break
            recovery.rotated = true
            val rotated = try {
                device(forceFresh = true)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            playbackNoteRotate(now, rotated != null)
            if (rotated == null) {
                logger.w { "fanqie playback rotate result=unavailable" }
                break
            }
            recovery.pin = rotated.deviceId
            recovery.skipRoutes.clear()
        }
        playbackNoteRound(recovery.allEmpty)
        logger.w {
            "fanqie playback final result=empty attempts=${recovery.attempts} " +
                "empty_rounds=${playbackEmptyRoundsSnapshot()} rotations=${playbackRotationsSnapshot()}"
        }
        throw FanqieNativeException("视频取流失败，请稍后重试")
    }

    private fun buildPlaybackBodies(videoId: String): PlaybackBodies {
        fun gzipJson(build: () -> JsonObject): ByteArray =
            FanqieCrypto.gzip(build().toString().toByteArray(Charsets.UTF_8))

        fun v5BizParam() = buildJsonObject {
            put("detail_page_version", 0)
            put("device_level", 1)
            put("disable_digg_stat", false)
            put("disable_video_relate_book", false)
            put("need_all_video_definition", true)
            put("need_mp4_align", false)
            put("use_os_player", false)
            put("use_server_dns", false)
            put("video_platform", 1024)
        }

        val v5 = gzipJson {
            buildJsonObject {
                put("biz_param", v5BizParam())
                put("mixed_video_id_map", buildJsonObject {
                    put("1004", JsonArray(listOf(JsonPrimitive(videoId))))
                })
                put("dr_scene", "player")
            }
        }
        val anonymous = gzipJson {
            buildJsonObject {
                put("biz_param", v5BizParam())
                put("dr_scene", "player")
                put("mixed_video_id_map", buildJsonObject {
                    put("1004", JsonArray(listOf(JsonPrimitive(videoId))))
                })
                put("video_id", videoId)
                put("content_type", 1)
            }
        }
        val model = gzipJson {
            buildJsonObject {
                put("biz_param", buildJsonObject {
                    put("detail_page_version", 0)
                    put("device_level", 3)
                    put("disable_digg_stat", false)
                    put("from_video_id", "")
                    put("need_all_video_definition", true)
                    put("need_mp4_align", false)
                    put("source", 9)
                    put("use_os_player", false)
                    put("use_server_dns", false)
                    put("video_platform", 3)
                })
                put("content_type", 1004)
                put("video_id", videoId)
            }
        }
        return PlaybackBodies(anonymous, v5, model)
    }

    private suspend fun fetchPlaybackModel(
        videoId: String,
        recovery: PlaybackRecovery
    ): FetchedPlayback? {
        val plan = if (recovery.rotated) PLAYBACK_ROUTES else playbackPlan(nowMillis())
        for (route in plan) {
            if (route in recovery.skipRoutes) continue
            if (recovery.attempts >= MAX_PLAYBACK_ATTEMPTS) break
            val routeParked = playbackParked(route, nowMillis())
            var reprobe = false
            var attempt = DoorAttempt(DoorOutcome.FAILED)
            while (true) {
                recovery.attempts += 1
                attempt = attemptPlaybackRoute(videoId, recovery, route)
                val result = when (attempt.outcome) {
                    DoorOutcome.BODY -> "ok"
                    DoorOutcome.EMPTY -> "empty"
                    DoorOutcome.FAILED -> "failed"
                }
                logger.i {
                    "fanqie playback route=${route.tag} attempt=${recovery.attempts} " +
                        "result=$result body_len=${attempt.body.size} reprobe=$reprobe"
                }
                attempt.deviceId?.let { recovery.pin = it }
                if (attempt.outcome != DoorOutcome.EMPTY) recovery.allEmpty = false
                val canReprobe = attempt.outcome == DoorOutcome.EMPTY &&
                    !recovery.reprobed &&
                    !routeParked &&
                    recovery.attempts < MAX_PLAYBACK_ATTEMPTS
                if (canReprobe) {
                    delay(SAME_DOOR_REPROBE_DELAY_MS)
                    recovery.reprobed = true
                    reprobe = true
                    continue
                }
                break
            }
            recovery.skipRoutes.add(route)
            val now = nowMillis()
            when (attempt.outcome) {
                DoorOutcome.BODY -> return FetchedPlayback(route, attempt.body, attempt.deviceId)
                DoorOutcome.EMPTY -> playbackFailed(route, now, empty = true)
                DoorOutcome.FAILED -> playbackFailed(route, now, empty = false)
            }
        }
        return null
    }

    private suspend fun attemptPlaybackRoute(
        videoId: String,
        recovery: PlaybackRecovery,
        route: PlaybackRoute
    ): DoorAttempt = when (route.door) {
        PlaybackDoor.ANONYMOUS_V5 -> attemptAnonymousPlayback(recovery)
        PlaybackDoor.V5_PLAYER -> attemptPooledPost(V5_PLAYER_URL, recovery.bodies.v5)
        PlaybackDoor.VIDEO_MODEL -> attemptPooledPost(
            route.host + VIDEO_MODEL_PLAYER_PATH,
            recovery.bodies.model
        )
        PlaybackDoor.VIDEO_TAB -> attemptVideoTab(videoId)
    }

    private suspend fun attemptAnonymousPlayback(recovery: PlaybackRecovery): DoorAttempt {
        val identity = try {
            playbackIdentity.current()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return DoorAttempt(DoorOutcome.FAILED)
        }
        val first = sendAnonymousPlaybackOnce(identity, recovery.bodies.anonymous)
        if (first.outcome == DoorOutcome.BODY) return DoorAttempt(DoorOutcome.BODY, first.body)
        if (first.outcome == DoorOutcome.FAILED) return DoorAttempt(DoorOutcome.FAILED)
        val refreshed = try {
            playbackIdentity.refreshAfterEmpty(identity.deviceId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return DoorAttempt(DoorOutcome.FAILED)
        } ?: return DoorAttempt(DoorOutcome.EMPTY)
        val second = sendAnonymousPlaybackOnce(refreshed, recovery.bodies.anonymous)
        return DoorAttempt(second.outcome, second.body)
    }

    private suspend fun sendAnonymousPlaybackOnce(
        device: FanqiePlaybackDevice,
        compressed: ByteArray
    ): DoorAttempt {
        val identity = FanqieV5Signer.AnonymousV5Identity(
            deviceId = device.deviceId,
            installId = device.installId,
            cdid = device.cdid,
            egdi = device.egdi
        )
        val outcome = sendRequestWithTransientRetry("POST", compressed, authIsDeviceFailure = true) {
            FanqieV5Signer.signAnonymousPlaybackV5(
                base = ANONYMOUS_PLAYER_URL,
                compressedBody = compressed,
                identity = identity,
                nowMs = nowMillis()
            )
        }
        return when (outcome) {
            is HttpOutcome.Response -> {
                when {
                    outcome.status != 200 -> DoorAttempt(DoorOutcome.FAILED)
                    outcome.body.isEmpty() -> DoorAttempt(DoorOutcome.EMPTY)
                    else -> DoorAttempt(DoorOutcome.BODY, outcome.body)
                }
            }
            HttpOutcome.AuthFailed, HttpOutcome.Failed -> DoorAttempt(DoorOutcome.FAILED)
        }
    }

    private suspend fun attemptPooledPost(url: String, body: ByteArray): DoorAttempt {
        for (deviceAttempt in 0 until MAX_DEVICE_ATTEMPTS) {
            val dev = try {
                device()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return DoorAttempt(DoorOutcome.FAILED)
            }
            val identity = FanqieV5Signer.V5Identity(
                deviceId = dev.deviceId,
                installId = dev.installId,
                cdid = dev.cdid.ifBlank { dev.openudid }
            )
            val outcome = sendRequestWithTransientRetry("POST", body, authIsDeviceFailure = true) {
                FanqieV5Signer.signPlaybackV5(
                    base = url,
                    compressedBody = body,
                    identity = identity,
                    nowMs = nowMillis()
                )
            }
            when (outcome) {
                is HttpOutcome.Response -> {
                    if (outcome.status != 200) return DoorAttempt(DoorOutcome.FAILED)
                    return if (outcome.body.isEmpty()) {
                        DoorAttempt(DoorOutcome.EMPTY, deviceId = dev.deviceId)
                    } else {
                        DoorAttempt(DoorOutcome.BODY, outcome.body, dev.deviceId)
                    }
                }
                HttpOutcome.AuthFailed -> {
                    try {
                        device(forceFresh = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        return DoorAttempt(DoorOutcome.FAILED)
                    }
                    if (deviceAttempt < MAX_DEVICE_ATTEMPTS - 1) delay(100L)
                }
                HttpOutcome.Failed -> return DoorAttempt(DoorOutcome.FAILED)
            }
        }
        return DoorAttempt(DoorOutcome.FAILED)
    }

    private suspend fun attemptVideoTab(videoId: String): DoorAttempt {
        val extra = listOf(
            "video_id" to videoId,
            "video_id_type" to "0",
            "device_level" to "1",
            "need_all_video_definition" to "1",
            "need_mp4_align" to "0",
            "use_os_player" to "0",
            "video_platform" to "1024",
            "source" to "0",
            "from_video_id" to ""
        )
        val base = VIDEO_HOST_B + VIDEO_TAB_PLAYER_PATH
        for (deviceAttempt in 0 until MAX_DEVICE_ATTEMPTS) {
            val dev = try {
                device()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return DoorAttempt(DoorOutcome.FAILED)
            }
            val identity = FanqieV5Signer.V5Identity(
                deviceId = dev.deviceId,
                installId = dev.installId,
                cdid = dev.cdid.ifBlank { dev.openudid }
            )
            val outcome = sendRequestWithTransientRetry("GET", null, authIsDeviceFailure = true) {
                FanqieV5Signer.signPlaybackV5Get(
                    base = base,
                    extra = extra,
                    identity = identity,
                    nowMs = nowMillis()
                )
            }
            when (outcome) {
                is HttpOutcome.Response -> {
                    if (outcome.status != 200) return DoorAttempt(DoorOutcome.FAILED)
                    if (outcome.body.isEmpty()) {
                        return DoorAttempt(DoorOutcome.EMPTY, deviceId = dev.deviceId)
                    }
                    val shaped = shapeVideoTabResponse(outcome.body)
                        ?: return DoorAttempt(DoorOutcome.FAILED)
                    return DoorAttempt(DoorOutcome.BODY, shaped, dev.deviceId)
                }
                HttpOutcome.AuthFailed -> {
                    try {
                        device(forceFresh = true)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        return DoorAttempt(DoorOutcome.FAILED)
                    }
                    if (deviceAttempt < MAX_DEVICE_ATTEMPTS - 1) delay(100L)
                }
                HttpOutcome.Failed -> return DoorAttempt(DoorOutcome.FAILED)
            }
        }
        return DoorAttempt(DoorOutcome.FAILED)
    }

    /**
     * 与参考 `do_resp_with_transient_retry` 对齐：传输错误、429、5xx 在同设备上
     * 最多重试 2 次（200ms 起翻倍，cap 5s）；401/403 交回调用方换设备。
     */
    private suspend fun sendRequestWithTransientRetry(
        method: String,
        body: ByteArray?,
        authIsDeviceFailure: Boolean,
        build: () -> FanqieV5Signer.V5Request
    ): HttpOutcome {
        var attempt = 0
        var delayMs = TRANSIENT_BACKOFF_MS
        while (true) {
            val signed = try {
                build()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return HttpOutcome.Failed
            }
            val resp = try {
                transport.execute(method, signed.url, signed.headers, body)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            var retryAfterMs: Long? = null
            val transient = if (resp == null) {
                true
            } else {
                when {
                    resp.status == 200 -> return HttpOutcome.Response(
                        resp.status,
                        resp.body,
                        resp.headers
                    )
                    resp.status == 401 || resp.status == 403 ->
                        return if (authIsDeviceFailure) HttpOutcome.AuthFailed
                        else HttpOutcome.Response(resp.status, resp.body, resp.headers)
                    resp.status == 429 || resp.status in 500..599 -> {
                        retryAfterMs = parseRetryAfterMillis(resp.header("retry-after"))
                        true
                    }
                    else -> return HttpOutcome.Response(resp.status, resp.body, resp.headers)
                }
            }
            if (!transient || attempt >= TRANSIENT_RETRIES) return HttpOutcome.Failed
            val pause = retryAfterMs ?: delayMs
            if (pause > 0L) delay(pause)
            delayMs = (delayMs * 2).coerceAtMost(RETRY_AFTER_CAP_MS)
            attempt += 1
        }
    }

    private fun parseRetryAfterMillis(value: String?): Long? {
        val seconds = value?.trim()?.toLongOrNull() ?: return null
        if (seconds < 0L) return null
        return (seconds * 1000L).coerceAtMost(RETRY_AFTER_CAP_MS)
    }

    private fun shapeVideoTabResponse(raw: ByteArray): ByteArray? {
        val root = parseJsonObject(raw.toString(Charsets.UTF_8)) ?: return null
        val codeElement = root["code"] ?: root["Code"]
        val code = (codeElement as? JsonPrimitive)
            ?.takeIf { it !is JsonNull }
            ?.contentOrNull?.trim()?.toLongOrNull()
        if (code != null && code != 0L) return null
        val data = root["data"] ?: return null
        return buildJsonObject { put("data", data) }
            .toString().toByteArray(Charsets.UTF_8)
    }

    private fun upstreamResponseIsFailure(root: JsonObject): Boolean {
        val success = root["success"]
        if (success is JsonPrimitive && success !is JsonNull &&
            success.contentOrNull?.trim()?.lowercase() == "false"
        ) return true
        if (upstreamCodeIsFailure(root["code"]) || upstreamCodeIsFailure(root["Code"])) return true
        val base = root["BaseResp"] as? JsonObject ?: return false
        return upstreamCodeIsFailure(base["code"]) ||
            upstreamCodeIsFailure(base["Code"]) ||
            upstreamCodeIsFailure(base["StatusCode"])
    }

    private fun upstreamCodeIsFailure(element: JsonElement?): Boolean {
        val primitive = element as? JsonPrimitive ?: return false
        if (primitive is JsonNull) return false
        val code = primitive.contentOrNull?.trim()?.toLongOrNull() ?: return false
        return code != 0L && code != 200L
    }

    private fun playbackPlan(now: Long): List<PlaybackRoute> = synchronized(playbackStateLock) {
        val available = PLAYBACK_ROUTES.filter { healthFor(it).blockedUntilMs <= now }
        if (available.isNotEmpty()) {
            available.sortedByDescending { healthFor(it).lastSuccessMs ?: Long.MIN_VALUE }
        } else {
            PLAYBACK_ROUTES.sortedBy { healthFor(it).blockedUntilMs }
        }
    }

    private fun healthFor(route: PlaybackRoute): PlaybackHealth =
        playbackHealth.getOrPut(route) { PlaybackHealth() }

    private fun playbackParked(route: PlaybackRoute, now: Long): Boolean =
        synchronized(playbackStateLock) { healthFor(route).blockedUntilMs > now }

    private fun playbackExhausted(now: Long): Boolean = synchronized(playbackStateLock) {
        PLAYBACK_ROUTES.all { route ->
            val health = playbackHealth[route]
            health != null && health.empty && health.blockedUntilMs > now
        }
    }

    private fun playbackSuccess(route: PlaybackRoute, now: Long) {
        synchronized(playbackStateLock) {
            val health = healthFor(route)
            health.lastSuccessMs = now
            health.blockedUntilMs = 0L
            health.empty = false
        }
    }

    private fun playbackFailed(route: PlaybackRoute, now: Long, empty: Boolean) {
        synchronized(playbackStateLock) {
            val health = healthFor(route)
            health.blockedUntilMs = now + if (empty) EMPTY_COOLDOWN_MS else ERROR_COOLDOWN_MS
            health.empty = empty
        }
    }

    private fun playbackNoteRound(allEmpty: Boolean) {
        synchronized(playbackStateLock) {
            playbackEmptyRounds = if (allEmpty) playbackEmptyRounds + 1 else 0
        }
    }

    private fun playbackRotationPaced(now: Long): Boolean = synchronized(playbackStateLock) {
        val cooldown = if (playbackRotateResult == false) {
            ROTATE_COOLDOWN_FAILED_MS
        } else {
            ROTATE_COOLDOWN_SETTLED_MS
        }
        val last = playbackLastRotateMs ?: return@synchronized true
        now - last >= cooldown
    }

    private fun playbackRotateDue(now: Long): Boolean = synchronized(playbackStateLock) {
        playbackEmptyRounds >= EMPTY_ROTATE_ROUNDS && playbackRotationPaced(now)
    }

    private fun playbackNoteRotate(now: Long, registered: Boolean) {
        synchronized(playbackStateLock) {
            playbackLastRotateMs = now
            playbackRotateResult = registered
            if (registered) playbackRotations += 1
        }
    }

    private fun playbackEmptyRoundsSnapshot(): Int =
        synchronized(playbackStateLock) { playbackEmptyRounds }

    private fun playbackRotationsSnapshot(): Int =
        synchronized(playbackStateLock) { playbackRotations }

    companion object {
        const val DEFAULT_UA =
            "com.dragon.read/66732 (Linux; U; Android 10; zh_CN; Pixel 4 XL; Build/QD1.190821.007;tt-ok/3.12.13.4-tiktok)"

        private const val READING_SEARCH_SUFFIX =
            "&tab_name=store&pad_column_cover=0&is_first_enter_search=false&iid={install_id}" +
                "&device_id={device_id}&ac=wifi&channel=xiaomi_1967_64&aid=1967&app_name=novelapp" +
                "&version_code=65132&version_name=6.5.1.32&device_platform=android&os=android&ssmix=a" +
                "&device_type=FRD-AL10&device_brand=honor&language=zh&os_api=28&os_version=9" +
                "&manifest_version_code=65132&resolution=1080%2A1920&dpi=480&update_version_code=65132" +
                "&pv_player=65132&gender=2&need_personal_recommend=1&player_so_load=1" +
                "&is_android_pad_screen=0&host_abi=arm64-v8a&dragon_device_type=phone" +
                "&rom_version=FRD-AL10%2B8.0.0.556%28C00%29&compliance_status=0"

        private const val BOOK_DETAIL_LEGACY_SUFFIX =
            "&aid=1967&app_name=novelapp&channel=xiaomi_1967_64&version_code=65132" +
                "&version_name=6.5.1.32&device_platform=android&os=android&device_id={device_id}" +
                "&iid={install_id}&ssmix=a&device_type=FRD-AL10&device_brand=honor&language=zh" +
                "&os_api=28&os_version=9&manifest_version_code=65132&resolution=1080*1920&dpi=480" +
                "&update_version_code=65132&pv_player=65132&ac=wifi&host_abi=arm64-v8a" +
                "&dragon_device_type=phone&rom_version=FRD-AL10%2B8.0.0.556%28C00%29&compliance_status=0"

        private const val DIRECTORY_QUERY_SUFFIX =
            "&book_info_md5=&need_version=true&device_id={device_id}&ac=wifi&channel=xiaomi_1967_64" +
                "&aid=1967&app_name=novelapp&version_code=65132&version_name=6.5.1.32" +
                "&device_platform=android&os=android&ssmix=a&device_type=FRD-AL10&device_brand=honor" +
                "&language=zh&os_api=28&os_version=9&manifest_version_code=65132" +
                "&resolution=1080*1920&dpi=480&update_version_code=65132&pv_player=65132" +
                "&=&need_personal_recommend=1&player_so_load=1&is_android_pad_screen=0" +
                "&host_abi=arm64-v8a&dragon_device_type=phone" +
                "&rom_version=FRD-AL10+8.0.0.556%28C00%29&compliance_status=0"
    }
}
