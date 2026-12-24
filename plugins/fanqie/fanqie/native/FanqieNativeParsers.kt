package com.dsh.vbz.plugin.fanqie.native

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.booleanOrNull

internal val nativeJson = Json { ignoreUnknownKeys = true; isLenient = true }

internal fun parseJsonObject(text: String): JsonObject? = runCatching {
    nativeJson.parseToJsonElement(text.trim()) as? JsonObject
}.getOrNull()

internal fun JsonObject.str(vararg keys: String): String {
    for (key in keys) {
        val element = this[key] ?: continue
        when (element) {
            is JsonPrimitive -> {
                val value = element.contentOrNull?.trim().orEmpty()
                if (value.isNotEmpty()) return value
            }
            is JsonObject -> {
                val nested = nestedText(element)
                if (nested.isNotEmpty()) return nested
            }
            else -> Unit
        }
    }
    return ""
}

internal fun nestedText(obj: JsonObject): String {
    for (key in listOf("text", "title", "name", "content", "value", "url", "uri", "src")) {
        val element = obj[key] ?: continue
        if (element is JsonPrimitive) {
            val value = element.contentOrNull?.trim().orEmpty()
            if (value.isNotEmpty()) return value
        }
    }
    return ""
}

internal fun JsonObject.int(vararg keys: String): Int? {
    for (key in keys) {
        val value = this[key] as? JsonPrimitive ?: continue
        value.intOrNull?.let { return it }
        value.contentOrNull?.trim()?.toIntOrNull()?.let { return it }
    }
    return null
}

internal fun JsonObject.bool(vararg keys: String): Boolean {
    for (key in keys) {
        val value = this[key] as? JsonPrimitive ?: continue
        value.booleanOrNull?.let { return it }
    }
    return false
}

internal fun JsonObject.double(vararg keys: String): Double? {
    for (key in keys) {
        val value = this[key] as? JsonPrimitive ?: continue
        value.contentOrNull?.trim()?.toDoubleOrNull()?.let { return it }
    }
    return null
}

internal object FanqieNativeParsers {
    fun parseSearch(body: String, tabType: String, offset: String): FanqieNativeSearchPage {
        val root = parseJsonObject(body) ?: return FanqieNativeSearchPage(emptyList())
        // 线上接口把 search_tabs 放在顶层；旧夹具/部分版本放在 data 下，两者兼容。
        val data = root["data"] as? JsonObject ?: root
        val tabs = data["search_tabs"] as? JsonArray ?: return FanqieNativeSearchPage(emptyList())
        val requested = tabType.toIntOrNull()
        val tab = tabs.mapNotNull { it as? JsonObject }.firstOrNull { candidate ->
            (candidate.int("tab_type") == requested) ||
                (candidate["tab_type"] == null && requested != null &&
                    candidate.str("title") == tabTitle(requested))
        } ?: return FanqieNativeSearchPage(emptyList())
        val rows = tab["data"] as? JsonArray ?: JsonArray(emptyList())
        val items = ArrayList<FanqieNativeSearchItem>()
        for (element in rows) {
            val row = element as? JsonObject ?: continue
            val videoData = row["video_data"]
            if (videoData is JsonArray && videoData.isNotEmpty()) {
                for (child in videoData) {
                    val childObj = child as? JsonObject ?: continue
                    val merged = mergeObjects(row, childObj)
                    parseSearchItem(merged, tabType)?.let(items::add)
                }
                continue
            }
            val bookData = row["book_data"]
            if (bookData is JsonArray && bookData.isNotEmpty()) {
                var before = items.size
                for (child in bookData) {
                    val book = child as? JsonObject ?: continue
                    val merged = mergeObjects(row, book).let { m ->
                        val map = LinkedHashMap<String, JsonElement>(m)
                        map["book_data"] = book
                        JsonObject(map)
                    }
                    parseSearchItem(merged, tabType)?.let(items::add)
                }
                if (items.size == before) parseSearchItem(row, tabType)?.let(items::add)
                continue
            }
            parseSearchItem(row, tabType)?.let(items::add)
        }
        val hasMore = (tab["has_more"] as? JsonPrimitive)?.booleanOrNull
            ?: (tab["has_more"] == null)
        val nextOffset = tab.str("next_offset").ifBlank { null }
        val validNext = if (hasMore && nextOffset != null && nextOffset != offset) nextOffset else null
        return FanqieNativeSearchPage(items.distinctBy { it.id }, validNext)
    }

    private fun tabTitle(tabType: Int): String = when (tabType) {
        1 -> "综合"
        3 -> "书籍"
        11 -> "短剧"
        8 -> "漫画"
        2 -> "听书"
        else -> ""
    }

    /** 子对象里的空字符串/空值不应覆盖父对象已有字段（参考实现按层次依次取首个非空候选）。 */
    private fun isBlankElement(element: JsonElement?): Boolean = when (element) {
        null, is kotlinx.serialization.json.JsonNull -> true
        is JsonPrimitive -> element.isString && element.contentOrNull.isNullOrBlank()
        else -> false
    }

    private fun mergeObjects(parent: JsonObject, child: JsonObject): JsonObject {
        val map = LinkedHashMap<String, JsonElement>(parent)
        for ((k, v) in child) {
            if (!isBlankElement(v)) map[k] = v
        }
        return JsonObject(map)
    }

    private val coverKeys = arrayOf(
        "series_cover", "thumb_url", "thumbUrl", "cover", "cover_url", "poster", "pic_url"
    )

    private fun coverFrom(vararg objects: JsonObject?): String? {
        for (obj in objects) {
            if (obj == null) continue
            val raw = obj.str(*coverKeys)
            if (raw.isNotBlank()) {
                normalizeImage(raw)?.let { return it }
            }
        }
        return null
    }

    private fun parseSearchItem(obj: JsonObject, tabType: String): FanqieNativeSearchItem? {
        val bookData = obj["book_data"] as? JsonObject
        val detail = obj["video_detail"] as? JsonObject
        val merged = mergeObjects(mergeObjects(obj, detail ?: JsonObject(emptyMap())), bookData ?: JsonObject(emptyMap()))
        val id = when (tabType) {
            "2" -> merged.str(
                "audio_book_id", "audio_id", "album_id", "book_id", "bookId", "item_id", "id"
            )
            "8" -> merged.str("manga_id", "comic_id", "book_id", "bookId", "item_id", "id")
            "11", "16", "24" -> merged.str(
                "series_id_str", "series_id", "pseries_id", "video_id", "vid",
                "book_id", "bookId", "item_id", "id"
            )
            else -> merged.str("book_id", "bookId", "item_id", "id")
        }
        if (!validMediaId(id)) return null
        val title = merged.str(
            "series_title", "title", "name", "raw_book_name", "book_name", "bookName", "cell_name"
        )
        if (title.isBlank()) return null
        val cover = coverFrom(
            obj,
            detail,
            bookData,
            obj["audio_info"] as? JsonObject,
            obj["audio_detail"] as? JsonObject
        )
        val author = merged.str("author", "author_name", "authorName")
        val intro = merged.str("series_intro", "abstract", "intro", "description", "book_intro")
        val statusRaw = merged.int("creation_status", "creationStatus", "series_status", "status")
        val status = statusLabel(statusRaw)
        val tags = ArrayList<String>()
        merged.str("category", "category_name", "book_type_name").takeIf { it.isNotBlank() }?.let(tags::add)
        merged.str("serial_count_text", "score_text").takeIf { it.isNotBlank() }?.let(tags::add)
        return FanqieNativeSearchItem(id, title, author, cover, intro, status, tags.distinct())
    }

    private fun statusLabel(value: Int?): String = when (value) {
        0 -> "已完结"
        1 -> "连载中"
        else -> ""
    }

    private fun validMediaId(id: String): Boolean =
        id.matches(Regex("[0-9]{1,24}")) && id.any { it != '0' }

    fun normalizeImage(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        if (value.startsWith("http://", ignoreCase = true)) {
            return "https://" + value.substring("http://".length)
        }
        if (value.startsWith("https://", ignoreCase = true)) return value
        if (value.startsWith("//")) return "https:$value"
        if (HOST_LIKE.matches(value)) return "https://$value"
        return "https://p6-novel.byteimg.com/origin/" + value.trimStart('/')
    }

    // 与 FanqieNativeHosts.mediaSuffixes 保持同步，避免裸域形式的官方媒体地址被拼错前缀。
    private val HOST_LIKE = Regex(
        "^[A-Za-z0-9.-]+\\.(byteimg\\.com|fqnovelpic\\.com|snssdk\\.com|fqnovel\\.com|novelfm\\.com" +
            "|fqnovelvod\\.com|qznovelvod\\.com)(/.*)?$",
        RegexOption.IGNORE_CASE
    )

    /**
     * 解析官方分类页 `/reading/bookapi/new_category/front/v`。
     *
     * 兼容旧版 schema（`data.rule.dim` + `down_category[]`）与新版
     * `category_tab_config.tab_list[].cell_data[].atom_data[].category_data`。
     */
    fun parseCategories(body: String): List<FanqieNativeCategory> {
        val root = parseJsonObject(body) ?: return emptyList()
        val code = root.int("code")
        if (code != null && code != 0 && code != 200) return emptyList()
        val data = root["data"] as? JsonObject ?: return emptyList()
        val out = ArrayList<FanqieNativeCategory>()
        val seen = HashSet<String>()
        fun add(id: String, name: String, group: String?) {
            val cleanName = name.trim()
            if (cleanName.isEmpty()) return
            val cleanId = id.trim().ifEmpty { cleanName }
            val cleanGroup = group?.trim()?.takeIf { it.isNotEmpty() }
            val key = "$cleanId|$cleanGroup"
            if (!seen.add(key)) return
            out += FanqieNativeCategory(cleanId, cleanName, cleanGroup)
        }
        val rule = data["rule"] as? JsonObject
        val dimNames = HashMap<String, String>()
        (rule?.get("dim") as? JsonArray)?.forEach { element ->
            val dim = element as? JsonObject ?: return@forEach
            val value = dim.str("value", "dim")
            val name = dim.str("name")
            if (value.isNotBlank() && name.isNotBlank()) dimNames[value] = name
        }
        (data["down_category"] as? JsonArray)?.forEach { element ->
            val tile = element as? JsonObject ?: return@forEach
            val name = tile.str("name")
            val dim = tile.str("dim")
            add(tile.str("id", "category_id"), name, dimNames[dim])
        }
        if (out.isEmpty()) {
            val config = data["category_tab_config"] as? JsonObject
            (config?.get("tab_list") as? JsonArray)?.forEach { tabElement ->
                val tab = tabElement as? JsonObject ?: return@forEach
                val tabName = tab.str("tab_name", "name")
                (tab["cell_data"] as? JsonArray)?.forEach { cellElement ->
                    val cell = cellElement as? JsonObject ?: return@forEach
                    (cell["atom_data"] as? JsonArray)?.forEach { atomElement ->
                        val atom = atomElement as? JsonObject ?: return@forEach
                        val category = atom["category_data"] as? JsonObject ?: return@forEach
                        add(
                            category.str("category_id", "id"),
                            category.str("name"),
                            tabName
                        )
                    }
                }
            }
        }
        return out
    }

    fun parseDetail(body: String, requestedId: String): FanqieNativeDetail? {
        val root = parseJsonObject(body) ?: return null
        val code = root.int("code")
        if (code != null && code != 0 && code != 200) return null
        val data = root["data"] ?: return null
        val found = findDetailRecord(data, requestedId) ?: return null
        val id = found.str("book_id", "bookId", "series_id_str", "series_id", "audio_id", "id")
            .ifBlank { requestedId }
        val title = found.str(
            "series_title", "book_name", "bookName", "title", "name", "raw_book_name"
        )
        if (title.isBlank()) return null
        val cover = coverFrom(
            found,
            found["book_data"] as? JsonObject,
            found["video_data"] as? JsonObject,
            found["audio_book_info"] as? JsonObject,
            found["book_info"] as? JsonObject
        )
        val author = found.str("author", "author_name", "authorName")
        val intro = found.str("series_intro", "abstract", "book_abstract", "intro", "description")
        val status = statusLabel(found.int("creation_status", "creationStatus", "series_status"))
        val tags = ArrayList<String>()
        val category = found.str("category", "category_name", "book_type_name")
        if (category.isNotBlank()) tags += category.split('/', '、').map { it.trim() }.filter { it.isNotEmpty() }
        val tagList = found["tag_list"] as? JsonArray ?: found["tags"] as? JsonArray
        tagList?.forEach { tag ->
            val text = when (tag) {
                is JsonPrimitive -> tag.contentOrNull
                is JsonObject -> tag.str("tag", "name", "text")
                else -> null
            }
            if (!text.isNullOrBlank()) tags += text
        }
        return FanqieNativeDetail(id, title, author, cover, intro, status, tags.distinct())
    }

    private fun findDetailRecord(data: JsonElement, requestedId: String): JsonObject? {
        val candidates = ArrayList<JsonObject>()
        fun visit(element: JsonElement, depth: Int) {
            if (depth > 5) return
            when (element) {
                is JsonObject -> {
                    if (element.str(
                            "series_title", "book_name", "bookName", "title", "name"
                        ).isNotBlank()
                    ) {
                        candidates += element
                    }
                    for (key in listOf(
                        "book_info", "book_data", "video_data", "audio_book_info",
                        "detail", "book_detail", "series_info"
                    )) {
                        element[key]?.let { visit(it, depth + 1) }
                    }
                    if (candidates.isEmpty()) {
                        for (value in element.values) {
                            if (value is JsonObject) visit(value, depth + 1)
                        }
                    }
                }
                is JsonArray -> element.forEach { visit(it, depth + 1) }
                else -> Unit
            }
        }
        visit(data, 0)
        return candidates.firstOrNull { obj ->
            requestedId.isNotBlank() && obj.str(
                "book_id", "bookId", "series_id_str", "series_id", "audio_id", "id"
            ) == requestedId
        } ?: candidates.firstOrNull()
    }

    fun parseDirectory(body: String): List<FanqieNativeChapter>? {
        val root = parseJsonObject(body) ?: return null
        val code = root.int("code")
        if (code != null && code != 0 && code != 200) return null
        val data = root["data"] ?: return emptyList()
        val rows = ArrayList<JsonObject>()
        collectDirectoryRows(data, 0, rows)
        val seen = HashSet<String>()
        val chapters = ArrayList<FanqieNativeChapter>()
        var index = 0
        for (row in rows) {
            val id = row.str(
                "item_id", "itemId", "chapter_id", "chapterId", "video_id", "vid",
                "episode_id", "audio_item_id", "audio_id", "id"
            )
            if (!validMediaId(id) || !seen.add(id)) continue
            index++
            val title = row.str(
                "title", "chapter_title", "chapterTitle", "item_name", "name", "episode_title"
            ).ifBlank { "第 $index 话" }
            val locked = isLocked(row)
            val reason = if (locked) "本章需要登录、购买或解锁，请在番茄官方页面处理。" else null
            chapters += FanqieNativeChapter(id, title, locked, reason)
        }
        return chapters
    }

    private fun collectDirectoryRows(element: JsonElement, depth: Int, out: MutableList<JsonObject>) {
        if (depth > 7) return
        when (element) {
            is JsonArray -> element.forEach { child ->
                when (child) {
                    is JsonObject -> {
                        if (hasChapterId(child)) out += child else collectDirectoryRows(child, depth + 1, out)
                    }
                    is JsonArray -> collectDirectoryRows(child, depth + 1, out)
                    else -> Unit
                }
            }
            is JsonObject -> {
                var handled = false
                for (key in listOf(
                    "chapterListWithVolume", "episodes", "item_data_list", "lists",
                    "item_list", "chapters", "volume_list", "chapter_list"
                )) {
                    val value = element[key] ?: continue
                    if (value is JsonArray && value.isNotEmpty()) {
                        collectDirectoryRows(value, depth + 1, out)
                        handled = true
                    }
                }
                if (!handled && hasChapterId(element)) out += element
                else if (!handled) {
                    for (value in element.values) {
                        if (value is JsonObject || value is JsonArray) {
                            collectDirectoryRows(value, depth + 1, out)
                        }
                    }
                }
            }
            else -> Unit
        }
    }

    private fun hasChapterId(obj: JsonObject): Boolean = obj.str(
        "item_id", "itemId", "chapter_id", "chapterId", "video_id", "vid",
        "episode_id", "audio_item_id", "audio_id", "id"
    ).isNotBlank()

    private fun isLocked(row: JsonObject): Boolean {
        if (row.bool(
                "isChapterLock", "is_chapter_lock", "is_lock", "locked", "is_locked",
                "is_paid", "isPaidPublication", "isPaidStory"
            )
        ) return true
        val needPay = row.double("needPay", "need_pay") ?: 0.0
        if (needPay > 0) return true
        val payStatus = row.str("pay_status", "payStatus", "lock_status", "lockStatus")
        if (payStatus in setOf("1", "2", "LOCK", "LOCKED", "PAID", "pay")) return true
        return false
    }
}
