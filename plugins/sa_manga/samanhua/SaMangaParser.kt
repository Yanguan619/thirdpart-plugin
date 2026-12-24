package com.dsh.vbz.plugin.samanhua

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.util.Locale

/**
 * 飒漫画公开 SSR/JSON 元数据解析（纯 Kotlin，不联网）。
 *
 * 只读取公开作品信息、章节列表与公开章节页的图片地址；不读取/不请求付费章节图片，
 * 不解析章节正文文本。锁定判定见 [isChapterLocked]：只有公开元数据明确为免费
 * （islock/isbuy/price/download_price 全为 0）才视为可原生阅读。
 */
object SaMangaParser {

    // ---------- 详情 ----------

    fun parseDetail(html: String, fallbackId: String): SaMangaDetail {
        val nuxt = SaMangaNuxt.parse(html)
        val data = (nuxt["data"] as? List<*>)?.firstOrNull() as? Map<*, *>
            ?: throw SaMangaParseException("详情页缺少 data 数据")
        val comic = data["cartoonDetail"] as? Map<*, *>
            ?: throw SaMangaParseException("详情页缺少作品信息（cartoonDetail）")
        val id = SaMangaSite.normalizeComicId(comic.str("comic_id"))
            ?: SaMangaSite.normalizeComicId(fallbackId)
            ?: throw SaMangaParseException("详情页缺少有效的作品编号")
        val title = SaMangaText.oneLine(comic.str("comic_name"))
        if (title.isEmpty()) throw SaMangaParseException("详情页缺少作品标题")
        val author = SaMangaText.oneLine(comic.str("comic_author"))
        val description = SaMangaText.paragraph(comic.str("comic_desc"))
        val tags = (comic["comic_type_new"] as? List<*>).orEmpty()
            .mapNotNull { (it as? Map<*, *>)?.let { tag -> SaMangaText.oneLine(tag.str("name")) } }
            .filter { it.isNotEmpty() }
            .distinct()
        val status = when (comic.long("comic_status")) {
            1L -> "连载中"
            2L -> "已完结"
            else -> ""
        }
        val updateStatus = SaMangaText.oneLine(comic.str("update_status_str"))
        val popularityRaw = comic.str("renqi")
        val popularity = formatCount(popularityRaw)
        val followers = comic.str("num_fans").trim()
        val latestChapter = SaMangaText.oneLine(comic.str("last_chapter_name"))
        val chapters = parseChapters(comic["comic_chapter"] as? List<*>)
        return SaMangaDetail(
            id = id,
            title = title,
            author = author,
            coverUrl = SaMangaSite.coverUrl(id),
            description = description,
            status = status,
            updateStatus = updateStatus,
            tags = tags,
            popularity = popularity,
            followers = followers,
            latestChapter = latestChapter,
            chapters = chapters
        )
    }

    private data class RawChapter(val chapter: SaMangaChapter, val order: Int)

    private fun parseChapters(raw: List<*>?): List<SaMangaChapter> {
        if (raw == null) return emptyList()
        val list = ArrayList<RawChapter>(raw.size)
        raw.forEachIndexed { index, item ->
            val map = item as? Map<*, *> ?: return@forEachIndexed
            val id = SaMangaSite.normalizeChapterId(map.str("chapter_id")) ?: return@forEachIndexed
            val title = SaMangaText.oneLine(map.str("chapter_name")).ifBlank { "章节 $id" }
            val price = map.long("price")?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt() ?: 0
            val locked = isChapterLocked(map)
            list.add(
                RawChapter(
                    chapter = SaMangaChapter(
                        id = id,
                        title = title,
                        locked = locked,
                        lockReason = lockReason(locked, price),
                        price = price,
                        sort = map.long("chapter_sort_num")
                    ),
                    order = index
                )
            )
        }
        if (list.isEmpty()) return emptyList()
        // 官网 SSR 的 comic_chapter 为新→旧；优先按公开的 chapter_sort_num 升序排成阅读顺序，
        // 任一章节缺少 sort 时退回“反转 SSR 顺序”，不臆造顺序。
        val sorted = if (list.all { it.chapter.sort != null }) {
            list.sortedWith(compareBy<RawChapter> { it.chapter.sort ?: 0L }.thenBy { it.order })
        } else {
            list.sortedByDescending { it.order }
        }
        val dedup = LinkedHashMap<String, SaMangaChapter>()
        for (entry in sorted) {
            if (!dedup.containsKey(entry.chapter.id)) dedup[entry.chapter.id] = entry.chapter
        }
        return dedup.values.toList()
    }

    // ---------- 章节页图片列表 ----------

    fun parseChapterPages(html: String, fallbackChapterId: String): SaMangaChapterContent {
        val nuxt = SaMangaNuxt.parse(html)
        val data = (nuxt["data"] as? List<*>)?.firstOrNull() as? Map<*, *>
            ?: throw SaMangaParseException("章节页缺少 data 数据")
        val thisChapter = data["thisChapter"] as? Map<*, *>
        val rawImageList = data["chapterImageList"] as? List<*>
        if (thisChapter == null && rawImageList == null) {
            throw SaMangaParseException("章节页缺少章节数据（thisChapter / chapterImageList）")
        }
        val chapterId = SaMangaSite.normalizeChapterId(thisChapter?.str("chapter_id"))
            ?: SaMangaSite.normalizeChapterId(fallbackChapterId)
            ?: throw SaMangaParseException("章节页缺少有效的章节编号")
        val title = SaMangaText.oneLine(thisChapter?.str("chapter_name")).ifBlank { "章节 $chapterId" }

        // 无法读取元数据时按锁定处理（不请求图片）。
        val metaLocked = if (thisChapter == null) true else isChapterLocked(thisChapter)
        val price = thisChapter?.long("price")?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt() ?: 0
        val endNum = thisChapter?.long("end_num") ?: 0L

        val imageUrls = rawImageList.orEmpty().mapNotNull { item ->
            val base = (item as? Map<*, *>)?.str("base") ?: return@mapNotNull null
            val cleaned = SaMangaText.decode(base).trim()
            cleaned.takeIf { it.isNotEmpty() }
        }

        if (thisChapter == null) {
            return SaMangaChapterContent(
                chapterId = chapterId,
                title = title,
                locked = true,
                lockReason = "章节信息不完整，无法确认是否公开；请到官方页面查看。",
                imageUrls = emptyList()
            )
        }
        if (metaLocked) {
            return SaMangaChapterContent(
                chapterId = chapterId,
                title = title,
                locked = true,
                lockReason = lockReason(true, price),
                imageUrls = emptyList()
            )
        }
        // 防御：公开章节若返回的图片列表明显少于公开页数（常见于付费占位页 1 张），
        // 视为受限/不完整，不请求图片，交回官方页面。
        if (endNum > 1L && imageUrls.size <= 1) {
            return SaMangaChapterContent(
                chapterId = chapterId,
                title = title,
                locked = true,
                lockReason = "章节图片列表不完整或为受限章节，请到官方页面查看。",
                imageUrls = emptyList()
            )
        }
        return SaMangaChapterContent(
            chapterId = chapterId,
            title = title,
            locked = false,
            lockReason = null,
            imageUrls = imageUrls
        )
    }

    // ---------- 搜索 JSON ----------

    fun parseSearch(body: String, pageSize: Int, pageNum: Int): SaMangaSearchPage {
        val root = parseJsonObject(body, "搜索接口")
        val code = (root["code"] as? JsonPrimitive)?.contentOrNull
        if (code != null && code != "200") {
            val message = (root["message"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            throw SaMangaException("搜索接口返回异常（${message.ifBlank { "code=$code" }}）")
        }
        val data = root["data"] as? JsonObject
            ?: throw SaMangaParseException("搜索接口缺少 data")
        val list = data["list"] as? JsonArray
            ?: throw SaMangaParseException("搜索接口缺少结果列表（data.list）")
        val results = list.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            parseSearchItem(obj)
        }.distinctBy { it.id }
        return SaMangaSearchPage(
            results = results,
            pageNum = pageNum,
            hasMore = results.size >= pageSize
        )
    }

    private fun parseSearchItem(obj: JsonObject): SaMangaSearchResult? {
        val id = SaMangaSite.normalizeComicId(obj.str("cartoon_id"))
            ?: SaMangaSite.normalizeComicId(obj.str("comic_id"))
            ?: return null
        val title = SaMangaText.oneLine(obj.str("cartoon_name").ifBlank { obj.str("comic_name") })
        if (title.isEmpty()) return null
        val author = SaMangaText.oneLine(
            obj.str("cartoon_author_list_name").ifBlank {
                obj.str("cartoon_author").ifBlank { obj.str("author_name") }
            }
        )
        val latest = SaMangaText.oneLine(
            obj.str("last_chapter_name").ifBlank { obj.str("lastchapter_title") }
        )
        return SaMangaSearchResult(
            id = id,
            title = title,
            author = author,
            coverUrl = SaMangaSite.coverUrl(id),
            latestChapter = latest,
            popularity = formatCount(obj.str("count_num")),
            score = obj.str("comic_score").trim()
        )
    }

    // ---------- 首页推荐 JSON（搜索服务不可用时的公开目录/本地匹配） ----------

    fun parseRecommendComics(body: String): List<SaMangaSearchResult> {
        val root = parseJsonObject(body, "推荐接口")
        val data = root["data"] as? JsonArray
            ?: throw SaMangaParseException("推荐接口缺少 data")
        val result = ArrayList<SaMangaSearchResult>()
        for (section in data) {
            val sectionObj = section as? JsonObject ?: continue
            val comics = sectionObj["comic_info"] as? JsonArray ?: continue
            for (element in comics) {
                val obj = element as? JsonObject ?: continue
                val id = SaMangaSite.normalizeComicId(obj.str("comic_id")) ?: continue
                val title = SaMangaText.oneLine(obj.str("comic_name"))
                if (title.isEmpty()) continue
                val author = SaMangaText.oneLine(obj.str("author_name"))
                val latest = SaMangaText.oneLine(
                    obj.str("lastchapter_title").ifBlank { obj.str("last_chapter_name") }
                )
                result.add(
                    SaMangaSearchResult(
                        id = id,
                        title = title,
                        author = author,
                        coverUrl = SaMangaSite.coverUrl(id),
                        latestChapter = latest,
                        popularity = formatCount(obj.str("count_num")),
                        score = obj.str("comic_score").trim()
                    )
                )
            }
        }
        return result
    }

    /**
     * 公开推荐目录内的本地匹配（搜索服务 404 时的原生降级）。
     * 关键词按空白分词，全部 token 需出现在「标题 + 作者 + 最新章节」中（忽略大小写）。
     */
    fun matchCatalog(catalog: List<SaMangaSearchResult>, query: String): List<SaMangaSearchResult> {
        val tokens = query.trim().lowercase(Locale.ROOT)
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        return catalog.filter { item ->
            val haystack = buildString {
                append(item.title).append(' ').append(item.author).append(' ').append(item.latestChapter)
            }.lowercase(Locale.ROOT)
            tokens.all { haystack.contains(it) }
        }
    }

    // ---------- 锁定判定 ----------

    /**
     * 章节是否锁定（付费/需登录/状态不明）。
     *
     * 实测（2026-12-20）：
     * - 公开章节：islock=0、isbuy=0、price=0、download_price=0（chapter_charge_status 可能非 0，
     *   例如 107280 第 1 话/108469 第 1 话为免费，因此不能用 charge_status 单独判锁）；
     * - 付费章节：isbuy=1、price>0、download_price>0，SSR 的 chapterImageList 只有 1 张占位图；
     * - 任一锁定字段缺失/非数字时按锁定处理，绝不猜测为免费。
     */
    fun isChapterLocked(chapter: Map<*, *>): Boolean {
        val isLock = chapter.long("islock") ?: return true
        val isBuy = chapter.long("isbuy") ?: return true
        val price = chapter.long("price") ?: return true
        val downloadPrice = chapter.long("download_price") ?: return true
        return isLock != 0L || isBuy != 0L || price > 0L || downloadPrice > 0L
    }

    fun lockReason(locked: Boolean, price: Int): String? = when {
        !locked -> null
        price > 0 -> "付费章节（${price}），需在官方页面登录/购买后阅读"
        else -> "本章已锁定，需在官方页面登录、购买或解锁后阅读"
    }

    // ---------- 工具 ----------

    fun formatCount(raw: String): String {
        val value = raw.trim()
        if (value.isEmpty()) return ""
        val number = value.toLongOrNull() ?: return value
        return when {
            number >= 100_000_000L -> String.format(Locale.ROOT, "%.2f亿", number / 100_000_000.0)
            number >= 10_000L -> String.format(Locale.ROOT, "%.2f万", number / 10_000.0)
            else -> number.toString()
        }
    }

    private fun parseJsonObject(body: String, label: String): JsonObject {
        if (body.isBlank()) throw SaMangaParseException("$label 返回了空内容")
        val element = try {
            Json.parseToJsonElement(body)
        } catch (e: Exception) {
            throw SaMangaParseException("$label 返回的不是有效 JSON", e)
        }
        return element as? JsonObject ?: throw SaMangaParseException("$label 返回的 JSON 不是对象")
    }

    private fun JsonObject.str(key: String): String =
        (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

    private fun Map<*, *>.str(key: String): String = when (val value = this[key]) {
        is String -> value
        is Number, is Boolean -> value.toString()
        else -> ""
    }

    private fun Map<*, *>.long(key: String): Long? = when (val value = this[key]) {
        is Number -> value.toLong()
        is String -> value.trim().toLongOrNull()
        is Boolean -> if (value) 1L else 0L
        else -> null
    }
}
