package com.dsh.vbz.plugin.rawkuma

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class RawkumaParseException(message: String, cause: Throwable? = null) : Exception(message, cause)

object RawkumaParser {
    private val json = Json { ignoreUnknownKeys = true }
    private val titleAnchor = Regex(
        """<a\s+href=["']https://rawkuma\.net/manga/([^/"']+)/["'][^>]*class=["'][^"']*line-clamp-1[^"']*["'][^>]*>(.*?)</a>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val imageTag = Regex(
        """<img\b[^>]*\bsrc=["']([^"']+)["'][^>]*>""",
        RegexOption.IGNORE_CASE
    )
    private val descriptionTag = Regex(
        """<p\b[^>]*class=["'][^"']*line-clamp-3[^"']*["'][^>]*>(.*?)</p>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val statusTag = Regex(
        """<span\b[^>]*class=["'][^"']*bg-accent[^"']*["'][^>]*>(.*?)</span>""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    )
    private val nextPageCall = Regex(
        """addSingularFilter']\(['"]page['"]\s*,\s*['"](\d+)['"]"""
    )

    fun parseSearchPage(html: String): RawkumaSearchPage {
        val matches = titleAnchor.findAll(html).toList()
        val items = matches.mapIndexedNotNull { index, match ->
            val slug = RawkumaSite.normalizeSlug(match.groupValues[1]) ?: return@mapIndexedNotNull null
            val title = cleanText(match.groupValues[2]).takeIf { it.isNotEmpty() }
                ?: return@mapIndexedNotNull null
            val nextStart = matches.getOrNull(index + 1)?.range?.first ?: html.length
            val prefixStart = (match.range.first - 900).coerceAtLeast(0)
            val prefix = html.substring(prefixStart, match.range.first)
            val suffix = html.substring(match.range.last + 1, nextStart.coerceAtMost(html.length))
            val cover = imageTag.findAll(prefix).lastOrNull()?.groupValues?.get(1)
                ?.let(RawkumaSite::normalizeCoverUrl)
            val description = descriptionTag.find(suffix)?.groupValues?.get(1)
                ?.let(::cleanText)
                .orEmpty()
            val status = statusTag.find(suffix)?.groupValues?.get(1)
                ?.let(::cleanText)
                ?.takeIf { it.isNotEmpty() }
            RawkumaWork(
                slug = slug,
                title = title,
                coverUrl = cover,
                description = description,
                status = status
            )
        }.distinctBy { it.slug }

        val hasNoResults = html.contains("No results", ignoreCase = true) ||
            html.contains("Nothing found", ignoreCase = true)
        if (items.isEmpty() && !hasNoResults && html.isNotBlank()) {
            throw RawkumaParseException("Rawkuma 搜索结果结构无法识别")
        }
        return RawkumaSearchPage(items = items, hasNextPage = false)
    }

    fun hasNextPage(html: String, currentPage: Int): Boolean {
        val expected = (currentPage + 1).toString()
        return nextPageCall.findAll(html).any { it.groupValues[1] == expected }
    }

    fun parseNonce(html: String): String? {
        val patterns = listOf(
            Regex("""name=["']search_nonce["'][^>]*value=["']([^"']+)["']""", RegexOption.IGNORE_CASE),
            Regex("""value=["']([^"']+)["'][^>]*name=["']search_nonce["']""", RegexOption.IGNORE_CASE)
        )
        return patterns.firstNotNullOfOrNull { pattern ->
            pattern.find(html)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }
        }
    }

    fun parseDetail(slug: String, html: String): RawkumaDetail {
        val scripts = Regex(
            """<script[^>]+type=["']application/ld\+json["'][^>]*>(.*?)</script>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).findAll(html).map { it.groupValues[1].trim() }

        val book = scripts.mapNotNull { script ->
            runCatching { json.parseToJsonElement(script) as? JsonObject }.getOrNull()
        }.firstOrNull { element ->
            val types = element["@type"]
            types is JsonArray && types.any {
                (it as? JsonPrimitive)?.contentOrNull == "Book"
            } || (types as? JsonPrimitive)?.contentOrNull == "Book"
        } ?: throw RawkumaParseException("Rawkuma 作品详情缺少结构化元数据")

        val title = book.string("headline")
            ?: book.string("name")
            ?: throw RawkumaParseException("Rawkuma 作品详情缺少标题")
        val image = when (val value = book["image"]) {
            is JsonObject -> value.string("url")
            is JsonPrimitive -> value.contentOrNull
            else -> null
        }?.let(RawkumaSite::normalizeCoverUrl)
        val author = when (val value = book["author"]) {
            is JsonObject -> value.string("name")
            is JsonPrimitive -> value.contentOrNull
            is JsonArray -> value.firstOrNull().let { element ->
                when (element) {
                    is JsonObject -> element.string("name")
                    is JsonPrimitive -> element.contentOrNull
                    else -> null
                }
            }
            else -> null
        }
        val tags = when (val value = book["genre"]) {
            is JsonArray -> value.mapNotNull {
                (it as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)
            }
            is JsonPrimitive -> listOfNotNull(value.contentOrNull)
            else -> emptyList()
        }
        return RawkumaDetail(
            slug = slug,
            title = cleanText(title),
            author = author?.let(::cleanText)?.takeIf { it.isNotEmpty() },
            coverUrl = image,
            description = cleanText(book.string("description").orEmpty()),
            status = book.string("creativeWorkStatus")?.let(::cleanText),
            tags = tags,
            chapters = parseChapters(slug, html)
        )
    }

    fun parseChapters(slug: String, html: String): List<RawkumaChapter> {
        val marker = "chapter-number="
        val positions = buildList {
            var index = html.indexOf(marker)
            while (index >= 0) {
                add(index)
                index = html.indexOf(marker, index + marker.length)
            }
        }
        val chapterLink = Regex(
            """/manga/${Regex.escape(slug)}/(chapter-[^/"']+)/"""
        )
        val timeTag = Regex("""<time\b[^>]*datetime=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        val textSpan = Regex("""<span[^>]*>([^<]+)</span>""", RegexOption.IGNORE_CASE)
        val lockedMarker = Regex(
            """data-(?:locked|premium|vip)=["'](?:true|1)["']|aria-label=["'](?:locked|premium|vip)["']""",
            RegexOption.IGNORE_CASE
        )

        return positions.mapIndexedNotNull { index, position ->
            val number = valueAfter(html, position + marker.length) ?: return@mapIndexedNotNull null
            val end = positions.getOrNull(index + 1) ?: (position + 6000).coerceAtMost(html.length)
            val block = html.substring(position, end)
            val link = chapterLink.find(block)?.groupValues?.get(1)
                ?.let(RawkumaSite::normalizeChapterId)
                ?: return@mapIndexedNotNull null
            val title = textSpan.findAll(block.substringAfter(link, ""))
                .mapNotNull { cleanText(it.groupValues[1]).takeIf(String::isNotEmpty) }
                .firstOrNull()
                ?: "Chapter $number"
            val locked = lockedMarker.containsMatchIn(block)
            RawkumaChapter(
                id = link,
                number = number,
                title = title,
                publishedAt = timeTag.find(block)?.groupValues?.get(1)?.let(::cleanText),
                locked = locked,
                lockReason = if (locked) LOCK_REASON else null
            )
        }.distinctBy { it.id }
    }

    fun parseChapterContent(chapterId: String, html: String): RawkumaChapterContent {
        val section = Regex(
            """<section\b[^>]*data-image-data=[^>]*>.*?</section>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        ).find(html)?.value
        val sectionLocked = section?.let(::hasLockedMarker) == true ||
            Regex(
                """(?:chapterLocked|chapter_locked)\s*[:=]\s*(?:true|1)""",
                RegexOption.IGNORE_CASE
            ).containsMatchIn(html)
        if (sectionLocked) {
            return RawkumaChapterContent(
                id = chapterId,
                imageUrls = emptyList(),
                locked = true,
                lockReason = LOCK_REASON
            )
        }
        if (section == null) {
            throw RawkumaParseException("Rawkuma 章节页缺少图片内容")
        }
        val images = imageTag.findAll(section)
            .mapNotNull { RawkumaSite.normalizeImageUrl(it.groupValues[1]) }
            .map { it }
            .toList()
            .distinct()
        if (images.isEmpty()) throw RawkumaParseException("Rawkuma 章节页未找到公开图片")
        return RawkumaChapterContent(id = chapterId, imageUrls = images)
    }

    private fun hasLockedMarker(html: String): Boolean =
        Regex(
            """data-(?:locked|premium|vip)=["'](?:true|1)["']|aria-label=["'](?:locked|premium|vip)["']""",
            RegexOption.IGNORE_CASE
        ).containsMatchIn(html)

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun valueAfter(html: String, start: Int): String? {
        val quoteIndex = html.indexOfAny(charArrayOf('\'', '"'), start)
        if (quoteIndex < 0 || quoteIndex - start > 3) return null
        val quote = html[quoteIndex]
        val end = html.indexOf(quote, quoteIndex + 1)
        if (end < 0) return null
        return cleanText(html.substring(quoteIndex + 1, end)).takeIf { it.isNotEmpty() }
    }

    private fun cleanText(raw: String): String =
        decodeHtml(raw.replace(Regex("<[^>]+>"), " "))
            .replace(Regex("\\s+"), " ")
            .trim()

    private fun decodeHtml(raw: String): String {
        var text = raw
        val named = mapOf(
            "&amp;" to "&",
            "&quot;" to "\"",
            "&#039;" to "'",
            "&apos;" to "'",
            "&lt;" to "<",
            "&gt;" to ">",
            "&hellip;" to "…",
            "&#8211;" to "–",
            "&#8212;" to "—",
            "&#8220;" to "“",
            "&#8221;" to "”",
            "&#8216;" to "‘",
            "&#8217;" to "’",
            "&#038;" to "&"
        )
        named.forEach { (entity, value) -> text = text.replace(entity, value, ignoreCase = true) }
        return Regex("""&#(\d+);""").replace(text) { match ->
            match.groupValues[1].toIntOrNull()
                ?.takeIf { Character.isValidCodePoint(it) }
                ?.let { String(Character.toChars(it)) }
                ?: match.value
        }
    }

    const val LOCK_REASON = "本章需要登录、购买或解锁后才能在官网阅读。"
}
