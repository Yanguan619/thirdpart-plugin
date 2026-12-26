import com.dsh.vbz.plugin.comic.ComicReaderException
import com.dsh.vbz.plugin.pixivic.PixivicClient
import com.dsh.vbz.plugin.pixivic.PixivicException
import com.dsh.vbz.plugin.pixivic.PixivicFailureKind
import com.dsh.vbz.plugin.pixivic.PixivicHttpResponse
import com.dsh.vbz.plugin.pixivic.PixivicIllust
import com.dsh.vbz.plugin.pixivic.PixivicImageResponse
import com.dsh.vbz.plugin.pixivic.PixivicParser
import com.dsh.vbz.plugin.pixivic.PixivicSite
import com.dsh.vbz.plugin.pixivic.PixivicSource
import com.dsh.vbz.plugin.pixivic.PixivicTransport
import com.dsh.vbz.source.api.SourceBrowseSection
import com.dsh.vbz.source.api.SourceCapability
import com.dsh.vbz.source.api.SourceCategory
import com.dsh.vbz.source.api.SourceCursor
import com.dsh.vbz.source.api.SourceErrorKind
import com.dsh.vbz.source.api.SourceException
import com.dsh.vbz.source.api.SourceRegistry
import com.dsh.vbz.source.api.WorkRef
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.URI
import java.time.LocalDate

private var passed = 0

private fun expect(condition: Boolean, message: String) {
    if (!condition) throw AssertionError(message)
}

private fun expectEquals(expected: Any?, actual: Any?, message: String) {
    if (expected != actual) throw AssertionError("$message: expected=<$expected> actual=<$actual>")
}

private fun test(name: String, block: () -> Unit) {
    try {
        block()
        passed++
        println("PASS $name")
    } catch (e: Throwable) {
        System.err.println("FAIL $name: ${e.message}")
        throw e
    }
}

private class FakeTransport(
    private val imageHandler: (String) -> PixivicImageResponse =
        { PixivicImageResponse(200, byteArrayOf(1, 2, 3)) },
    private val apiHandler: (String) -> PixivicHttpResponse = { PixivicHttpResponse(404, "") }
) : PixivicTransport {
    val apiRequests = mutableListOf<String>()
    val imageRequests = mutableListOf<String>()

    override suspend fun getApi(url: String): PixivicHttpResponse {
        apiRequests += url
        return apiHandler(url)
    }

    override suspend fun getImage(url: String): PixivicImageResponse {
        imageRequests += url
        return imageHandler(url)
    }
}

private fun queryParam(url: String, name: String): String? =
    URI(url).rawQuery
        ?.split('&')
        ?.map { it.split('=', limit = 2) }
        ?.firstOrNull { it.firstOrNull() == name }
        ?.getOrNull(1)

private fun pathOf(url: String): String = URI(url).path.orEmpty()

private suspend fun expectSourceError(
    expectedKind: SourceErrorKind,
    block: suspend () -> Unit
): SourceException {
    try {
        block()
    } catch (e: SourceException) {
        expectEquals(expectedKind, e.kind, "SourceException kind (${e.message})")
        return e
    }
    throw AssertionError("expected SourceException $expectedKind")
}

private suspend fun expectReaderError(
    block: suspend () -> Unit
): ComicReaderException {
    try {
        block()
    } catch (e: ComicReaderException) {
        return e
    }
    throw AssertionError("expected ComicReaderException")
}

fun main(args: Array<String>) {
    val fixtureDir = File(args.getOrNull(0) ?: "tests/pixivic/fixtures")
    fun fixture(name: String): String = File(fixtureDir, name).readText(Charsets.UTF_8)

    val ranksJson = fixture("ranks.json")
    val ranksEmpty = fixture("ranks_empty.json")
    val ranksMalformed = fixture("ranks_malformed.json")
    val ranksDataObject = fixture("ranks_data_object.json")
    val ranksRestricted = fixture("ranks_restricted.json")
    val wallpapersJson = fixture("wallpapers_desktop.json")
    val spotlightsJson = fixture("spotlights.json")
    val spotlightIllustrationsJson = fixture("spotlight_illustrations.json")

    test("parser: ranks success fields and ad exclusion") {
        val page = PixivicParser.parseIllustPage(ranksJson)
        expectEquals(7, page.items.size, "parsed item count")
        expectEquals(6, page.rawWorkCount, "raw work count excludes ad")
        val ad = page.items.first()
        expectEquals("ad_image", ad.type, "ad type")
        expect(!ad.isWorkType, "ad must not be a work")
        val illust = page.items.first { it.id == "153607983" }
        expectEquals("ファム・スール", illust.title, "title")
        expectEquals("illust", illust.type, "type")
        expectEquals("Mika Pikazo", illust.artistName, "artistName")
        expectEquals("igix", illust.artistAccount, "artistAccount")
        expectEquals("1039353", illust.artistId, "artistId")
        expectEquals(1, illust.pageCount, "pageCount")
        expectEquals(2, illust.sanityLevel, "sanityLevel")
        expectEquals(0, illust.xrestrict, "xrestrict")
        expectEquals(1, illust.imageUrls.size, "imageUrls size")
        expectEquals("梵·醺儿", illust.tags.first().translatedName, "translated tag")
        val manga = page.items.first { it.id == "153608122" }
        expectEquals("manga", manga.type, "manga type")
        expectEquals(3, manga.pageCount, "manga pageCount")
        expectEquals(3, manga.imageUrls.size, "manga imageUrls size")
    }

    test("parser: empty / missing data / malformed json") {
        expectEquals(0, PixivicParser.parseIllustPage(ranksEmpty).items.size, "missing data is empty")
        expectEquals(0, PixivicParser.parseSpotlights(ranksEmpty).size, "missing spotlight data is empty")
        for (body in listOf(ranksMalformed, ranksDataObject, "[]", "{\"data\":\"oops\"}")) {
            try {
                PixivicParser.parseIllustPage(body)
                throw AssertionError("expected parse failure for $body")
            } catch (e: PixivicException) {
                expectEquals(PixivicFailureKind.PARSE, e.kind, "parse failure kind")
            }
        }
    }

    test("parser: tolerates malformed entries and deduplicates") {
        val body = """
            {"message":"ok","data":[
              {"id":"123","title":"A","type":"illust","imageUrls":[{"large":"https://i.pximg.net/c/600x1200_90_webp/a.jpg"}]},
              {"id":123,"title":"dup","type":"illust","imageUrls":[{"large":"https://i.pximg.net/c/600x1200_90_webp/a.jpg"}]},
              {"id":456,"title":"no-image","type":"illust","imageUrls":[]},
              {"id":789,"title":"","type":"illust","imageUrls":[{"large":"https://i.pximg.net/c/600x1200_90_webp/b.jpg"}]},
              "bad-item",
              {"id":0,"title":"zero","type":"illust"},
              {"id":1001,"title":"unknown-type","type":"novel"},
              {"id":1002,"title":"B","type":"manga","pageCount":2,"imageUrls":[{"medium":"https://i.pximg.net/c/540x540_70/b.jpg"}]}
            ]}
        """.trimIndent()
        val page = PixivicParser.parseIllustPage(body)
        expectEquals(listOf("123", "456", "789", "1001", "1002"), page.items.map { it.id }, "tolerant ids")
        expectEquals("无标题", page.items.first { it.id == "789" }.title, "blank title fallback")
        expectEquals(2, page.items.first { it.id == "1002" }.pageCount, "explicit pageCount")
        expectEquals(1, page.items.first { it.id == "1002" }.imageUrls.size, "imageUrls parsed")
        expectEquals(4, page.rawWorkCount, "rawWorkCount counts illust+manga only")
    }

    test("visibility: filters ad, xrestrict, sanity>6") {
        val ranks = PixivicParser.parseIllustPage(ranksJson).items
        val visible = ranks.filter(PixivicSite::isPubliclyVisible)
        expectEquals(
            listOf("153607983", "153608122", "153572580", "153568664", "153569042"),
            visible.map { it.id },
            "visible rank ids"
        )
        val restricted = PixivicParser.parseIllustPage(ranksRestricted).items
        expectEquals(
            listOf("990000003"),
            restricted.filter(PixivicSite::isPubliclyVisible).map { it.id },
            "restricted filtered ids"
        )
    }

    test("image urls: official prefix rewrite and page/cover selection") {
        val ranks = PixivicParser.parseIllustPage(ranksJson).items
        val illust = ranks.first { it.id == "153607983" }
        expectEquals(
            "https://o.edcms.pw/c/540x540_70/img-master/img/2026/12/24/00/00/49/153607983_p0_master1200.jpg",
            PixivicSite.coverUrl(illust),
            "cover url"
        )
        val pages = PixivicSite.pageUrls(illust)
        expectEquals(1, pages.size, "single page count")
        expectEquals(
            "https://o.edcms.pw/c/600x1200_90_webp/img-master/img/2026/12/24/00/00/49/153607983_p0_master1200.jpg",
            pages[0],
            "large page url"
        )
        val manga = ranks.first { it.id == "153608122" }
        val mangaPages = PixivicSite.pageUrls(manga)
        expectEquals(3, mangaPages.size, "manga page count")
        expect(mangaPages[0].endsWith("_p0_master1200.jpg"), "p0")
        expect(mangaPages[1].endsWith("_p1_master1200.jpg"), "p1")
        expect(mangaPages[2].endsWith("_p2_master1200.jpg"), "p2")
        expect(mangaPages.all { it.startsWith("https://o.edcms.pw/c/600x1200_90_webp/") }, "all proxied")
    }

    test("site whitelist: api and image hosts are exact https") {
        val apiUrl = PixivicSite.ranksUrl(LocalDate.of(2026, 12, 24), "day", 1, 20)
        expectEquals(
            "https://pix.ipv4.host/ranks?date=2026-12-24&mode=day&page=1&pageSize=20",
            apiUrl,
            "ranks url"
        )
        expect(PixivicSite.isAllowedApiUrl(apiUrl), "ranks url allowed")
        expect(
            PixivicSite.isAllowedApiUrl(
                PixivicSite.wallpapersUrl("desktop", 1, 20)
            ),
            "wallpapers url allowed"
        )
        expect(
            PixivicSite.isAllowedApiUrl(PixivicSite.spotlightIllustrationsUrl("12341")),
            "spotlight illustrations url allowed"
        )
        val badApi = listOf(
            "http://pix.ipv4.host/ranks",
            "https://pix.ipv4.host.evil.com/ranks",
            "https://evil.com/ranks?u=pix.ipv4.host",
            "https://user:pw@pix.ipv4.host/ranks",
            "https://pix.ipv4.host:8443/ranks",
            "https://pix.ipv4.host/ranks#frag",
            "https://o.edcms.pw/ranks",
            ""
        )
        for (url in badApi) expect(!PixivicSite.isAllowedApiUrl(url), "bad api url rejected: $url")

        expectEquals(
            "https://o.edcms.pw/c/600x1200_90_webp/img-master/a.jpg",
            PixivicSite.toImageProxyUrl("https://i.pximg.net/c/600x1200_90_webp/img-master/a.jpg"),
            "i.pximg rewrite"
        )
        expectEquals(
            "https://o.edcms.pw/c/a.jpg",
            PixivicSite.toImageProxyUrl("https://s.pximg.net/c/a.jpg"),
            "s.pximg rewrite"
        )
        expectEquals(
            "https://o.edcms.pw/c/a.jpg",
            PixivicSite.toImageProxyUrl("https://i.pixiv.re/c/a.jpg"),
            "i.pixiv.re rewrite"
        )
        expectEquals(
            "https://o.edcms.pw/c/a.jpg?x=1",
            PixivicSite.toImageProxyUrl("https://o.edcms.pw/c/a.jpg?x=1"),
            "mirror url keeps query"
        )
        val badImages = listOf(
            "https://pix.ipv4.host/onedrive/files/12/download/bilibili.jpg",
            "http://i.pximg.net/c/a.jpg",
            "https://i.pximg.net.evil.com/c/a.jpg",
            "https://evil.com/c/a.jpg?u=i.pximg.net",
            "https://user:pw@i.pximg.net/c/a.jpg",
            "https://o.edcms.pw/",
            "https://o.edcms.pw/c/../a.jpg",
            "https://o.edcms.pw/c/a.jpg#frag",
            "https://o.edcms.pw:8443/c/a.jpg",
            ""
        )
        for (url in badImages) {
            expect(PixivicSite.toImageProxyUrl(url) == null, "bad image url rejected: $url")
        }
    }

    test("remote id and cursor encode/parse validation") {
        val rank = PixivicSite.parseRemoteId("r:day:2026-12-24:2:153607983")
        expect(rank is com.dsh.vbz.plugin.pixivic.PixivicRemote.Rank, "rank remote parsed")
        expectEquals(
            "r:day:2026-12-24:2:153607983",
            PixivicSite.canonicalRemoteId(rank!!),
            "rank canonical"
        )
        val wallpaper = PixivicSite.parseRemoteId("w:desktop:1:67994735")
        expectEquals("w:desktop:1:67994735", PixivicSite.canonicalRemoteId(wallpaper!!), "wallpaper canonical")
        val spotlight = PixivicSite.parseRemoteId("s:12341:138471595")
        expectEquals("s:12341:138471595", PixivicSite.canonicalRemoteId(spotlight!!), "spotlight canonical")
        expectEquals("w:mobile:3:123", PixivicSite.encodeWallpaperRemoteId("mobile", 3, "123"), "wallpaper encode")
        expectEquals("s:12341:123", PixivicSite.encodeSpotlightRemoteId("12341", "123"), "spotlight encode")
        val badRemotes = listOf(
            "",
            "153607983",
            "r:day:2026-12-24:0:153607983",
            "r:day:2026-12-24:1:abc",
            "r:badmode:2026-12-24:1:153607983",
            "r:day:2026-12-24:1:153607983:extra",
            "r:day:2026-02-30:1:153607983",
            "w:desktop:201:123",
            "w:desktop:1:0",
            "w:tablet:1:123",
            "s:abc:123",
            "s:12341:0",
            "x:1:2",
            "r:day:2026-12-24:1:" + "9".repeat(90)
        )
        for (raw in badRemotes) {
            expectEquals(null, PixivicSite.parseRemoteId(raw), "bad remote rejected: $raw")
        }

        val cursor = PixivicSite.parseRankCursor("2026-12-24:2")
        expectEquals(LocalDate.of(2026, 12, 24), cursor?.date, "cursor date")
        expectEquals(2, cursor?.page, "cursor page")
        expectEquals("2026-12-24:2", PixivicSite.encodeRankCursor(LocalDate.of(2026, 12, 24), 2), "cursor encode")
        for (raw in listOf("", "2026-12-24", "2026-12-24:0", "2026-12-24:201", "bad:1", "2026-02-30:1", "2026-12-24:2:3")) {
            expectEquals(null, PixivicSite.parseRankCursor(raw), "bad cursor rejected: $raw")
        }
        expectEquals(2, PixivicSite.parsePageCursor("2"), "page cursor")
        expectEquals(null, PixivicSite.parsePageCursor("0"), "page cursor zero")
        expectEquals(null, PixivicSite.parsePageCursor("201"), "page cursor too large")
    }

    test("text cleaning: html, entities, tags, spotlight name") {
        expectEquals("a & b", PixivicSite.cleanTitle("  a &amp; b  "), "title entity")
        expectEquals("标题", PixivicSite.cleanTitle("<b>标题</b>"), "title html strip")
        expectEquals(
            "你好 & 世界\n第二行 世界",
            PixivicSite.cleanCaption("<p>你好 &amp; 世界</p><p>第二行 &#x4E16;&#30028;</p>"),
            "caption html and numeric entities"
        )
        expectEquals("a\nb", PixivicSite.cleanCaption("a<br/>b"), "caption br")
        val tags = PixivicSite.displayTags(
            PixivicParser.parseIllustPage(ranksJson).items.first { it.id == "153607983" }
        )
        expectEquals(listOf("梵·醺儿", "PUKEY_GODDESS_SHOT_TRICK"), tags, "display tags")
        val spotlight = PixivicParser.parseSpotlights(spotlightsJson).first()
        expectEquals("12341", spotlight.id, "spotlight id")
        expectEquals("「#pixivSnowEffect」插画特辑", PixivicSite.spotlightName(spotlight), "spotlight name")
    }

    test("metadata, capabilities and registry validation") {
        val transport = FakeTransport()
        val source = PixivicSource(client = PixivicClient(transport))
        expectEquals(
            setOf(
                SourceCapability.BROWSE,
                SourceCapability.DETAIL,
                SourceCapability.CHAPTERS,
                SourceCapability.PAGES
            ),
            source.metadata.capabilities,
            "capabilities (no SEARCH)"
        )
        expectEquals("pixivic", source.metadata.id, "source id")
        expectEquals(
            setOf(SourceBrowseSection.POPULAR, SourceBrowseSection.TOP),
            source.supportedBrowseSections,
            "browse sections"
        )
        val registry = SourceRegistry(listOf(source))
        expect(registry.find("pixivic") === source, "registry registers source")
        expectEquals(null, registry.find("ykmh"), "ykmh never registered")
    }

    test("browse: rank date fallback, cursor, filtering and TOP mode") {
        runBlocking {
            val transport = FakeTransport { url ->
                if (pathOf(url) == "/ranks") {
                    val date = queryParam(url, "date")
                    val pageNumber = queryParam(url, "page")
                    if (date == "2026-12-24" && pageNumber == "1") {
                        PixivicHttpResponse(200, ranksJson)
                    } else {
                        PixivicHttpResponse(200, ranksEmpty)
                    }
                } else {
                    PixivicHttpResponse(404, "")
                }
            }
            val source = PixivicSource(
                client = PixivicClient(transport),
                pageSize = 3,
                today = { LocalDate.of(2026, 12, 26) }
            )
            val page = source.browse(SourceBrowseSection.POPULAR, null)
            expectEquals(2, transport.apiRequests.size, "date fallback request count")
            expectEquals("2026-12-25", queryParam(transport.apiRequests[0], "date"), "first probe yesterday")
            expectEquals("2026-12-24", queryParam(transport.apiRequests[1], "date"), "second probe day before")
            expectEquals("day", queryParam(transport.apiRequests[1], "mode"), "popular uses day mode")
            expectEquals("1", queryParam(transport.apiRequests[1], "page"), "starts at page 1")
            expectEquals("3", queryParam(transport.apiRequests[1], "pageSize"), "page size")
            expectEquals(5, page.items.size, "visible items")
            expectEquals(
                "r:day:2026-12-24:1:153607983",
                page.items.first().ref.remoteId,
                "rank remoteId"
            )
            expectEquals(
                "https://o.edcms.pw/c/540x540_70/img-master/img/2026/12/24/00/00/49/153607983_p0_master1200.jpg",
                page.items.first().coverUrl,
                "summary cover"
            )
            expectEquals("2026-12-24:2", page.nextCursor?.value, "next cursor")
            expect(
                page.note?.contains("日榜 · 2026-12-24") == true,
                "note has label/date: ${page.note}"
            )
            expect(
                page.note?.contains("已隐藏 1 项受限作品") == true,
                "note has hidden count: ${page.note}"
            )

            transport.apiRequests.clear()
            val page2 = source.browse(
                SourceBrowseSection.POPULAR,
                SourceCursor("2026-12-24:2")
            )
            expectEquals(1, transport.apiRequests.size, "cursor bypasses date probe")
            expectEquals("2", queryParam(transport.apiRequests[0], "page"), "cursor page")
            expectEquals(0, page2.items.size, "empty page")
            expectEquals(null, page2.nextCursor, "empty page has no next")

            transport.apiRequests.clear()
            val top = source.browse(SourceBrowseSection.TOP, null)
            expectEquals("month", queryParam(transport.apiRequests[0], "mode"), "top uses month mode")
            expectEquals(5, top.items.size, "top visible items")

            val badCursor = expectSourceError(SourceErrorKind.PARSE) {
                source.browse(SourceBrowseSection.POPULAR, SourceCursor("bad"))
            }
            expect(badCursor.message?.contains("翻页位置无效") == true, "bad cursor message")

            val unsupported = expectSourceError(SourceErrorKind.UNSUPPORTED) {
                source.browse(SourceBrowseSection.LATEST, null)
            }
            expect(unsupported.message?.contains("日榜") == true, "latest unsupported message")
        }
    }

    test("browse: no rank data in last 7 days fails NOT_FOUND after 7 probes") {
        runBlocking {
            val transport = FakeTransport { url ->
                if (pathOf(url) == "/ranks") {
                    PixivicHttpResponse(200, ranksEmpty)
                } else {
                    PixivicHttpResponse(404, "")
                }
            }
            val source = PixivicSource(
                client = PixivicClient(transport),
                today = { LocalDate.of(2026, 12, 26) }
            )
            val error = expectSourceError(SourceErrorKind.NOT_FOUND) {
                source.browse(SourceBrowseSection.POPULAR, null)
            }
            expect(error.message?.contains("暂无可用排行榜") == true, "no rank data message")
            expectEquals(7, transport.apiRequests.size, "probe count")
            expectEquals("2026-12-25", queryParam(transport.apiRequests.first(), "date"), "first date")
            expectEquals("2026-12-19", queryParam(transport.apiRequests.last(), "date"), "last date")
        }
    }

    test("categories: wallpapers and spotlights from official entries") {
        runBlocking {
            val transport = FakeTransport { url ->
                when (pathOf(url)) {
                    "/spotlights" -> PixivicHttpResponse(200, spotlightsJson)
                    else -> PixivicHttpResponse(404, "")
                }
            }
            val source = PixivicSource(client = PixivicClient(transport))
            val categories = source.categories()
            expectEquals(14, categories.size, "category count")
            expectEquals("wallpaper:desktop", categories[0].id, "desktop category id")
            expectEquals("电脑壁纸", categories[0].name, "desktop category name")
            expectEquals("wallpaper:mobile", categories[1].id, "mobile category id")
            expectEquals("手机壁纸", categories[1].name, "mobile category name")
            expectEquals("spotlight:12341", categories[2].id, "spotlight category id")
            expectEquals("「#pixivSnowEffect」插画特辑", categories[2].name, "spotlight name")
            expectEquals("专题", categories[2].group, "spotlight group")
            expectEquals(
                "https://pix.ipv4.host/spotlights?page=1&pageSize=8",
                transport.apiRequests.first(),
                "spotlights request"
            )
        }
    }

    test("browseCategory: wallpapers pagination and spotlight full list") {
        runBlocking {
            val transport = FakeTransport { url ->
                when {
                    pathOf(url).startsWith("/pixiv/wallpapers/desktop/artworks") -> {
                        val page = queryParam(url, "page")
                        if (page == "1") {
                            PixivicHttpResponse(200, wallpapersJson)
                        } else {
                            PixivicHttpResponse(200, ranksEmpty)
                        }
                    }
                    pathOf(url) == "/spotlights/12341/illustrations" ->
                        PixivicHttpResponse(200, spotlightIllustrationsJson)
                    else -> PixivicHttpResponse(404, "")
                }
            }
            val source = PixivicSource(
                client = PixivicClient(transport),
                pageSize = 3,
                today = { LocalDate.of(2026, 12, 26) }
            )
            val desktop = SourceCategory("wallpaper:desktop", "电脑壁纸", "壁纸")
            val page = source.browseCategory(desktop, null)
            expectEquals(5, page.items.size, "wallpaper visible items")
            expectEquals(
                "w:desktop:1:67994735",
                page.items.first().ref.remoteId,
                "wallpaper remoteId"
            )
            expectEquals("Light", page.items.first().title, "wallpaper title")
            expectEquals("2", page.nextCursor?.value, "wallpaper next cursor")
            expect(
                transport.apiRequests.last().contains("/pixiv/wallpapers/desktop/artworks?page=1&pageSize=3"),
                "wallpaper url: ${transport.apiRequests.last()}"
            )
            expect(
                page.note?.contains("电脑壁纸 · 第 1 页") == true,
                "wallpaper note: ${page.note}"
            )

            transport.apiRequests.clear()
            val page2 = source.browseCategory(desktop, SourceCursor("2"))
            expectEquals("2", queryParam(transport.apiRequests.last(), "page"), "wallpaper page 2")
            expectEquals(0, page2.items.size, "wallpaper page 2 empty")

            transport.apiRequests.clear()
            val spot = source.browseCategory(SourceCategory("spotlight:12341", "专题", "专题"), null)
            expectEquals(11, spot.items.size, "spotlight visible items")
            expectEquals(
                "s:12341:138471595",
                spot.items.first().ref.remoteId,
                "spotlight remoteId"
            )
            expectEquals("チノちゃん❄", spot.items.first().title, "spotlight first title")
            expectEquals(null, spot.nextCursor, "spotlight no cursor")
            expect(
                spot.note?.contains("已隐藏 3 项受限作品") == true,
                "spotlight hidden note: ${spot.note}"
            )

            expectSourceError(SourceErrorKind.UNSUPPORTED) {
                source.browseCategory(
                    SourceCategory("spotlight:12341", "专题", "专题"),
                    SourceCursor("1")
                )
            }
            expectSourceError(SourceErrorKind.UNSUPPORTED) {
                source.browseCategory(SourceCategory("unknown:1", "?", null), null)
            }
        }
    }

    test("detail/chapters/reader: rank context, cache reuse and memory-only images") {
        runBlocking {
            val bytes = byteArrayOf(9, 8, 7, 6)
            val transport = FakeTransport(
                apiHandler = { url ->
                    when (pathOf(url)) {
                        "/ranks" -> PixivicHttpResponse(200, ranksJson)
                        else -> PixivicHttpResponse(404, "")
                    }
                },
                imageHandler = { url ->
                    expect(url.startsWith("https://o.edcms.pw/"), "image request must use mirror: $url")
                    PixivicImageResponse(200, bytes)
                }
            )
            val source = PixivicSource(client = PixivicClient(transport))
            val ref = WorkRef("pixivic", "r:day:2026-12-24:1:153607983")
            val detail = source.workDetail(ref)
            expectEquals(ref, detail.ref, "detail keeps canonical ref")
            expectEquals("ファム・スール", detail.title, "detail title")
            expectEquals("Mika Pikazo", detail.author, "detail author")
            expectEquals("插画", detail.status, "detail status")
            expectEquals(1, detail.chapterCount, "detail chapter count")
            expect(detail.tags.contains("梵·醺儿"), "detail tags")
            expectEquals("1", detail.extra["pageCount"], "extra pageCount")
            expectEquals(
                "https://m.pixivic.com/illust/153607983",
                detail.extra["officialWebUrl"],
                "extra official url"
            )
            expect(
                detail.coverHeaders["Referer"] == "https://m.pixivic.com/",
                "cover headers referer"
            )
            val chapters = source.chapters(ref, null)
            expectEquals(1, chapters.items.size, "chapter count")
            val chapter = chapters.items.first()
            expectEquals("pages", chapter.ref.chapterId, "chapter id")
            expectEquals("共 1 页", chapter.title, "chapter title")
            expect(!chapter.locked, "chapter unlocked")
            val reader = source.readerSource(ref)
            val pages = reader.loadPages(
                com.dsh.vbz.plugin.comic.ComicChapter(chapter.ref.chapterId, chapter.title)
            )
            expectEquals(1, pages.size, "reader page count")
            expectEquals(
                "https://o.edcms.pw/c/600x1200_90_webp/img-master/img/2026/12/24/00/00/49/153607983_p0_master1200.jpg",
                pages[0].url,
                "reader page url"
            )
            val loaded = reader.loadPageImage(pages[0])
            expect(loaded.contentEquals(bytes), "loaded bytes equal")
            expectEquals(1, transport.apiRequests.size, "detail+chapters+pages share one list request")
            expectEquals(1, transport.imageRequests.size, "one image request")

            val mangaRef = WorkRef("pixivic", "r:day:2026-12-24:1:153608122")
            val mangaDetail = source.workDetail(mangaRef)
            expectEquals("漫画", mangaDetail.status, "manga status")
            expectEquals("3", mangaDetail.extra["pageCount"], "manga pageCount")
            val mangaLocked = source.chapters(mangaRef, null)
            expectEquals("共 3 页", mangaLocked.items.first().title, "manga chapter title")
            val mangaPages = source.readerSource(mangaRef).loadPages(
                com.dsh.vbz.plugin.comic.ComicChapter(PixivicSite.CHAPTER_ID, "共 3 页")
            )
            expectEquals(3, mangaPages.size, "manga reader pages")
        }
    }

    test("detail: hidden or missing work maps NOT_FOUND; invalid ref PARSE") {
        runBlocking {
            val transport = FakeTransport { url ->
                when (pathOf(url)) {
                    "/ranks" -> PixivicHttpResponse(200, ranksJson)
                    else -> PixivicHttpResponse(404, "")
                }
            }
            val source = PixivicSource(client = PixivicClient(transport))
            expectSourceError(SourceErrorKind.NOT_FOUND) {
                source.workDetail(WorkRef("pixivic", "r:day:2026-12-24:1:153576864"))
            }
            expectSourceError(SourceErrorKind.NOT_FOUND) {
                source.workDetail(WorkRef("pixivic", "r:day:2026-12-24:1:999999999"))
            }
            expectSourceError(SourceErrorKind.PARSE) {
                source.workDetail(WorkRef("pixivic", "not-a-remote"))
            }
            expectSourceError(SourceErrorKind.PARSE) {
                source.workDetail(WorkRef("other", "r:day:2026-12-24:1:153607983"))
            }
            expectSourceError(SourceErrorKind.UNSUPPORTED) {
                source.chapters(
                    WorkRef("pixivic", "r:day:2026-12-24:1:153608122"),
                    SourceCursor("2026-12-24:2")
                )
            }
        }
    }

    test("detail: wallpaper neighbor fallback and spotlight context") {
        runBlocking {
            val transport = FakeTransport { url ->
                when (pathOf(url)) {
                    "/pixiv/wallpapers/desktop/artworks" -> {
                        if (queryParam(url, "page") == "2") {
                            PixivicHttpResponse(200, ranksEmpty)
                        } else {
                            PixivicHttpResponse(200, wallpapersJson)
                        }
                    }
                    "/spotlights/12341/illustrations" ->
                        PixivicHttpResponse(200, spotlightIllustrationsJson)
                    else -> PixivicHttpResponse(404, "")
                }
            }
            val source = PixivicSource(client = PixivicClient(transport))
            val shifted = source.workDetail(WorkRef("pixivic", "w:desktop:2:67994735"))
            expectEquals("Light", shifted.title, "wallpaper fallback title")
            expectEquals(2, transport.apiRequests.size, "tried stored page then neighbor")
            expectEquals("2", queryParam(transport.apiRequests[0], "page"), "stored page first")
            expectEquals("1", queryParam(transport.apiRequests[1], "page"), "neighbor page second")

            transport.apiRequests.clear()
            val direct = source.workDetail(WorkRef("pixivic", "w:desktop:1:43935854"))
            expectEquals("星を呑む", direct.title, "wallpaper exact page title")
            expectEquals(1, transport.apiRequests.size, "exact page single request")

            transport.apiRequests.clear()
            val spot = source.workDetail(WorkRef("pixivic", "s:12341:138471595"))
            expectEquals("チノちゃん❄", spot.title, "spotlight detail title")
            expectEquals(
                "138471595",
                spot.extra["officialWebUrl"]?.substringAfterLast('/'),
                "spotlight official url"
            )
            expectEquals(1, transport.apiRequests.size, "spotlight single request")

            expectSourceError(SourceErrorKind.NOT_FOUND) {
                source.workDetail(WorkRef("pixivic", "s:12341:138704692"))
            }

            val reader = source.readerSource(WorkRef("pixivic", "w:desktop:1:67994735"))
            val pages = reader.loadPages(
                com.dsh.vbz.plugin.comic.ComicChapter(PixivicSite.CHAPTER_ID, "共 1 页")
            )
            expectEquals(1, pages.size, "wallpaper reader pages")
            expect(pages[0].url.startsWith("https://o.edcms.pw/"), "wallpaper page uses mirror")
            val spotReader = source.readerSource(WorkRef("pixivic", "s:12341:138471595"))
            expectEquals(
                1,
                spotReader.loadPages(
                    com.dsh.vbz.plugin.comic.ComicChapter(PixivicSite.CHAPTER_ID, "共 1 页")
                ).size,
                "spotlight reader pages"
            )
        }
    }

    test("http errors: 401/403/404/408/429/500 map to stable kinds") {
        runBlocking {
            val cases = listOf(
                401 to SourceErrorKind.AUTH_REQUIRED,
                403 to SourceErrorKind.AUTH_REQUIRED,
                404 to SourceErrorKind.NOT_FOUND,
                408 to SourceErrorKind.NETWORK,
                429 to SourceErrorKind.RATE_LIMITED,
                500 to SourceErrorKind.UNKNOWN
            )
            for ((status, expectedKind) in cases) {
                val transport = FakeTransport { _ -> PixivicHttpResponse(status, "{}") }
                val source = PixivicSource(client = PixivicClient(transport))
                val error = expectSourceError(expectedKind) {
                    source.browse(
                        SourceBrowseSection.POPULAR,
                        SourceCursor("2026-12-24:1")
                    )
                }
                expect(error.sourceId == "pixivic", "sourceId kept for $status")
                expect(!error.message.isNullOrBlank(), "message present for $status")
            }
            val authTransport = FakeTransport { _ -> PixivicHttpResponse(401, "{\"message\":\"login required\"}") }
            val authSource = PixivicSource(client = PixivicClient(authTransport))
            val auth = expectSourceError(SourceErrorKind.AUTH_REQUIRED) {
                authSource.browse(SourceBrowseSection.POPULAR, SourceCursor("2026-12-24:1"))
            }
            expect(auth.message?.contains("登录") == true, "401 message mentions login: ${auth.message}")
        }
    }

    test("categories failure propagates as SourceException") {
        runBlocking {
            val transport = FakeTransport { url ->
                if (pathOf(url) == "/spotlights") {
                    PixivicHttpResponse(500, "oops")
                } else {
                    PixivicHttpResponse(404, "")
                }
            }
            val source = PixivicSource(client = PixivicClient(transport))
            expectSourceError(SourceErrorKind.UNKNOWN) { source.categories() }
        }
    }

    test("reader: image errors and invalid page urls are conservative") {
        runBlocking {
            val transport = FakeTransport(
                apiHandler = { url ->
                    if (pathOf(url) == "/ranks") {
                        PixivicHttpResponse(200, ranksJson)
                    } else {
                        PixivicHttpResponse(404, "")
                    }
                },
                imageHandler = { _ -> PixivicImageResponse(403, byteArrayOf()) }
            )
            val source = PixivicSource(client = PixivicClient(transport))
            val reader = source.readerSource(WorkRef("pixivic", "r:day:2026-12-24:1:153607983"))
            val chapter = com.dsh.vbz.plugin.comic.ComicChapter(PixivicSite.CHAPTER_ID, "共 1 页")
            val pages = reader.loadPages(chapter)
            val denied = expectReaderError { reader.loadPageImage(pages[0]) }
            expect(denied.message?.contains("登录") == true, "403 image message: ${denied.message}")

            val evil = expectReaderError {
                reader.loadPageImage(com.dsh.vbz.plugin.comic.ComicPage(0, "https://evil.example/a.jpg"))
            }
            expect(evil.message?.contains("图片地址无效") == true, "evil image rejected: ${evil.message}")

            val emptyTransport = FakeTransport(
                apiHandler = { url ->
                    if (pathOf(url) == "/ranks") {
                        PixivicHttpResponse(200, ranksJson)
                    } else {
                        PixivicHttpResponse(404, "")
                    }
                },
                imageHandler = { _ -> PixivicImageResponse(200, byteArrayOf()) }
            )
            val emptySource = PixivicSource(client = PixivicClient(emptyTransport))
            val emptyReader = emptySource.readerSource(WorkRef("pixivic", "r:day:2026-12-24:1:153607983"))
            val emptyPages = emptyReader.loadPages(chapter)
            val empty = expectReaderError { emptyReader.loadPageImage(emptyPages[0]) }
            expect(!empty.message.isNullOrBlank(), "empty image message")

            val wrongChapter = expectReaderError {
                reader.loadPages(com.dsh.vbz.plugin.comic.ComicChapter("other", "x"))
            }
            expect(wrongChapter.message?.contains("章节编号无效") == true, "wrong chapter rejected")
        }
    }

    test("web entries stay on m.pixivic.com and encode safely") {
        val transport = FakeTransport()
        val source = PixivicSource(client = PixivicClient(transport))
        val home = source.homeEntry()
        expectEquals("https://m.pixivic.com/", home?.url, "home entry")
        expectEquals(setOf("m.pixivic.com"), home?.allowedHosts, "home allowed hosts")
        expectEquals(
            "https://m.pixivic.com/search?q=%E5%88%9D%E9%9F%B3%20%E6%9C%AA%E6%9D%A5",
            source.searchEntry("初音 未来")?.url,
            "search entry encodes query"
        )
        val ref = WorkRef("pixivic", "r:day:2026-12-24:1:153607983")
        expectEquals(
            "https://m.pixivic.com/illust/153607983",
            source.workEntry(ref)?.url,
            "work entry"
        )
        expectEquals(
            "https://m.pixivic.com/illust/153607983",
            source.chapterEntry(ref.chapterRef("pages"))?.url,
            "chapter entry"
        )
        expectEquals(null, source.workEntry(WorkRef("pixivic", "bad")), "invalid work entry")
        expectEquals(null, source.workEntry(WorkRef("other", "r:day:2026-12-24:1:153607983")), "other source work entry")
    }

    println("ALL PASSED: $passed tests")
}
