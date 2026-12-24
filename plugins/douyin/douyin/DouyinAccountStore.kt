package com.dsh.vbz.plugin.douyin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地账号抓取结果的落盘（应用私有目录，不进入备份）。
 */
object DouyinAccountStore {
    private val prettyJson = Json { prettyPrint = true; ignoreUnknownKeys = true }
    private val invalidChars = Regex("[\\\\/:*?\"<>|\\r\\n\\t]+")

    fun safeFolderName(raw: String?, limit: Int = 60): String {
        val cleaned = invalidChars.replace(raw.orEmpty(), "_").trim().trim('.', '_', ' ')
        return cleaned.take(limit).ifBlank { "account" }
    }

    fun accountDirectory(accountsRoot: File, nickname: String?, secUid: String?): File {
        val suffix = secUid?.takeIf { it.isNotBlank() }?.takeLast(8) ?: "unknown"
        return File(accountsRoot, "${safeFolderName(nickname)}_$suffix")
    }

    fun writeScrape(
        accountsRoot: File,
        profileUrl: String,
        meta: DouyinProfileMeta,
        pages: List<DouyinCapturedPage>,
        parsed: DouyinParsedPosts,
    ): File {
        val dir = accountDirectory(accountsRoot, meta.nickname, meta.secUid)
        dir.mkdirs()
        val pagesDir = File(dir, "pages")
        pagesDir.mkdirs()
        pagesDir.listFiles()?.forEach { it.delete() }

        var pageNo = 0
        for (page in pages) {
            if (page.body.isBlank()) continue
            pageNo += 1
            val pagePayload = buildJsonObject {
                put("url", page.url)
                put("body", page.body)
            }
            File(pagesDir, "page_${pageNo.toString().padStart(2, '0')}.json").writeText(
                prettyJson.encodeToString(JsonObject.serializer(), pagePayload),
                Charsets.UTF_8,
            )
        }

        val awemeItems = ArrayList<JsonElement>()
        val seenIds = HashSet<String>()
        for (page in pages) {
            val root = runCatching { Json.parseToJsonElement(page.body) }.getOrNull() as? JsonObject
                ?: continue
            val list = root["aweme_list"] as? JsonArray ?: continue
            for (item in list) {
                val obj = item as? JsonObject ?: continue
                val id = (obj["aweme_id"] as? JsonPrimitive)?.content ?: continue
                if (seenIds.add(id)) awemeItems.add(item)
            }
        }
        File(dir, "logged_posts_all.json").writeText(
            JsonArray(awemeItems).toString(),
            Charsets.UTF_8,
        )

        val profile = buildJsonObject {
            putNullable("sec_uid", meta.secUid)
            putNullable("nickname", meta.nickname)
            putNullable("title", meta.title)
            putNullable("douyin_id", meta.douyinId)
            put("profile_url", profileUrl)
            put("captured_at", SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
            if (meta.uiWorksCount != null) put("ui_works_count", meta.uiWorksCount) else put("ui_works_count", JsonNull)
            put("api_posts", parsed.posts.size)
            put("image_posts", parsed.posts.count { it.isImagePost })
            put("video_posts", parsed.posts.count { !it.isImagePost })
            put("total_images", parsed.posts.sumOf { it.images.size })
            put("api_pages", parsed.pages)
            if (parsed.hasMoreFinal != null) put("api_has_more_final", parsed.hasMoreFinal) else put("api_has_more_final", JsonNull)
        }
        File(dir, "profile.json").writeText(
            prettyJson.encodeToString(JsonObject.serializer(), profile),
            Charsets.UTF_8,
        )
        return dir
    }

    fun writeSelection(accountDir: File, result: DouyinSelectionResult) {
        accountDir.mkdirs()
        val element = runCatching { Json.parseToJsonElement(buildSelectionJson(result)) }.getOrNull()
        val text = if (element != null) {
            prettyJson.encodeToString(JsonElement.serializer(), element)
        } else {
            buildSelectionJson(result)
        }
        File(accountDir, "selected_works.json").writeText(text, Charsets.UTF_8)
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putNullable(key: String, value: String?) {
        if (value == null) put(key, JsonNull) else put(key, value)
    }
}
