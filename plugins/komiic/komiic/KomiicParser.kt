package com.dsh.vbz.plugin.komiic

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

object KomiicParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseBrowse(body: String): KomiicWorkPage {
        val data = dataObject(body)
        val items = parseWorkArray(data.requiredArray("recentUpdate"))
        return KomiicWorkPage(items = items, hasNext = false)
    }

    fun parseSearch(body: String): List<KomiicWork> {
        val data = dataObject(body)
        val result = data.requiredObject("searchComicsAndAuthors")
        return parseWorkArray(result.requiredArray("comics"))
    }

    fun parseDetail(body: String): KomiicWork {
        val data = dataObject(body)
        val detail = when (val value = data["comicById"]) {
            null, JsonNull -> throw KomiicException(
                "Komiic 作品不存在。",
                KomiicFailureKind.NOT_FOUND
            )
            is JsonObject -> value
            else -> throw parseError("作品详情结构异常")
        }
        return parseWork(detail, requireDescription = true)
    }

    fun parseChapters(body: String): List<KomiicChapter> {
        val data = dataObject(body)
        val array = data.requiredArray("chaptersByComicId")
        return array.mapIndexed { index, element ->
            val item = element as? JsonObject
                ?: throw parseError("章节目录第 ${index + 1} 项格式异常")
            val id = item.requiredString("id").let(KomiicSite::normalizeChapterId)
                ?: throw parseError("章节目录包含无效编号")
            val serial = item.requiredString("serial")
            val type = item.requiredString("type").lowercase()
            if (type != "chapter" && type != "book") {
                throw parseError("章节目录包含未知类型")
            }
            val size = item.requiredPositiveInt("size")
            KomiicChapter(
                id = id,
                serial = serial,
                type = type,
                size = size,
                publishedAt = item.optionalString("dateCreated")
            )
        }
    }

    fun parseImageTickets(body: String): List<KomiicImageTicket> {
        val data = dataObject(body)
        return parseTicketArray(data.requiredArray("imageTicketsByChapterId"))
    }

    fun parseImageTicket(body: String): KomiicImageTicket {
        val data = dataObject(body)
        val element = when (val value = data["getImageTicket"]) {
            null, JsonNull -> throw KomiicException(
                "Komiic 图片不存在。",
                KomiicFailureKind.NOT_FOUND
            )
            is JsonObject -> value
            else -> throw parseError("图片票据结构异常")
        }
        return parseTicket(element)
    }

    private fun parseWorkArray(array: JsonArray): List<KomiicWork> =
        array.mapIndexed { index, element ->
            val item = element as? JsonObject
                ?: throw parseError("作品列表第 ${index + 1} 项格式异常")
            parseWork(item, requireDescription = false)
        }.distinctBy { it.id }

    private fun parseWork(
        item: JsonObject,
        requireDescription: Boolean
    ): KomiicWork {
        val id = item.requiredString("id").let(KomiicSite::normalizeWorkId)
            ?: throw parseError("作品编号无效")
        val title = item.requiredString("title")
        val contentType = item.requiredString("contentType")
        val description = if (requireDescription) {
            item.optionalString("description").orEmpty()
        } else {
            ""
        }
        return KomiicWork(
            id = id,
            title = title,
            status = item.optionalString("status"),
            year = (item["year"] as? JsonPrimitive)?.intOrNull,
            coverUrl = item.optionalString("imageUrl")
                ?.let(KomiicSite::normalizeCoverUrl),
            authors = item.namedObjects("authors"),
            categories = item.namedObjects("categories"),
            description = description,
            contentType = contentType
        )
    }

    private fun parseTicketArray(array: JsonArray): List<KomiicImageTicket> =
        array.mapIndexed { index, element ->
            val item = element as? JsonObject
                ?: throw parseError("图片列表第 ${index + 1} 项格式异常")
            parseTicket(item)
        }.distinctBy { it.kid }

    private fun parseTicket(item: JsonObject): KomiicImageTicket {
        val kid = item.requiredString("kid").lowercase()
        if (!Regex("^[0-9a-f-]{36}$").matches(kid)) {
            throw parseError("图片编号无效")
        }
        val url = KomiicSite.normalizeImageUrl(item.requiredString("url"))
            ?: throw parseError("图片地址不在 Komiic 官方域")
        if (KomiicSite.imageKid(url) != kid) {
            throw parseError("图片编号与官方地址不一致")
        }
        return KomiicImageTicket(
            url = url,
            ticket = item.requiredString("ticket"),
            kid = kid,
            width = item.requiredPositiveInt("width"),
            height = item.requiredPositiveInt("height"),
            expiresAt = item.requiredString("expiresAt")
        )
    }

    private fun dataObject(body: String): JsonObject {
        val root = try {
            json.parseToJsonElement(body) as? JsonObject
        } catch (e: Exception) {
            throw parseError("Komiic 返回了无法解析的 JSON", e)
        } ?: throw parseError("Komiic 返回结构异常")

        val errors = root["errors"] as? JsonArray
        if (errors != null && errors.isNotEmpty()) {
            throw graphQlException(errors)
        }
        return root["data"] as? JsonObject
            ?: throw parseError("Komiic 响应缺少 data")
    }

    private fun graphQlException(errors: JsonArray): KomiicException {
        val first = errors.firstOrNull() as? JsonObject
            ?: return KomiicException(
                "Komiic 请求失败，请稍后重试。",
                KomiicFailureKind.UNKNOWN
            )
        val message = first.optionalString("message").orEmpty()
        val code = ((first["extensions"] as? JsonObject)
            ?.get("code") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val marker = "$code $message".lowercase()
        val kind = when {
            marker.contains("quota") || marker.contains("image limit") ||
                marker.contains("exceeded") || marker.contains("每日额度") -> {
                KomiicFailureKind.QUOTA
            }
            marker.contains("captcha") || marker.contains("verification") ||
                marker.contains("challenge") || marker.contains("locked") ||
                marker.contains("purchase") || marker.contains("payment") ||
                marker.contains("forbidden") || marker.contains("permission") ||
                marker.contains("login") || marker.contains("authenticat") ||
                marker.contains("验证码") || marker.contains("登录") ||
                marker.contains("付费") -> KomiicFailureKind.BLOCKED
            marker.contains("rate") || marker.contains("too many") ||
                marker.contains("too fast") -> KomiicFailureKind.RATE_LIMIT
            marker.contains("not found") || marker.contains("不存在") -> {
                KomiicFailureKind.NOT_FOUND
            }
            else -> KomiicFailureKind.UNKNOWN
        }
        return KomiicException(
            message = failureMessage(kind),
            kind = kind
        )
    }

    private fun failureMessage(kind: KomiicFailureKind): String = when (kind) {
        KomiicFailureKind.AUTH_REQUIRED,
        KomiicFailureKind.BLOCKED -> "该内容需要登录或完成官方验证，请在 Komiic 官方页面读取。"
        KomiicFailureKind.QUOTA -> "已达到 Komiic 匿名图片读取额度，请稍后在官方页面读取。"
        KomiicFailureKind.RATE_LIMIT -> "Komiic 请求过于频繁，请稍后再试。"
        KomiicFailureKind.NOT_FOUND -> "Komiic 内容不存在。"
        KomiicFailureKind.PARSE -> "Komiic 返回的数据格式异常。"
        KomiicFailureKind.NETWORK -> "Komiic 网络连接失败，请检查网络后重试。"
        KomiicFailureKind.UNKNOWN -> "Komiic 请求失败，请稍后重试。"
    }

    private fun JsonObject.requiredObject(key: String): JsonObject =
        this[key] as? JsonObject ?: throw parseError("响应缺少 $key")

    private fun JsonObject.requiredArray(key: String): JsonArray =
        this[key] as? JsonArray ?: throw parseError("响应缺少 $key")

    private fun JsonObject.requiredString(key: String): String =
        optionalString(key) ?: throw parseError("响应缺少 $key")

    private fun JsonObject.optionalString(key: String): String? =
        (this[key] as? JsonPrimitive)
            ?.contentOrNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    private fun JsonObject.requiredPositiveInt(key: String): Int {
        val value = (this[key] as? JsonPrimitive)?.intOrNull
            ?: throw parseError("响应缺少 $key")
        if (value <= 0) throw parseError("$key 必须为正数")
        return value
    }

    private fun JsonObject.namedObjects(key: String): List<String> {
        val array = this[key] as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            ((element as? JsonObject)?.get("name") as? JsonPrimitive)
                ?.contentOrNull
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        }
    }

    private fun parseError(
        message: String,
        cause: Throwable? = null
    ): KomiicException = KomiicException(
        message = "$message。",
        kind = KomiicFailureKind.PARSE,
        cause = cause
    )
}
