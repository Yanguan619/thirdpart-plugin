package com.dsh.vbz.plugin.zymk

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import java.net.URI
import java.util.Locale

/**
 * 原生阅读数据解析（纯函数、不访问网络）：
 *
 * 1. zymk 章节 301 Location -> `www.kanman.com/{comicId}/{file}.html` 的 comicId/file；
 * 2. kanman 作品页 `#j_chapter_list li.item.lock` 锁定标记（Mihon 同款权威来源）；
 * 3. kanman `api/getchapterinfov2` 的 `data.current_chapter.chapter_img_list` 与
 *    `price`/`is_vip` 锁定字段。
 *
 * 不解析章节正文文字；图片地址仅做官方域与 https 规范化。
 */
object ZymkReaderParser {
    private val JSON = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }
    private val DOT = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    private val KANMAN_LIST = Regex(
        """<(?:ol|ul)\b[^>]*\bid=["']j_chapter_list["'][^>]*>(.*?)</(?:ol|ul)>""",
        DOT
    )
    private val LIST_ITEM = Regex("""<li\b([^>]*)>(.*?)</li>""", DOT)
    private val ANCHOR = Regex("""<a\b([^>]*)>(.*?)</a>""", DOT)
    private val HREF_FILE = Regex("""/(\d+)/([A-Za-z0-9._-]+)\.html""")
    private val KANMAN_COMIC_ID = Regex("""^[1-9]\d{0,11}$""")

    /**
     * 解析 zymk 章节 301 的 Location 或任意 kanman 章节地址。
     * 仅接受 kanman.com 及其子域的 `/{comicId}/{file}.html`；其他域名/格式抛出可读异常。
     */
    fun parseKanmanRef(location: String): ZymkKanmanRef {
        val raw = location.trim()
        if (raw.isEmpty()) throw ZhiyinMankeException(ZymkErrors.chapterRedirectFailed())
        val candidate = when {
            raw.startsWith("//") -> "https:$raw"
            raw.startsWith("/") -> "https://www.kanman.com$raw"
            raw.startsWith("http://", ignoreCase = true) ||
                raw.startsWith("https://", ignoreCase = true) -> raw
            else -> "https://www.kanman.com/$raw"
        }
        val uri = runCatching { URI(candidate) }.getOrNull()
            ?: throw ZhiyinMankeException(ZymkErrors.chapterRedirectFailed())
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") {
            throw ZhiyinMankeException(ZymkErrors.chapterRedirectFailed())
        }
        if (!ZymkSite.isKanmanHost(uri.host)) {
            throw ZhiyinMankeException(ZymkErrors.chapterRedirectInvalid())
        }
        val segments = uri.rawPath.orEmpty().split('/').filter { it.isNotBlank() }
        if (segments.size != 2) throw ZhiyinMankeException(ZymkErrors.chapterRedirectFailed())
        val comicId = segments[0]
        val fileSegment = segments[1]
        if (!KANMAN_COMIC_ID.matches(comicId)) {
            throw ZhiyinMankeException(ZymkErrors.chapterRedirectFailed())
        }
        if (!fileSegment.endsWith(".html", ignoreCase = true)) {
            throw ZhiyinMankeException(ZymkErrors.chapterRedirectFailed())
        }
        val file = fileSegment.substring(0, fileSegment.length - ".html".length)
        if (!ZymkSite.isValidKanmanFile(file)) {
            throw ZhiyinMankeException(ZymkErrors.chapterRedirectFailed())
        }
        return ZymkKanmanRef(
            comicId = comicId,
            chapterFile = file,
            chapterUrl = "https://www.kanman.com/$comicId/$file.html"
        )
    }

    /**
     * 解析 kanman 作品页章节列表的锁定标记，key 为章节 file（不含 `.html`）。
     * `li.item.lock`（或任意 class 含 lock）为锁定；页面缺失/结构变化时返回空 map，
     * 由调用方回退到 chapterinfo 的 price/is_vip 判定。
     */
    fun parseKanmanLocks(html: String): Map<String, ZymkKanmanChapterLock> {
        val container = KANMAN_LIST.find(html)?.groupValues?.get(1) ?: return emptyMap()
        val result = LinkedHashMap<String, ZymkKanmanChapterLock>()
        for (item in LIST_ITEM.findAll(container)) {
            val attrs = ZymkParser.parseAttributes(item.groupValues[1])
            val classes = attrs["class"].orEmpty().split(' ').filter { it.isNotBlank() }
            val locked = classes.any { it == "lock" }
            val body = item.groupValues[2]
            val anchor = ANCHOR.find(body) ?: continue
            val anchorAttrs = ZymkParser.parseAttributes(anchor.groupValues[1])
            val href = anchorAttrs["href"].orEmpty()
            val file = HREF_FILE.find(href)?.groupValues?.get(2)
                ?.takeIf { ZymkSite.isValidKanmanFile(it) }
                ?: continue
            val title = ZymkParser.cleanText(anchorAttrs["title"].orEmpty())
                .ifBlank { ZymkParser.cleanText(anchor.groupValues[2]) }
            val existing = result[file]
            result[file] = ZymkKanmanChapterLock(
                chapterFile = file,
                title = title.ifBlank { existing?.title.orEmpty() },
                locked = locked || (existing?.locked == true)
            )
        }
        return result
    }

    /**
     * 解析 `api/getchapterinfov2` 响应。
     *
     * - `status != 0`（例如 404 章节不存在）给出可读错误；
     * - `data` 非对象 / `current_chapter` 缺失 / JSON 损坏给出「数据格式异常」；
     * - `price > 0` 或 `is_vip > 0` 视为锁定：丢弃图片列表，绝不提供给阅读器；
     * - 免费章节只保留官方图片域 https 图片链接。
     */
    fun parseChapterInfo(json: String): ZymkChapterContent {
        val body = json.trim()
        if (body.isEmpty()) throw ZhiyinMankeParseException(ZymkErrors.chapterFormat())
        val envelope = try {
            JSON.decodeFromString(ChapterApiEnvelope.serializer(), body)
        } catch (e: SerializationException) {
            throw ZhiyinMankeParseException(ZymkErrors.chapterFormat())
        } catch (e: IllegalArgumentException) {
            throw ZhiyinMankeParseException(ZymkErrors.chapterFormat())
        }
        val status = envelope.status
            ?: throw ZhiyinMankeParseException(ZymkErrors.chapterFormat())
        if (status != 0) {
            val message = envelope.message.ifBlank { envelope.msg }
            throw ZhiyinMankeException(ZymkErrors.chapterApiStatus(status, message))
        }
        val data = envelope.data as? JsonObject
            ?: throw ZhiyinMankeParseException(ZymkErrors.chapterFormat())
        val current = try {
            JSON.decodeFromJsonElement(ChapterApiData.serializer(), data).currentChapter
        } catch (e: SerializationException) {
            throw ZhiyinMankeParseException(ZymkErrors.chapterFormat())
        } catch (e: IllegalArgumentException) {
            throw ZhiyinMankeParseException(ZymkErrors.chapterFormat())
        } ?: throw ZhiyinMankeParseException(ZymkErrors.chapterFormat())

        val locked = current.price > 0 || current.isVip > 0
        val images = if (locked) {
            emptyList()
        } else {
            current.chapterImgList.mapNotNull { ZymkSite.normalizeChapterImageUrl(it) }
        }
        return ZymkChapterContent(
            chapterName = ZymkParser.cleanText(current.chapterName),
            chapterFile = current.chapterNewId.trim(),
            locked = locked,
            lockReason = if (locked) ZymkErrors.chapterLocked() else null,
            imageUrls = images,
            price = current.price,
            isVip = current.isVip > 0
        )
    }

    @Serializable
    private data class ChapterApiEnvelope(
        val status: Int? = null,
        val message: String = "",
        val msg: String = "",
        val data: JsonElement? = null
    )

    @Serializable
    private data class ChapterApiData(
        @SerialName("current_chapter") val currentChapter: ChapterApiCurrent? = null
    )

    @Serializable
    private data class ChapterApiCurrent(
        @SerialName("chapter_name") val chapterName: String = "",
        @SerialName("chapter_newid") val chapterNewId: String = "",
        val price: Int = 0,
        @SerialName("is_vip") val isVip: Int = 0,
        @SerialName("chapter_img_list") val chapterImgList: List<String?> = emptyList()
    )
}
