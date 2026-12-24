package com.dsh.vbz.plugin.wasm

import com.dsh.vbz.source.api.ChapterRef
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.MediaKind
import com.dsh.vbz.source.api.SourceCursor
import com.dsh.vbz.source.api.SourceErrorKind
import com.dsh.vbz.source.api.SourceException
import com.dsh.vbz.source.api.SourcePage
import com.dsh.vbz.source.api.SourceTextBlock
import com.dsh.vbz.source.api.SourceTextContent
import com.dsh.vbz.source.api.WorkDetail
import com.dsh.vbz.source.api.WorkRef
import com.dsh.vbz.source.api.WorkSummary
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.util.Locale

/**
 * WASM 书源插件 op 的请求/响应 JSON 协议。
 *
 * 请求字段与 novel-sound 插件宿主保持一致：`search` 使用 `{query,cursor,limit}`，
 * `detail` 使用 `{bookId}`，`chapters` 使用 `{bookId,cursor,limit}`，`content` 使用
 * `{bookId,chapterId}`；响应为统一信封 `{ok,data,error}`。
 *
 * 解析同时接受常见 snake_case / 别名（如 `book_id`、`cover`、`intro`/`description`）。
 * 顶层结构缺字段或类型不符时抛出 [SourceErrorKind.PARSE]；列表中的单条畸形项会跳过，
 * 不猜造必备字段。
 */
internal object WasmSourceProtocol {
    const val THIRD_PARTY_LABEL = "第三方 WASM 插件"
    const val DEFAULT_LOCK_REASON = "需登录、付费或完成验证后阅读"
    private const val SEARCH_LIMIT = 20
    private const val CHAPTERS_LIMIT = 500

    private val lockedStatusValues = setOf(
        "locked",
        "lock",
        "paid",
        "vip",
        "purchased",
        "unpurchased",
        "captcha",
        "verify",
        "verification",
        "auth_required",
        "login_required",
        "payment_required",
        "purchase_required"
    )

    fun searchRequest(query: String, cursor: String?): String = buildJsonObject {
        put("query", JsonPrimitive(query))
        put("cursor", cursor?.let { JsonPrimitive(it) } ?: JsonNull)
        put("limit", JsonPrimitive(SEARCH_LIMIT))
    }.toString()

    fun detailRequest(bookId: String): String = buildJsonObject {
        put("bookId", JsonPrimitive(bookId))
    }.toString()

    fun chaptersRequest(bookId: String, cursor: String?): String = buildJsonObject {
        put("bookId", JsonPrimitive(bookId))
        put("cursor", cursor?.let { JsonPrimitive(it) } ?: JsonNull)
        put("limit", JsonPrimitive(CHAPTERS_LIMIT))
    }.toString()

    fun contentRequest(bookId: String, chapterId: String): String = buildJsonObject {
        put("bookId", JsonPrimitive(bookId))
        put("chapterId", JsonPrimitive(chapterId))
    }.toString()

    fun browseRequest(cursor: String?, homeOp: Boolean): String = buildJsonObject {
        val offset = cursor?.trim()?.toIntOrNull()?.takeIf { it >= 0 } ?: 0
        put("offset", JsonPrimitive(offset))
        put("limit", JsonPrimitive(SEARCH_LIMIT))
        put(
            "cursor",
            cursor?.trim()?.takeIf { it.isNotEmpty() }?.let { JsonPrimitive(it) } ?: JsonNull
        )
        if (homeOp) put("channel", JsonPrimitive("recommend"))
    }.toString()

    fun mediaKindsFor(capabilities: Set<String>): Set<MediaKind> {
        val kinds = linkedSetOf<MediaKind>()
        if ("audio" in capabilities) kinds += MediaKind.AUDIO
        if ("drama" in capabilities || "motion_comic" in capabilities) kinds += MediaKind.VIDEO
        if ("comic" in capabilities) kinds += MediaKind.IMAGE
        if (kinds.isEmpty()) kinds += MediaKind.TEXT
        return kinds
    }

    fun defaultMediaKind(mediaKinds: Set<MediaKind>): MediaKind = when {
        MediaKind.TEXT in mediaKinds -> MediaKind.TEXT
        MediaKind.AUDIO in mediaKinds -> MediaKind.AUDIO
        MediaKind.VIDEO in mediaKinds -> MediaKind.VIDEO
        else -> MediaKind.IMAGE
    }

    fun parseSearch(
        data: JsonElement,
        sourceId: String,
        defaultMediaKind: MediaKind,
        label: String = "搜索",
        urlAllowed: (String) -> Boolean = { true }
    ): SourcePage<WorkSummary> {
        val obj = data as? JsonObject ?: parseFailure(label, "响应 data 不是对象", sourceId)
        val array = obj["items"] as? JsonArray ?: parseFailure(label, "缺少 items 数组", sourceId)
        val items = array.mapNotNull { element ->
            (element as? JsonObject)?.let {
                parseSummary(it, sourceId, defaultMediaKind, urlAllowed)
            }
        }
        val nextRaw = obj.str("nextCursor", "next_cursor")
        val hasMore = obj.bool("hasMore", "has_more")
        val nextCursor = nextRaw?.takeIf { hasMore != false }
        return SourcePage(
            items = items,
            nextCursor = nextCursor?.let(::SourceCursor)
        )
    }

    fun parseDetail(
        data: JsonElement,
        ref: WorkRef,
        sourceId: String,
        defaultMediaKind: MediaKind,
        urlAllowed: (String) -> Boolean = { true }
    ): WorkDetail {
        val obj = data as? JsonObject ?: parseFailure("详情", "响应 data 不是对象", sourceId)
        val title = obj.str("title", "name") ?: parseFailure("详情", "缺少 title", sourceId)
        val category = obj.str("category", "categoryName", "category_name")
        val rawTags = stringList(obj["tags"])
        val tags = buildList {
            if (category != null && category !in rawTags) add(category)
            addAll(rawTags)
            if (THIRD_PARTY_LABEL !in rawTags) add(THIRD_PARTY_LABEL)
        }
        val extra = buildMap {
            obj.str("score", "hot")?.let { put("score", it) }
            obj.str("latestChapter", "latest_chapter")?.let { put("latestChapter", it) }
            obj.str("wordCount", "word_count")?.let { put("wordCount", it) }
        }
        return WorkDetail(
            ref = ref,
            title = title,
            author = obj.str("author", "writer"),
            coverUrl = obj.str("coverUrl", "cover_url", "cover", "thumbUrl", "thumb_url")
                ?.takeIf(urlAllowed),
            description = obj.str("intro", "description", "desc", "summary").orEmpty(),
            status = obj.str("status", "state"),
            tags = tags,
            chapterCount = obj.int("chapterCount", "chapter_count"),
            extra = extra,
            mediaKind = mediaKindOf(obj.str("mediaKind", "media_kind", "type", "kind"))
                ?: defaultMediaKind
        )
    }

    fun parseChapters(
        data: JsonElement,
        ref: WorkRef,
        sourceId: String
    ): SourcePage<ChapterSummary> {
        val obj = data as? JsonObject ?: parseFailure("目录", "响应 data 不是对象", sourceId)
        val array = (obj["chapters"] as? JsonArray)
            ?: (obj["items"] as? JsonArray)
            ?: parseFailure("目录", "缺少 chapters 数组", sourceId)
        val chapters = array.mapIndexedNotNull { index, element ->
            val item = element as? JsonObject ?: return@mapIndexedNotNull null
            val chapterId = item.str("chapterId", "chapter_id", "id")
                ?: return@mapIndexedNotNull null
            val title = item.str("title", "name", "chapterTitle", "chapter_title")
                ?: return@mapIndexedNotNull null
            val lockReason = item.str("lockReason", "lockedReason", "lock_reason")
            val locked = isLocked(item) || lockReason != null
            ChapterSummary(
                ref = ref.chapterRef(chapterId),
                title = title,
                index = item.int("index", "order")?.takeIf { it >= 0 } ?: index,
                locked = locked,
                lockReason = if (locked) {
                    lockReason ?: DEFAULT_LOCK_REASON
                } else {
                    null
                },
                publishedAt = item.str(
                    "publishedAt",
                    "published_at",
                    "updatedAt",
                    "updateTime"
                )
            )
        }
        val nextRaw = obj.str("nextCursor", "next_cursor")
        val hasMore = obj.bool("hasMore", "has_more")
        return SourcePage(
            items = chapters,
            nextCursor = nextRaw?.takeIf { hasMore != false }?.let(::SourceCursor)
        )
    }

    fun parseContent(
        data: JsonElement,
        sourceId: String,
        imageUrlAllowed: (String) -> Boolean
    ): SourceTextContent {
        val obj = data as? JsonObject ?: parseFailure("正文", "响应 data 不是对象", sourceId)
        if (isLocked(obj)) {
            val reason = obj.str("lockReason", "lockedReason", "lock_reason")
                ?: DEFAULT_LOCK_REASON
            throw SourceException(
                message = "第三方 WASM 插件正文受保护：$reason",
                kind = SourceErrorKind.AUTH_REQUIRED,
                sourceId = sourceId
            )
        }
        val array = obj["blocks"] as? JsonArray
            ?: parseFailure("正文", "缺少 blocks 数组", sourceId)
        val blocks = array.mapNotNull { element ->
            val block = element as? JsonObject ?: return@mapNotNull null
            val type = block.str("type", "kind")?.lowercase(Locale.ROOT)
            val text = block.str("text", "content", "paragraph")
            val url = block.str("url", "imageUrl", "image_url", "src")
            val isImage = type == "image" || type == "img" ||
                (type == null && text == null && url != null)
            when {
                isImage -> url
                    ?.takeIf(imageUrlAllowed)
                    ?.let(SourceTextBlock::Image)
                text != null -> SourceTextBlock.Paragraph(text)
                else -> null
            }
        }
        if (blocks.isEmpty()) {
            parseFailure("正文", "blocks 为空或格式无效", sourceId)
        }
        return SourceTextContent(
            title = obj.str("title", "chapterTitle", "chapter_title", "name").orEmpty(),
            blocks = blocks,
            sourceUrl = obj.str("sourceUrl", "source_url", "url")
                ?.takeIf(imageUrlAllowed)
                .orEmpty()
        )
    }

    private fun parseSummary(
        obj: JsonObject,
        sourceId: String,
        defaultMediaKind: MediaKind,
        urlAllowed: (String) -> Boolean
    ): WorkSummary? {
        val bookId = obj.str("bookId", "book_id", "id") ?: return null
        val title = obj.str("title", "name") ?: return null
        val category = obj.str("category", "categoryName", "category_name")
        val rawTags = stringList(obj["tags"])
        val tags = if (category != null && category !in rawTags) {
            listOf(category) + rawTags
        } else {
            rawTags
        }
        return WorkSummary(
            ref = WorkRef(sourceId, bookId),
            title = title,
            author = obj.str("author", "writer"),
            coverUrl = obj.str("coverUrl", "cover_url", "cover", "thumbUrl", "thumb_url")
                ?.takeIf(urlAllowed),
            description = obj.str("intro", "description", "desc", "summary"),
            status = obj.str("status", "state"),
            tags = tags,
            mediaKind = mediaKindOf(obj.str("mediaKind", "media_kind", "type", "kind"))
                ?: defaultMediaKind
        )
    }

    private fun isLocked(obj: JsonObject): Boolean {
        if (obj.bool("locked", "isLocked", "is_locked") == true) return true
        val gateKeys = arrayOf(
            "paid",
            "isPaid",
            "is_paid",
            "vip",
            "purchased",
            "paywall",
            "paywalled",
            "requiresLogin",
            "requires_login",
            "requiresPayment",
            "requires_payment",
            "requiresCaptcha",
            "requires_captcha"
        )
        if (obj.bool(*gateKeys) == true) return true
        val status = obj.str("lockStatus", "lock_status", "access", "status")
            ?.lowercase(Locale.ROOT)
            ?: return false
        return status in lockedStatusValues
    }

    private fun mediaKindOf(value: String?): MediaKind? = when (value?.trim()?.lowercase(Locale.ROOT)) {
        "text", "novel", "book", "reading" -> MediaKind.TEXT
        "image", "img", "comic", "manga", "picture" -> MediaKind.IMAGE
        "audio", "audiobook" -> MediaKind.AUDIO
        "video", "drama", "motion_comic", "motioncomic", "short_drama", "shortdrama" ->
            MediaKind.VIDEO
        else -> null
    }

    private fun stringList(element: JsonElement?): List<String> {
        val array = element as? JsonArray ?: return emptyList()
        return array.mapNotNull { item ->
            (item as? JsonPrimitive)
                ?.takeUnless { it is JsonNull }
                ?.contentOrNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
    }

    private fun JsonObject.str(vararg keys: String): String? {
        for (key in keys) {
            val primitive = this[key] as? JsonPrimitive ?: continue
            if (primitive is JsonNull) continue
            val value = primitive.contentOrNull?.trim().orEmpty()
            if (value.isNotEmpty()) return value
        }
        return null
    }

    private fun JsonObject.bool(vararg keys: String): Boolean? {
        for (key in keys) {
            val primitive = this[key] as? JsonPrimitive ?: continue
            if (primitive is JsonNull) continue
            primitive.booleanOrNull?.let { return it }
            when (primitive.contentOrNull?.trim()?.lowercase(Locale.ROOT)) {
                "1", "true", "yes" -> return true
                "0", "false", "no" -> return false
            }
        }
        return null
    }

    private fun JsonObject.int(vararg keys: String): Int? {
        for (key in keys) {
            val primitive = this[key] as? JsonPrimitive ?: continue
            if (primitive is JsonNull) continue
            primitive.intOrNull?.let { return it }
            primitive.contentOrNull?.trim()?.toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun parseFailure(label: String, reason: String, sourceId: String): Nothing {
        throw SourceException(
            message = "第三方 WASM 插件${label}解析失败：$reason",
            kind = SourceErrorKind.PARSE,
            sourceId = sourceId
        )
    }
}
