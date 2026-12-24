package com.dsh.vbz.plugin.bilibilimanga

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

/**
 * 解析官方公开 twirp 响应（明文 data 或解密后的 bytesData）与 spi 指纹响应。
 * 不包含网络访问，便于离线单测。
 */
object BilibiliMangaParser {
    val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @Serializable
    data class Envelope(
        val code: Int,
        val msg: String = "",
        val data: JsonElement? = null,
        val bytesData: String? = null
    )

    @Serializable
    private data class BuvidDto(val data: BuvidDataDto)
    @Serializable
    private data class BuvidDataDto(
        @SerialName("b_3") val buvid3: String,
        @SerialName("b_4") val buvid4: String = ""
    )

    @Serializable
    private data class SearchDto(
        val list: List<SearchItemDto> = emptyList(),
        @SerialName("total_num") val totalNum: Int = 0,
        @SerialName("total_page") val totalPage: Int = 0
    )

    @Serializable
    private data class SearchItemDto(
        val id: Int,
        val title: String = "",
        @SerialName("real_title") val realTitle: String? = null,
        @SerialName("vertical_cover") val verticalCover: String = "",
        @SerialName("author_name") val authorName: List<String> = emptyList(),
        val styles: List<String> = emptyList(),
        @SerialName("is_finish") val isFinish: Int = 0
    )

    @Serializable
    private data class ComicDto(
        val id: Int,
        val title: String = "",
        @SerialName("vertical_cover") val verticalCover: String = "",
        @SerialName("author_name") val authorName: List<String> = emptyList(),
        val styles: List<String> = emptyList(),
        @SerialName("story_elems") val storyElems: List<NamedDto> = emptyList(),
        @SerialName("is_finish") val isFinish: Int = 0,
        @SerialName("classic_lines") val classicLines: String = "",
        val introduction: String = "",
        @SerialName("comic_alias") val comicAlias: List<String> = emptyList(),
        @SerialName("series_info") val seriesInfo: SeriesInfoDto = SeriesInfoDto(),
        @SerialName("ep_list") val episodes: List<EpisodeDto> = emptyList()
    )

    @Serializable
    private data class NamedDto(val name: String = "")
    @Serializable
    private data class SeriesInfoDto(val comics: List<SeriesComicDto> = emptyList())
    @Serializable
    private data class SeriesComicDto(
        @SerialName("comic_id") val comicId: Int = 0,
        val title: String = ""
    )

    @Serializable
    private data class EpisodeDto(
        val id: Int,
        val ord: Int = 0,
        @SerialName("short_title") val shortTitle: String = "",
        val title: String = "",
        @SerialName("pub_time") val pubTime: String = "",
        @SerialName("is_locked") val isLocked: Boolean? = null,
        @SerialName("is_in_free") val isInFree: Boolean? = null
    ) {
        val isPaywalled: Boolean get() = when {
            isLocked == null || isInFree == null -> true
            else -> isLocked && !isInFree
        }

        fun toChapter(comicId: Int): BilibiliMangaChapter {
            val short = shortTitle.trim()
            val episodeTitle = title.trim()
            val label = if (NUMBERED.matches(short)) "第${short}话" else short
            val name = buildString {
                when {
                    episodeTitle.isEmpty() || episodeTitle == short -> append(label)
                    episodeTitle.startsWith(label) -> append(episodeTitle)
                    else -> append(label).append(" ").append(episodeTitle)
                }
            }.trim().ifEmpty { "第${id}话" }
            return BilibiliMangaChapter(
                id = id.toString(),
                comicId = comicId.toString(),
                title = name,
                publishedAt = pubTime,
                isLocked = isLocked,
                isInFree = isInFree
            )
        }
    }

    @Serializable
    private data class ImageIndexDto(val images: List<ImageDto> = emptyList())
    @Serializable
    private data class ImageDto(val path: String = "")
    @Serializable
    private data class ImageTokenDto(@SerialName("complete_url") val completeUrl: String = "")

    fun parseEnvelope(body: String): Envelope {
        if (body.isBlank()) throw BilibiliMangaParseException("官方接口返回了空内容")
        return try {
            json.decodeFromString<Envelope>(body)
        } catch (e: SerializationException) {
            throw BilibiliMangaParseException("无法解析官方接口数据")
        } catch (e: IllegalArgumentException) {
            throw BilibiliMangaParseException("无法解析官方接口数据")
        }
    }

    fun parseBuvid(body: String): Pair<String, String> {
        return try {
            val dto = json.decodeFromString<BuvidDto>(body)
            val buvid3 = dto.data.buvid3.trim()
            if (buvid3.isBlank()) throw BilibiliMangaParseException("官方匿名指纹为空")
            buvid3 to dto.data.buvid4.trim()
        } catch (e: BilibiliMangaParseException) {
            throw e
        } catch (e: SerializationException) {
            throw BilibiliMangaParseException("无法解析官方匿名指纹")
        } catch (e: IllegalArgumentException) {
            throw BilibiliMangaParseException("无法解析官方匿名指纹")
        }
    }

    fun parseSearch(payload: String): BilibiliMangaSearchPage {
        val dto = parse<SearchDto>(payload, "官方搜索")
        val list = dto.list.mapNotNull { item ->
            val title = item.realTitle?.takeIf { it.isNotBlank() }
                ?: cleanText(item.title)
            if (title.isBlank()) return@mapNotNull null
            BilibiliMangaSummary(
                id = item.id.toString(),
                title = title,
                author = item.authorName.joinToString(", "),
                coverUrl = cover(item.verticalCover),
                genres = item.styles.distinct(),
                isFinished = finish(item.isFinish)
            )
        }
        val total = if (dto.totalNum > 0) dto.totalNum else list.size
        val pages = if (dto.totalPage > 0) dto.totalPage else if (total > 0) (total + PAGE_SIZE - 1) / PAGE_SIZE else 0
        return BilibiliMangaSearchPage(total = total, totalPages = pages, results = list)
    }

    fun parseDetail(payload: String): BilibiliMangaDetail {
        val dto = parse<ComicDto>(payload, "官方作品详情")
        val description = buildList {
            if (dto.introduction.isNotBlank()) add(dto.introduction.trim())
            if (dto.classicLines.isNotBlank() && dto.classicLines.trim() != dto.introduction.trim()) {
                add(dto.classicLines.trim())
            }
            val aliases = dto.comicAlias.map { it.trim() }.filter { it.isNotBlank() }
            if (aliases.isNotEmpty()) add("别名：" + aliases.joinToString(" / "))
        }.joinToString("\n\n")
        val genres = (dto.styles + dto.storyElems.map { it.name }).map { it.trim() }
            .filter { it.isNotEmpty() }.distinct()
        return BilibiliMangaDetail(
            id = dto.id.toString(),
            title = dto.title.trim(),
            author = dto.authorName.joinToString(", "),
            coverUrl = cover(dto.verticalCover),
            genres = genres,
            description = description,
            isFinished = finish(dto.isFinish),
            chapters = dto.episodes
                .map { it.ord to it.toChapter(dto.id) }
                .sortedWith(compareBy({ it.first }, { it.second.id.toIntOrNull() ?: Int.MAX_VALUE }))
                .map { it.second }
        )
    }

    fun parseImageIndex(payload: String): List<BilibiliMangaPage> {
        val dto = parse<ImageIndexDto>(payload, "章节图片目录")
        return dto.images.mapIndexedNotNull { index, image ->
            val path = image.path.trim()
            if (path.isEmpty()) null else BilibiliMangaPage(index, path)
        }
    }

    fun parseImageTokens(payload: String): List<String> {
        val list = parse<List<ImageTokenDto>>(payload, "章节图片令牌")
        return list.map { it.completeUrl.trim() }.filter { it.isNotEmpty() }
    }

    private inline fun <reified T> parse(payload: String, label: String): T {
        if (payload.isBlank()) throw BilibiliMangaParseException("${label}返回了空内容")
        return try {
            json.decodeFromString<T>(payload)
        } catch (e: SerializationException) {
            throw BilibiliMangaParseException("无法解析${label}数据")
        } catch (e: IllegalArgumentException) {
            throw BilibiliMangaParseException("无法解析${label}数据")
        }
    }

    private fun finish(value: Int): Boolean? = when (value) {
        1 -> true
        0 -> false
        else -> null
    }

    private fun cover(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        val normalized = when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://") -> "https://" + value.removePrefix("http://")
            else -> value
        }
        return if (normalized.startsWith("https://")) normalized + if ('@' in normalized) "" else COVER_SIZE else null
    }

    private fun cleanText(raw: String): String =
        ENTITY.replace(TAG.replace(raw, "")) { m ->
            when (m.groupValues[1].lowercase()) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos", "#39" -> "'"
                "nbsp" -> " "
                else -> m.value
            }
        }.replace(WHITESPACE, " ").trim()

    val TAG = Regex("<[^>]+>")
    val ENTITY = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|[a-zA-Z]+);")
    val WHITESPACE = Regex("\\s+")
    val NUMBERED = Regex("""[0-9]+|[０-９]+""")
    private const val COVER_SIZE = "@450w.webp"
    private const val PAGE_SIZE = 15
}
