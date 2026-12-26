package com.dsh.vbz.plugin.pixivic

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

object PixivicParser {
    private val json = Json { ignoreUnknownKeys = true }

    fun parseIllustPage(body: String): PixivicIllustPage {
        val array = dataArray(body)
        val items = parseIllustArray(array)
        return PixivicIllustPage(
            items = items,
            rawWorkCount = items.count { it.isWorkType }
        )
    }

    fun parseIllustList(body: String): List<PixivicIllust> =
        parseIllustArray(dataArray(body))

    fun parseSpotlights(body: String): List<PixivicSpotlight> {
        val array = dataArray(body)
        return array.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            val id = PixivicSite.normalizeSpotlightId(item.primitive("id"))
                ?: return@mapNotNull null
            val title = item.primitive("title")?.trim().orEmpty()
            if (title.isEmpty()) return@mapNotNull null
            PixivicSpotlight(
                id = id,
                title = title,
                pureTitle = item.primitive("pureTitle")?.trim()?.takeIf { it.isNotEmpty() },
                publishDate = item.primitive("publishDate")?.trim()?.takeIf { it.isNotEmpty() }
            )
        }.distinctBy { it.id }
    }

    private fun parseIllustArray(array: JsonArray): List<PixivicIllust> =
        array.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            parseIllust(item)
        }.distinctBy { it.id }

    private fun parseIllust(item: JsonObject): PixivicIllust? {
        val id = PixivicSite.normalizeIllustId(item.primitive("id")) ?: return null
        val type = item.primitive("type")?.trim()?.lowercase().orEmpty()
        if (type.isEmpty()) return null
        val titleRaw = item.primitive("title") ?: return null
        val title = titleRaw.trim().ifBlank { "无标题" }
        val artist = item["artistPreView"] as? JsonObject
        val tags = (item["tags"] as? JsonArray).orEmpty().mapNotNull { tagElement ->
            val tag = tagElement as? JsonObject ?: return@mapNotNull null
            val name = tag.primitive("name")?.trim().orEmpty()
            if (name.isEmpty()) return@mapNotNull null
            PixivicTag(
                name = name,
                translatedName = tag.primitive("translatedName")
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            )
        }
        val imageUrls = (item["imageUrls"] as? JsonArray).orEmpty().mapNotNull { imageElement ->
            val image = imageElement as? JsonObject ?: return@mapNotNull null
            val urls = PixivicImageUrls(
                squareMedium = image.nonBlank("squareMedium"),
                medium = image.nonBlank("medium"),
                large = image.nonBlank("large"),
                original = image.nonBlank("original")
            )
            if (
                urls.squareMedium == null && urls.medium == null &&
                urls.large == null && urls.original == null
            ) {
                null
            } else {
                urls
            }
        }
        val pageCount = item.int("pageCount")?.coerceAtLeast(1)
            ?: imageUrls.size.coerceAtLeast(1)
        return PixivicIllust(
            id = id,
            artistId = PixivicSite.normalizeIllustId(item.primitive("artistId"))
                ?: artist?.let { PixivicSite.normalizeIllustId(it.primitive("id")) },
            title = title,
            type = type,
            caption = item.primitive("caption").orEmpty(),
            artistName = artist?.primitive("name")?.trim()?.takeIf { it.isNotEmpty() },
            artistAccount = artist?.primitive("account")?.trim()?.takeIf { it.isNotEmpty() },
            tags = tags,
            imageUrls = imageUrls,
            pageCount = pageCount,
            width = item.int("width")?.takeIf { it > 0 },
            height = item.int("height")?.takeIf { it > 0 },
            sanityLevel = item.int("sanityLevel") ?: 0,
            xrestrict = item.int("xrestrict") ?: 0,
            createDate = item.nonBlank("createDate"),
            totalView = item.int("totalView")?.takeIf { it >= 0 },
            totalBookmarks = item.int("totalBookmarks")?.takeIf { it >= 0 }
        )
    }

    private fun dataArray(body: String): JsonArray {
        val root = try {
            json.parseToJsonElement(body)
        } catch (e: Exception) {
            throw PixivicException("虾萌接口返回格式异常。", PixivicFailureKind.PARSE, cause = e)
        }
        val obj = root as? JsonObject
            ?: throw PixivicException("虾萌接口返回格式异常。", PixivicFailureKind.PARSE)
        return when (val data: JsonElement? = obj["data"]) {
            null, JsonNull -> JsonArray(emptyList())
            is JsonArray -> data
            else -> throw PixivicException("虾萌接口数据结构异常。", PixivicFailureKind.PARSE)
        }
    }

    private fun JsonObject.primitive(key: String): String? {
        val value = this[key] as? JsonPrimitive ?: return null
        if (value is JsonNull) return null
        return value.contentOrNull
    }

    private fun JsonObject.nonBlank(key: String): String? =
        primitive(key)?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.intOrNull
}
