package com.dsh.vbz.plugin.fanqie.native

import com.dsh.vbz.plugin.fanqie.protocol.FanqieCrypto
import com.dsh.vbz.plugin.fanqie.protocol.FanqiePlaybackKeys
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull

internal object FanqieNativeMediaParsers {
    private val imageTag = Regex("(?is)<img\\b[^>]*>")
    private val srcAttr = Regex("(?is)src\\s*=\\s*[\"']([^\"']+)[\"']")
    private val hex32 = Regex("[0-9a-fA-F]{32}")
    private val hex64 = Regex("[0-9a-fA-F]{64}")

    fun htmlUnescape(input: String): String = input
        .replace("&quot;", "\"")
        .replace("&#34;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&amp;", "&")

    fun parseMangaPages(content: String, secretKey: String): List<FanqieMangaPage> {
        val candidates = ArrayList<String>()
        candidates += content
        if (secretKey.isNotBlank()) {
            runCatching {
                FanqieCrypto.decryptUpstream(content, secretKey).toString(Charsets.UTF_8)
            }.getOrNull()?.let(candidates::add)
        }
        for (candidate in candidates) {
            pagesFromPayload(candidate)?.takeIf { it.isNotEmpty() }?.let { return it }
            pagesFromHtml(candidate).takeIf { it.isNotEmpty() }?.let { return it }
        }
        return emptyList()
    }

    private fun pagesFromPayload(text: String): List<FanqieMangaPage>? {
        val raw = htmlUnescape(text).trim()
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val obj = parseJsonObject(raw.substring(start, end + 1)) ?: return null
        val encryptedKey = obj.str("encrypt_key").takeIf { hex64.matches(it) }
        val picInfos = obj["picInfos"] as? JsonArray
        if (encryptedKey != null && picInfos != null && picInfos.isNotEmpty()) {
            val pages = ArrayList<FanqieMangaPage>()
            for (element in picInfos) {
                val item = element as? JsonObject ?: continue
                val url = item.str("picUrl", "pic_url", "url").let(::normalizeMangaUrl)
                if (url == null) continue
                pages += FanqieMangaPage(pages.size, url, encryptedKey.lowercase())
            }
            if (pages.isNotEmpty()) return pages
        }
        val materials = obj["materials"] as? JsonObject ?: return null
        val urls = ArrayList<String>()
        val skeleton = obj["skeleton"] as? JsonObject
        val skeletonData = skeleton?.get("data") as? JsonArray
        if (skeletonData != null) {
            for (element in skeletonData) {
                val item = element as? JsonObject ?: continue
                val info = item.str("elementInfo")
                appendMaterialUrl(materials, info, urls)
            }
        }
        if (urls.isEmpty()) {
            for (key in materials.keys.sorted()) appendMaterialUrl(materials, key, urls)
        }
        return urls.mapIndexed { index, url -> FanqieMangaPage(index, url, null) }
            .takeIf { it.isNotEmpty() }
    }

    private fun appendMaterialUrl(
        materials: JsonObject,
        key: String,
        out: MutableList<String>
    ) {
        val material = materials[key] as? JsonObject ?: return
        if (material.str("type") != "img") return
        val data = material["data"] as? JsonObject ?: return
        val uri = data.str("web_uri", "encrypt_web_uri")
        val url = normalizeMangaUrl(uri) ?: return
        if (url !in out) out += url
    }

    private fun pagesFromHtml(text: String): List<FanqieMangaPage> {
        val pages = ArrayList<FanqieMangaPage>()
        for (tag in imageTag.findAll(text)) {
            val src = srcAttr.find(tag.value)?.groupValues?.getOrNull(1) ?: continue
            val url = normalizeMangaUrl(src) ?: continue
            pages += FanqieMangaPage(pages.size, url, null)
        }
        return pages
    }

    fun normalizeMangaUrl(raw: String): String? {
        val value = htmlUnescape(raw.trim())
        if (value.isEmpty()) return null
        val url = when {
            value.startsWith("http://") || value.startsWith("https://") -> value
            value.startsWith("//") -> "https:$value"
            else -> "https://p3-novel.byteimg.com/origin/" + value.trimStart('/')
        }
        return url.takeIf { FanqieNativeHosts.isOfficialMediaUrl(it) }
    }

    fun parsePlayinfo(body: String, itemId: String): FanqieAudioStream? {
        val root = parseJsonObject(body) ?: return null
        val code = root.int("code")
        if (code != null && code != 0 && code != 200) return null
        val rows = when (val data = root["data"]) {
            is JsonArray -> data.mapNotNull { it as? JsonObject }
            is JsonObject -> listOf(data)
            else -> return null
        }
        val row = rows.firstOrNull { it.str("item_id", "itemId") == itemId } ?: rows.firstOrNull()
            ?: return null
        val rowCode = row.int("code")
        if ((rowCode != null && rowCode != 0 && rowCode != 200) || row.bool("success") == false && row["success"] is JsonPrimitive && (row["success"] as JsonPrimitive).contentOrNull == "false") {
            return null
        }
        val model = (row["video_model"] as? JsonObject)
            ?: row.str("video_model").takeIf { it.isNotBlank() }?.let(::parseJsonObject)
        if (model != null) {
            if (model.str("media_type").isNotBlank() && model.str("media_type") != "audio") return null
            val status = model.int("status")
            if (status != null && status != 10) return null
            for (stream in videoEntries(model)) {
                val url = streamUrl(stream) ?: continue
                val key = streamKey(stream)
                return FanqieAudioStream(url, key, model.double("video_duration"))
            }
        }
        val directUrl = streamUrl(row) ?: return null
        return FanqieAudioStream(
            url = directUrl,
            keyHex = streamKey(row),
            durationSeconds = row.double("video_duration")
        )
    }

    private fun videoEntries(model: JsonObject): List<JsonObject> {
        val list = model["video_list"] ?: return emptyList()
        val out = ArrayList<JsonObject>()
        fun add(element: JsonElement?) {
            when (element) {
                is JsonObject -> out += element
                is JsonArray -> element.forEach { if (it is JsonObject) out += it }
                else -> Unit
            }
        }
        when (list) {
            is JsonArray -> list.forEach { add(it) }
            is JsonObject -> for (value in list.values) add(value)
            else -> Unit
        }
        return out
    }

    private fun hasVideoEntries(model: JsonObject): Boolean {
        val list = model["video_list"] ?: return false
        return when (list) {
            is JsonArray -> list.isNotEmpty()
            is JsonObject -> list.isNotEmpty()
            else -> false
        }
    }

    private fun streamUrl(stream: JsonObject): String? {
        for (field in listOf("main_url", "backup_url")) {
            val value = stream.str(field)
            if (value.isBlank()) continue
            val url = unwrapUrl(value) ?: continue
            if (FanqieNativeHosts.isOfficialMediaUrl(url)) return url
        }
        return null
    }

    fun unwrapUrl(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        if (value.startsWith("http://") || value.startsWith("https://")) return value
        val decoded = runCatching { FanqieCrypto.base64Decode(value) }.getOrNull() ?: return null
        val text = decoded.toString(Charsets.UTF_8).trim()
        if (text.startsWith("http://") || text.startsWith("https://")) return text
        return null
    }

    private fun truthy(obj: JsonObject?, vararg keys: String): Boolean {
        if (obj == null) return false
        for (key in keys) {
            val primitive = obj[key] as? JsonPrimitive ?: continue
            primitive.booleanOrNull?.let { return it }
            val text = primitive.contentOrNull?.trim()?.lowercase().orEmpty()
            if (text == "true" || text == "1") return true
            if (text == "false" || text == "0") return false
        }
        return false
    }

    private fun streamKey(container: JsonObject): String? {
        val info = container["encrypt_info"] as? JsonObject
        val encrypted = if (info != null) {
            truthy(info, "encrypt", "is_encrypt", "isEncrypt") ||
                truthy(container, "is_encrypt", "isEncrypt", "encrypt")
        } else {
            truthy(container, "is_encrypt", "isEncrypt", "encrypt")
        }
        if (!encrypted) return null
        val method = info?.str("encryption_method", "encryptionMethod").orEmpty()
            .ifBlank { container.str("encryption_method", "encryptionMethod") }
        if (method.isNotBlank() && !method.equals("cenc-aes-ctr", ignoreCase = true)) {
            throw FanqieMediaProtectedException("该媒体流使用了暂不支持的加密方式：$method")
        }
        val keyCandidates = listOf(
            info?.str("key_hex", "keyHex").orEmpty(),
            container.str("key_hex", "keyHex"),
            info?.str("encryption_key", "encryptionKey").orEmpty(),
            container.str("encryption_key", "encryptionKey")
        )
        for (candidate in keyCandidates) {
            normalizeContentKey(candidate)?.let { return it }
        }
        val spade = info?.str("spade_a").orEmpty().ifBlank { container.str("spade_a") }
        if (spade.isNotBlank()) {
            return FanqiePlaybackKeys.deriveSpadeContentKey(spade)?.let {
                FanqieCrypto.bytesToHex(it)
            }
        }
        throw FanqieMediaProtectedException("该媒体流受内容加密保护，但未取得解密密钥。")
    }

    private fun normalizeContentKey(raw: String): String? {
        var value = raw.trim()
        if (value.isEmpty()) return null
        if (value.startsWith("0x", ignoreCase = true)) value = value.substring(2)
        if (hex32.matches(value)) return value.lowercase()
        if (hex64.matches(value)) return null
        val cleaned = value.filterNot { it == '\r' || it == '\n' }
        val pad = (4 - cleaned.length % 4) % 4
        val decoded = runCatching { FanqieCrypto.base64Decode(cleaned + "=".repeat(pad)) }
            .getOrNull() ?: return null
        if (decoded.size == 16) return FanqieCrypto.bytesToHex(decoded)
        if (decoded.size == 32) {
            val text = decoded.toString(Charsets.UTF_8).trim()
            if (hex32.matches(text)) return text.lowercase()
        }
        return null
    }

    fun parseVideoModels(body: String, videoId: String): List<JsonObject> {
        val root = parseJsonObject(body) ?: return emptyList()
        val code = root.int("code")
        if (code != null && code != 0 && code != 200) return emptyList()
        val data = root["data"] as? JsonObject ?: return emptyList()
        val rootSeed = (data["key_seed"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val out = ArrayList<JsonObject>()
        fun withRootSeed(model: JsonObject): JsonObject {
            if (rootSeed.isBlank() || model.str("key_seed").isNotBlank()) return model
            return buildJsonObject {
                for ((k, v) in model) put(k, v)
                put("key_seed", JsonPrimitive(rootSeed))
            }
        }
        fun addModel(element: JsonElement?) {
            when (element) {
                is JsonObject -> {
                    val nested = element["video_model"]
                    when (nested) {
                        is JsonObject -> out += withRootSeed(nested)
                        is JsonPrimitive -> parseJsonObject(nested.contentOrNull.orEmpty())
                            ?.let { out += withRootSeed(it) }
                        else -> if (hasVideoEntries(element)) out += withRootSeed(element)
                    }
                }
                is JsonPrimitive -> parseJsonObject(element.contentOrNull.orEmpty())
                    ?.let { out += withRootSeed(it) }
                else -> Unit
            }
        }
        val group1004 = data["1004"] as? JsonObject
        group1004?.get(videoId)?.let { addModel(it) }
        if (out.isEmpty()) data[videoId]?.let { addModel(it) }
        if (out.isEmpty()) {
            for (value in data.values) {
                val group = value as? JsonObject ?: continue
                group[videoId]?.let { addModel(it) }
                if (out.isNotEmpty()) break
            }
        }
        if (out.isEmpty()) addModel(data["video_model"])
        if (out.isEmpty()) {
            for (value in data.values) {
                val group = value as? JsonObject ?: continue
                addModel(group)
                if (out.isNotEmpty()) break
            }
        }
        if (out.isEmpty()) {
            val legacyMap = data["video_info_list_map"] as? JsonObject
            val entries = legacyMap?.get(videoId) as? JsonArray
            val first = entries?.firstOrNull() as? JsonObject
            if (first != null) {
                val playInfo = first["play_info_list"]
                if (playInfo is JsonArray && playInfo.isNotEmpty()) {
                    out += withRootSeed(
                        buildJsonObject {
                            put("video_list", playInfo)
                            first.str("key_seed").takeIf { it.isNotBlank() }?.let {
                                put("key_seed", JsonPrimitive(it))
                            }
                        }
                    )
                } else if (hasVideoEntries(first)) {
                    out += withRootSeed(first)
                }
            }
        }
        return out
    }

    fun extractVideoStream(models: List<JsonObject>): FanqieVideoStream? {
        var encryptedCandidate: FanqieVideoStream? = null
        for (model in models) {
            val keySeed = model.str("key_seed").takeIf { it.isNotBlank() }
                ?.let { FanqiePlaybackKeys.decodeKeySeed(it) }
            for (info in videoEntries(model)) {
                var encrypted: Boolean? = null
                var key: String? = null
                var done = false
                for (field in listOf("main_url", "backup_url", "backup_url_1", "play_url")) {
                    val rawUrl = info.str(field)
                    if (rawUrl.isBlank()) continue
                    val url = resolveMediaUrl(rawUrl, keySeed) ?: continue
                    if (!FanqieNativeHosts.isOfficialMediaUrl(url)) continue
                    val enc = encrypted ?: isEncrypted(info).also { encrypted = it }
                    val contentKey: String? = if (enc) {
                        if (key == null) key = runCatching { streamKey(info) }.getOrNull()
                        key
                    } else null
                    val stream = FanqieVideoStream(url, contentKey, enc)
                    if (!enc) return stream
                    if (encryptedCandidate == null) encryptedCandidate = stream
                    done = true
                    break
                }
                if (done) continue
            }
        }
        return encryptedCandidate
    }

    private fun resolveMediaUrl(raw: String, keySeed: ByteArray?): String? {
        var value = raw.trim()
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            val decoded = decodeBase64Lenient(value)
            if (decoded != null && (decoded.startsWith("http://") || decoded.startsWith("https://"))) {
                value = decoded
            }
        }
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            value = keySeed?.let { FanqiePlaybackKeys.decryptSpadeUrl(raw, it) }.orEmpty()
        }
        return value.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    }

    private fun decodeBase64Lenient(value: String): String? {
        val cleaned = value.filterNot { it == '\r' || it == '\n' }
        val pad = (4 - cleaned.length % 4) % 4
        return runCatching { FanqieCrypto.base64Decode(cleaned + "=".repeat(pad)) }
            .getOrNull()?.toString(Charsets.UTF_8)
    }

    private fun isEncrypted(info: JsonObject): Boolean {
        val encryptInfo = info["encrypt_info"] as? JsonObject
        return truthy(encryptInfo, "encrypt", "is_encrypt", "isEncrypt") ||
            truthy(info, "encrypt", "is_encrypt", "isEncrypt")
    }
}
