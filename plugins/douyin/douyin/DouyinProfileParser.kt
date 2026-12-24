package com.dsh.vbz.plugin.douyin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import java.util.Locale

data class DouyinCapturedPage(val url: String, val body: String)

data class DouyinImageAsset(val urls: List<String>)

data class DouyinVideoAsset(
    val playUrls: List<String>,
    val bitRate: Long,
    val coverCandidates: List<String>,
)

data class DouyinPost(
    val awemeId: String,
    val desc: String,
    val isTop: Boolean,
    val images: List<DouyinImageAsset>,
    val video: DouyinVideoAsset?,
) {
    val isImagePost: Boolean get() = images.isNotEmpty()

    fun coverCandidates(): List<String> =
        if (images.isNotEmpty()) images.first().urls else video?.coverCandidates.orEmpty()
}

data class DouyinParsedPosts(
    val posts: List<DouyinPost>,
    val pages: Int,
    val hasMoreFinal: Boolean?,
)

data class DouyinPageMeta(
    val title: String = "",
    val url: String = "",
    val bodyText: String = "",
)

data class DouyinProfileMeta(
    val secUid: String?,
    val nickname: String?,
    val douyinId: String?,
    val uiWorksCount: Int?,
    val title: String?,
)

/**
 * 解析 WebView 从抖音官方页面采集到的 `aweme/post` 响应。
 * 规则对齐 `douyin-profile-batch/tools/douyin_pipeline.py` 的媒体地址筛选。
 */
object DouyinProfileParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val titleSuffix = Regex("的抖音\\s*-\\s*抖音$")
    private val douyinIdRegex = Regex("抖音号[：:]\\s*([^\\s]+)")
    private val worksCountRegex = Regex("作品\\s*(\\d+)")

    fun parseCapturedPages(pages: List<DouyinCapturedPage>): DouyinParsedPosts {
        val seenPageSignatures = HashSet<String>()
        val seenIds = HashSet<String>()
        val posts = ArrayList<DouyinPost>()
        var pageCount = 0
        var hasMoreFinal: Boolean? = null

        for (page in pages) {
            val root = runCatching { json.parseToJsonElement(page.body) }.getOrNull() as? JsonObject
                ?: continue
            val list = root["aweme_list"] as? JsonArray ?: continue
            val ids = list.mapNotNull { (it as? JsonObject)?.stringValue("aweme_id") }
                .joinToString(",")
            val hasMore = root.booleanOrInt("has_more")
            val cursor = root.stringValue("max_cursor") ?: ""
            val signature = "${page.url}|$cursor|$hasMore|$ids"
            if (!seenPageSignatures.add(signature)) continue
            pageCount += 1
            if (hasMore != null) hasMoreFinal = hasMore
            for (item in list) {
                val post = parsePost(item) ?: continue
                if (seenIds.add(post.awemeId)) posts.add(post)
            }
        }
        return DouyinParsedPosts(
            posts = posts,
            pages = pageCount,
            hasMoreFinal = hasMoreFinal,
        )
    }

    fun parsePost(element: JsonElement): DouyinPost? {
        val obj = element as? JsonObject ?: return null
        val awemeId = obj.stringValue("aweme_id")?.takeIf { it.isNotBlank() } ?: return null
        val desc = obj.stringValue("desc").orEmpty()
        val isTop = obj.booleanOrInt("is_top") == true
        val imageElements = (obj["images"] as? JsonArray)
            ?.mapNotNull { it as? JsonObject }
            ?.map { image -> DouyinImageAsset(candidateImageUrls(image)) }
            .orEmpty()
        val video = (obj["video"] as? JsonObject)?.let { parseVideoAsset(it) }
        return DouyinPost(
            awemeId = awemeId,
            desc = desc,
            isTop = isTop,
            images = imageElements,
            video = video,
        )
    }

    fun parsePageMeta(rawJson: String?): DouyinPageMeta {
        if (rawJson.isNullOrBlank()) return DouyinPageMeta()
        val root = runCatching { json.parseToJsonElement(rawJson) }.getOrNull() as? JsonObject
            ?: return DouyinPageMeta()
        return DouyinPageMeta(
            title = root.stringValue("title").orEmpty(),
            url = root.stringValue("url").orEmpty(),
            bodyText = root.stringValue("body").orEmpty(),
        )
    }

    fun parseProfileMeta(meta: DouyinPageMeta, entryUrl: String? = null): DouyinProfileMeta {
        val secUid = DouyinWebPolicy.secUidFromUrl(meta.url)
            ?: DouyinWebPolicy.secUidFromUrl(entryUrl)
        val nickname = meta.title.replace(titleSuffix, "").trim().takeIf { it.isNotBlank() }
        val douyinId = douyinIdRegex.find(meta.bodyText)?.groupValues?.getOrNull(1)
        val uiWorksCount = worksCountRegex.find(meta.bodyText)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return DouyinProfileMeta(
            secUid = secUid,
            nickname = nickname,
            douyinId = douyinId,
            uiWorksCount = uiWorksCount,
            title = meta.title.takeIf { it.isNotBlank() },
        )
    }

    fun candidateImageUrls(image: JsonObject): List<String> {
        val result = LinkedHashSet<String>()
        for (key in listOf("watermark_free_download_url_list", "url_list")) {
            for (url in stringList(image[key])) {
                val lower = url.lowercase(Locale.ROOT)
                if (lower.contains("tplv-dy-water") || lower.contains("watermark")) continue
                result.add(url)
            }
        }
        return result.toList()
    }

    private fun parseVideoAsset(video: JsonObject): DouyinVideoAsset {
        var bestBitRate = -1L
        var bestUrls: List<String> = emptyList()
        val rateElements = video["bit_rate"] as? JsonArray
        if (rateElements != null) {
            for (element in rateElements) {
                val rateObj = element as? JsonObject ?: continue
                val playAddr = rateObj["play_addr"] as? JsonObject ?: continue
                val urls = stringList(playAddr["url_list"])
                if (urls.isEmpty()) continue
                val bitRate = rateObj.longValue("bit_rate") ?: 0L
                if (bestBitRate < 0 || bitRate > bestBitRate) {
                    bestBitRate = bitRate
                    bestUrls = urls
                }
            }
        }
        if (bestUrls.isEmpty()) {
            bestUrls = stringList((video["play_addr"] as? JsonObject)?.get("url_list"))
            bestBitRate = 0L
        }
        return DouyinVideoAsset(
            playUrls = bestUrls,
            bitRate = maxOf(bestBitRate, 0L),
            coverCandidates = coverCandidatesFromVideo(video),
        )
    }

    private fun coverCandidatesFromVideo(video: JsonObject): List<String> {
        val cover = video["cover"] as? JsonObject
        val urls = stringList(cover?.get("url_list"))
        if (urls.isNotEmpty()) {
            val preferred = urls.filter { it.contains("/obj/") }
            val rest = urls.filter { it !in preferred && !it.contains("tplv-dy-cropcenter") }
            val low = urls.filter { it !in preferred && it !in rest }
            return preferred + rest + low
        }
        for (key in listOf("origin_cover", "raw_cover", "dynamic_cover", "cover")) {
            val list = stringList((video[key] as? JsonObject)?.get("url_list"))
            if (list.isNotEmpty()) return list
        }
        return emptyList()
    }

    private fun stringList(element: JsonElement?): List<String> =
        (element as? JsonArray)?.mapNotNull { item ->
            val primitive = item as? JsonPrimitive ?: return@mapNotNull null
            if (!primitive.isString) return@mapNotNull null
            primitive.content.takeIf { it.isNotBlank() }
        }.orEmpty()

    private fun JsonObject.stringValue(key: String): String? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        return primitive.content
    }

    private fun JsonObject.longValue(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.booleanOrInt(key: String): Boolean? {
        val primitive = this[key] as? JsonPrimitive ?: return null
        primitive.booleanOrNull?.let { return it }
        return primitive.longOrNull?.let { it != 0L }
    }
}
