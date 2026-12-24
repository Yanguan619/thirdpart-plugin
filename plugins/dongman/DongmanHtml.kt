package com.dsh.vbz.plugin

/** 公开章节页的分类结果：图片列表、锁定页或无法识别。 */
sealed interface DongmanChapterResult {
    /** 公开章节页解析出的图片列表；为空表示页面可读但暂无图片。 */
    data class Images(val urls: List<String>) : DongmanChapterResult

    /** 网站返回锁定/付费/登录提示，或重定向回作品目录页。 */
    data class Locked(val reason: String) : DongmanChapterResult

    /** 既不是章节阅读页，也没有明确的锁定提示（例如站点改版或错误页）。 */
    data object Unavailable : DongmanChapterResult
}

/**
 * 解析咚漫官网公开页面：
 *
 * - 搜索页与作品详情/目录页：只读取书名、作者、分类、简介、封面地址、章节链接与锁定标记；
 * - 公开章节阅读页：只读取 `#_imageList > img` 的 `data-url` 图片地址列表。
 *
 * 不抓取正文文字，不解析登录/付费页内容，不请求任何需要账号态的接口。
 */
object DongmanHtml {
    private const val BASE = "https://www.dongmanmanhua.cn"
    private val DOTALL_IC = setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)
    private val IC = setOf(RegexOption.IGNORE_CASE)

    /** 目录章节条目上的锁定样式/属性关键字（防御性识别；匿名公开目录通常不会出现锁定章节）。 */
    private val LOCK_CLASS_MARKERS = listOf("lock", "coin", "pay", "wait", "charge", "vip", "buy")
    private val LOCK_ATTR_NAME = Regex(
        """\b(data-[a-z0-9-]*(?:lock|pay|coin|vip|buy|purchase|free|wait)[a-z0-9-]*)\s*=\s*["']([^"']*)["']""",
        IC
    )
    private val LOCK_TEXT_MARKERS = listOf(
        "等待免费",
        "付费章节",
        "付费阅读",
        "收费章节",
        "咚币解锁",
        "解锁本章",
        "解锁后",
        "立即购买",
        "购买本章",
        "购买后",
        "需购买",
        "需登录",
        "登录后阅读",
        "登录后免费",
        "会员章节",
        "VIP章节"
    )

    /** 锁定页（无图片列表时）才检查的付费/登录墙文案，避免把普通阅读页头部的“登录/咚币充值”误判为锁定。 */
    private val LOCK_PAGE_MARKERS = listOf(
        "等待免费",
        "购买本章",
        "购买后",
        "购买即可",
        "付费章节",
        "付费阅读",
        "收费章节",
        "咚币解锁",
        "解锁本章",
        "解锁后",
        "立即购买",
        "登录后阅读",
        "登录后即可",
        "登录后免费",
        "需要登录",
        "请先登录",
        "试读",
        "充值咚币"
    )

    fun parseSearch(html: String): List<DongmanSearchResult> {
        val itemRegex = Regex(
            """<li[^>]*\bid=["']title_li_(\d+)["'][^>]*>(.*?)</li>""",
            DOTALL_IC
        )
        return itemRegex.findAll(html).mapNotNull { match ->
            val titleNo = match.groupValues[1]
            val block = match.groupValues[2]
            val anchor = Regex(
                """<a[^>]*\bclass=["'][^"']*\bcard_item\b[^"']*["'][^>]*>""",
                IC
            ).find(block)?.value
                ?: Regex(
                    """<a[^>]*\bhref=["'][^"']*/episodeList\?titleNo=\d+[^"']*["'][^>]*>""",
                    IC
                ).find(block)?.value
                ?: return@mapNotNull null
            val title = elementText(block, "p", "subj")
            if (title.isBlank()) return@mapNotNull null
            val imgTag = Regex("""<img[^>]*>""", IC).find(block)?.value
            val coverRaw = imgTag?.let { attr(it, "src") ?: attr(it, "data-src") }
            DongmanSearchResult(
                titleNo = titleNo,
                title = title,
                author = elementText(block, "p", "author"),
                genre = elementText(block, "span", "genre"),
                coverUrl = normalizeUrl(coverRaw),
                url = normalizeUrl(attr(anchor, "href"))
                    .ifBlank { "$BASE/episodeList?titleNo=$titleNo" }
            )
        }.toList()
    }

    fun parseWork(html: String, titleNo: String): DongmanWork {
        val title = elementText(html, "h1", "subj")
        val authorBlock = elementBlock(html, "span", "author")
            .replace(Regex("""<a[^>]*>.*?</a>""", DOTALL_IC), "")
        val cover = Regex(
            """<span[^>]*\bclass=["'][^"']*\bthmb\b[^"']*["'][^>]*>\s*<img[^>]*>""",
            DOTALL_IC
        ).find(html)?.value?.let { img ->
            attr(img, "src") ?: attr(img, "data-src")
        }
        return DongmanWork(
            titleNo = titleNo,
            title = title,
            author = clean(authorBlock),
            genre = elementText(html, "h2", "genre"),
            summary = elementText(html, "p", "summary"),
            updateNote = elementText(html, "p", "day_info"),
            coverUrl = normalizeUrl(cover),
            url = "$BASE/episodeList?titleNo=$titleNo",
            episodes = parseEpisodes(html)
        )
    }

    /**
     * 解析公开目录页中的章节条目（按话数升序）。
     *
     * 条目内若出现锁定/付费样式、属性或文案，会标记为 locked 并给出中文原因；
     * 正常公开章节保持 unlocked。匿名目录不返回付费章节时这里不会凭空伪造章节。
     */
    fun parseEpisodes(html: String): List<DongmanEpisode> {
        val episodeRegex = Regex(
            """<li\b([^>]*\bid=["']episode_(\d+)["'][^>]*)>(.*?)</li>""",
            DOTALL_IC
        )
        return episodeRegex.findAll(html).mapNotNull { match ->
            val episodeNo = match.groupValues[2]
            val attrs = match.groupValues[1]
            val block = match.groupValues[3]
            val href = Regex(
                """\bhref=["']([^"']*viewer\?[^"']*)["']""",
                IC
            ).find(block)?.groupValues?.get(1)
            if (href.isNullOrBlank()) return@mapNotNull null
            val titleBlock = Regex(
                """<span[^>]*\bclass=["'][^"']*\bsubj\b[^"']*["'][^>]*>(.*?)</span>\s*<span[^>]*\bclass=["'][^"']*\bmanage_blank\b[^"']*["'][^>]*>""",
                DOTALL_IC
            ).find(block)?.groupValues?.get(1)
            val altTitle = Regex(
                """<img[^>]*\balt=["']([^"']*)["']""",
                IC
            ).find(block)?.groupValues?.get(1)?.let(::decode).orEmpty()
            val title = clean(titleBlock.orEmpty())
                .ifBlank { altTitle }
                .ifBlank { "第${episodeNo}话" }
            val lockReason = detectEpisodeLock(attrs, block)
            DongmanEpisode(
                episodeNo = episodeNo,
                title = title,
                date = elementText(block, "span", "date"),
                url = normalizeUrl(href),
                locked = lockReason != null,
                lockReason = lockReason
            )
        }.sortedWith(EPISODE_ORDER).toList()
    }

    /** 目录分页排序：按话数数值升序，非数字话号排在后面。 */
    fun sortEpisodes(episodes: Iterable<DongmanEpisode>): List<DongmanEpisode> =
        episodes.sortedWith(EPISODE_ORDER)

    private val EPISODE_ORDER: Comparator<DongmanEpisode> = compareBy(
        { it.episodeNo.toIntOrNull() ?: Int.MAX_VALUE },
        { it.episodeNo }
    )

    /**
     * 从目录分页（div.paginate）解析“下一页”的绝对地址。
     *
     * 站点分页以当前页 `<span class='on'>N</span>` 标记当前页，下一页是 `page=N+1`
     * 的链接；最后一页没有 N+1 链接。返回地址必须是咚漫官方域 https 链接且 title_no 一致。
     */
    fun parseNextCatalogPage(html: String, titleNo: String): String? {
        val paginator = Regex(
            """<div[^>]*\bclass=["'][^"']*\bpaginate\b[^"']*["'][^>]*>(.*?)</div>""",
            DOTALL_IC
        ).find(html)?.groupValues?.get(1) ?: return null
        val current = Regex(
            """<span[^>]*\bclass=["'][^"']*\bon\b[^"']*["'][^>]*>\s*(\d+)\s*</span>""",
            IC
        ).find(paginator)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val target = current + 1
        val nextHref = Regex("""<a\b[^>]*\bhref=["']([^"']+)["'][^>]*>""", IC)
            .findAll(paginator)
            .map { decode(it.groupValues[1]).trim() }
            .firstOrNull { href ->
                val page = Regex("""[?&]page=(\d+)""").find(href)?.groupValues?.get(1)?.toIntOrNull()
                val title = Regex("""[?&]title_no=(\d+)""").find(href)?.groupValues?.get(1)
                page == target && (title == null || title == titleNo)
            } ?: return null
        val normalized = normalizeUrl(nextHref)
        if (!normalized.startsWith("https://")) return null
        val uri = runCatching { java.net.URI(normalized) }.getOrNull() ?: return null
        if (!DongmanSite.isOfficialHost(uri.host)) return null
        return normalized
    }

    /**
     * 分类一个公开章节页（已跟随重定向后的最终 URL + HTML）。
     *
     * - 最终 URL 落在作品目录 `/list`：说明该章在匿名态不可读（302 回目录），按锁定处理；
     * - `#_imageList` 有图片：返回图片 URL；
     * - 存在阅读页容器但无图片：返回空图片列表（由共享阅读器显示“本章暂无图片页面”）；
     * - 既不是阅读页又包含购买/登录墙文案：按锁定处理；
     * - 其余：无法识别。
     */
    fun parseChapterPage(html: String, finalUrl: String? = null): DongmanChapterResult {
        val path = runCatching { java.net.URI(finalUrl.orEmpty()).path }.getOrNull().orEmpty()
        if (path.endsWith("/list") || path.endsWith("/list/")) {
            return DongmanChapterResult.Locked(DongmanErrors.LOCKED_REDIRECT)
        }
        val images = parseChapterImages(html)
        if (images.isNotEmpty()) return DongmanChapterResult.Images(images)
        if (looksLikeViewerPage(html)) return DongmanChapterResult.Images(emptyList())
        if (looksLikeLockedPage(html)) return DongmanChapterResult.Locked(DongmanErrors.LOCKED_PAGE)
        return DongmanChapterResult.Unavailable
    }

    /**
     * 解析公开章节阅读页 `#_imageList > img` 的 `data-url` 图片地址列表。
     *
     * 只读取 `_imageList` 容器内（到第一个 `</div>` 为止）的图片，忽略页面其它位置
     * （例如“相关章节”缩略图）的 data-url；不读取正文文字。返回空列表表示容器为空或不存在。
     */
    fun parseChapterImages(html: String): List<String> {
        val startTag = Regex(
            """<div[^>]*\bid=["']_imageList["'][^>]*>""",
            IC
        ).find(html) ?: return emptyList()
        val contentStart = startTag.range.last + 1
        val closeAt = html.indexOf("</div>", contentStart)
        val contentEnd = if (closeAt < 0) html.length else closeAt
        val block = html.substring(contentStart, contentEnd)
        return Regex("""<img\b[^>]*>""", IC).findAll(block).mapNotNull { match ->
            val raw = attr(match.value, "data-url")?.trim().orEmpty()
            if (raw.isEmpty()) return@mapNotNull null
            val url = normalizeUrl(raw)
            url.takeIf { it.startsWith("https://") || it.startsWith("http://") }
        }.toList()
    }

    /** 页面是否包含章节阅读页容器（`_imageList` 或 `_viewerBox`）。 */
    fun looksLikeViewerPage(html: String): Boolean = Regex(
        """\bid=["'](?:_imageList|_viewerBox)["']""",
        IC
    ).containsMatchIn(html)

    /** 页面是否出现明确的购买/登录/等待免费墙文案（仅在确认不是阅读页时使用）。 */
    fun looksLikeLockedPage(html: String): Boolean {
        val text = clean(html)
        return LOCK_PAGE_MARKERS.any { text.contains(it) }
    }

    private fun detectEpisodeLock(liAttrs: String, block: String): String? {
        val fullMarkup = liAttrs + " " + block
        // 1) 显式 data-* 锁定标记（data-locked="true" / data-pay="1" / data-free="false" 等）。
        val explicitAttrLock = LOCK_ATTR_NAME.findAll(fullMarkup).any { match ->
            val name = match.groupValues[1].lowercase()
            val value = decode(match.groupValues[2]).trim().lowercase()
            if (name.contains("free")) {
                value in FALSE_VALUES || value.contains("付费") || value.contains("收费")
            } else {
                value !in FALSE_VALUES && value !in EMPTY_VALUES
            }
        }
        // 2) 锁定/付费/等待样式类名（ico_lock、ico_coin、ico_wait 等）。
        val classTokens = Regex("""\bclass=["']([^"']*)["']""", IC)
            .findAll(fullMarkup)
            .flatMap { it.groupValues[1].split(WHITESPACE).asSequence() }
            .filter { it.isNotBlank() }
            .toList()
        val classLock = classTokens.any { token ->
            LOCK_CLASS_MARKERS.any { marker -> token.contains(marker, ignoreCase = true) }
        }
        // 3) 章节条目内（去掉标题和图片 alt）出现锁定文案。
        val textBody = clean(stripEpisodeTitle(block))
        val textMarker = LOCK_TEXT_MARKERS.firstOrNull { textBody.contains(it) }
        val waitMarker = textMarker == "等待免费" ||
            classTokens.any { it.contains("wait", ignoreCase = true) } ||
            fullMarkup.contains("wait", ignoreCase = true)
        return when {
            explicitAttrLock || classLock || textMarker != null -> {
                if (waitMarker) DongmanErrors.LOCKED_WAIT_FREE else DongmanErrors.LOCKED_CATALOG
            }
            else -> null
        }
    }

    private fun stripEpisodeTitle(block: String): String {
        var text = block.replace(
            Regex(
                """<span[^>]*\bclass=["'][^"']*\bsubj\b[^"']*["'][^>]*>.*?</span>""",
                DOTALL_IC
            ),
            " "
        )
        text = text.replace(Regex("""<img\b[^>]*>""", IC), " ")
        // 日期（span.date）不参与锁定判断，避免日期文本碰巧命中。
        text = text.replace(
            Regex(
                """<span[^>]*\bclass=["'][^"']*\bdate\b[^"']*["'][^>]*>.*?</span>""",
                DOTALL_IC
            ),
            " "
        )
        return text
    }

    private val FALSE_VALUES = setOf("0", "false", "no", "n", "off", "none", "free", "unlocked")
    private val EMPTY_VALUES = setOf("", "null", "undefined")
    private val WHITESPACE = Regex("""\s+""")

    private fun elementBlock(html: String, tag: String, className: String): String {
        val regex = Regex(
            """<$tag[^>]*\bclass=["'][^"']*\b${Regex.escape(className)}\b[^"']*["'][^>]*>(.*?)</$tag>""",
            DOTALL_IC
        )
        return regex.find(html)?.groupValues?.get(1).orEmpty()
    }

    private fun elementText(html: String, tag: String, className: String): String {
        return clean(elementBlock(html, tag, className))
    }

    private fun attr(tag: String, name: String): String? {
        val regex = Regex(
            """\b${Regex.escape(name)}\s*=\s*["']([^"']*)["']""",
            IC
        )
        return regex.find(tag)?.groupValues?.get(1)?.let(::decode)
    }

    private fun normalizeUrl(raw: String?): String {
        val value = raw?.let(::decode)?.trim().orEmpty()
        if (value.isEmpty()) return ""
        return when {
            value.startsWith("//") -> "https:$value"
            value.startsWith("http://") -> "https://" + value.removePrefix("http://")
            value.startsWith("https://") -> value
            value.startsWith("/") -> "$BASE$value"
            else -> "$BASE/$value"
        }
    }

    private fun clean(raw: String): String {
        var text = raw.replace(Regex("""(?i)<br\s*/?>"""), "\n")
        text = text.replace(Regex("""<[^>]+>"""), " ")
        text = decode(text)
        text = text.replace('\u00A0', ' ').replace('\u3000', ' ')
        return text.lines()
            .joinToString("\n") { it.trim() }
            .replace(Regex("""[ \t]+"""), " ")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
    }

    private fun decode(raw: String): String {
        var text = raw
        text = Regex("""&#x([0-9a-fA-F]+);""").replace(text) { match ->
            val code = match.groupValues[1].toIntOrNull(16) ?: return@replace match.value
            runCatching { String(Character.toChars(code)) }.getOrDefault(match.value)
        }
        text = Regex("""&#(\d+);""").replace(text) { match ->
            val code = match.groupValues[1].toIntOrNull() ?: return@replace match.value
            runCatching { String(Character.toChars(code)) }.getOrDefault(match.value)
        }
        val named = mapOf(
            "&nbsp;" to " ",
            "&amp;" to "&",
            "&lt;" to "<",
            "&gt;" to ">",
            "&quot;" to "\"",
            "&apos;" to "'",
            "&ldquo;" to "“",
            "&rdquo;" to "”",
            "&lsquo;" to "‘",
            "&rsquo;" to "’",
            "&hellip;" to "…",
            "&mdash;" to "—",
            "&ndash;" to "–",
            "&middot;" to "·",
            "&bull;" to "•",
            "&copy;" to "©",
            "&reg;" to "®",
            "&trade;" to "™",
            "&times;" to "×",
            "&laquo;" to "«",
            "&raquo;" to "»"
        )
        for ((entity, replacement) in named) {
            text = text.replace(entity, replacement)
        }
        return text
    }
}
