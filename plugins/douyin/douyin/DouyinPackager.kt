package com.dsh.vbz.plugin.douyin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

data class DouyinPackagedLibrary(
    val libraryDir: File,
    val vbzDir: File,
    val chapters: List<File>,
    val vbzFiles: List<File>,
)

object DouyinPackageRules {
    private val mentionRegex = Regex("@\\S+")
    private val emojiRegex = Regex("[\\uD83C-\\uDBFF\\uDC00-\\uDFFF\\u2600-\\u27BF\\uFE0F\\u200D]+")
    private val invalidRegex = Regex("[\\\\/:*?\"<>|\\r\\n\\t#]+")
    private val whitespaceRegex = Regex("\\s+")

    fun cleanTitlePart(text: String): String {
        var value = mentionRegex.replace(text.orEmpty(), "")
        value = emojiRegex.replace(value, "")
        value = invalidRegex.replace(value, " ")
        value = whitespaceRegex.replace(value, " ").trim()
        return value.trim('.', ' ', '。', '!', '！', '?', '？')
    }

    fun safeTitle(desc: String, limit: Int = 30): String {
        val raw = desc.trim()
        val head = raw.substringBefore('#')
        val cleaned = cleanTitlePart(head).ifBlank { cleanTitlePart(raw) }
        return cleaned.take(limit).trim().ifBlank { "作品" }
    }

    fun xmlEscape(text: String): String = buildString(text.length + 16) {
        for (ch in text) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&apos;")
                else -> append(ch)
            }
        }
    }

    fun chapterComicInfo(
        series: String,
        title: String,
        number: Int,
        pageCount: Int,
        writer: String = series,
        genre: String = "写真, 穿搭",
        language: String = "zh",
        summary: String = "",
        notes: String = "",
    ): String = buildString {
        appendLine("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        appendLine("<ComicInfo xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">")
        appendLine("  <Title>${xmlEscape(title)}</Title>")
        appendLine("  <Series>${xmlEscape(series)}</Series>")
        appendLine("  <Number>${xmlEscape(number.toString())}</Number>")
        appendLine("  <PageCount>$pageCount</PageCount>")
        if (summary.isNotBlank()) appendLine("  <Summary>${xmlEscape(summary)}</Summary>")
        appendLine("  <Writer>${xmlEscape(writer)}</Writer>")
        appendLine("  <Genre>${xmlEscape(genre)}</Genre>")
        appendLine("  <LanguageISO>${xmlEscape(language)}</LanguageISO>")
        if (notes.isNotBlank()) appendLine("  <Notes>${xmlEscape(notes)}</Notes>")
        append("</ComicInfo>\n")
    }

    fun seriesComicInfo(nickname: String, douyinId: String?, chapterCount: Int): String {
        val idPart = if (douyinId.isNullOrBlank()) "抖音账号" else "抖音号：$douyinId"
        val summary = "$idPart 精选作品 $chapterCount 话；按主页作品编号排序。"
        return "<?xml version='1.0' encoding='UTF-8' ?>\n" +
            "<ComicInfo xmlns:xsd=\"http://www.w3.org/2001/XMLSchema\" xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\">\n" +
            "  <Series>${xmlEscape(nickname)}</Series>\n" +
            "  <Summary>${xmlEscape(summary)}</Summary>\n" +
            "  <Writer>${xmlEscape(nickname)}</Writer>\n" +
            "  <Genre>写真, 穿搭</Genre>\n" +
            "  <LanguageISO>zh</LanguageISO>\n" +
            "  <ty:PublishingStatusTachiyomi xmlns:ty=\"http://www.w3.org/2001/XMLSchema\">Ongoing</ty:PublishingStatusTachiyomi>\n" +
            "</ComicInfo>\n"
    }
}

class DouyinPackager(
    private val coverEncoder: (ByteArray, Int, Int) -> ByteArray = DouyinImageEncoder::reencodeJpeg,
) {
    private val prettyJson = Json { prettyPrint = true }

    fun packageSelected(
        accountDir: File,
        nickname: String,
        douyinId: String?,
        works: List<DouyinDownloadedWork>,
        covers: Map<Int, DouyinCoverFile>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): DouyinPackagedLibrary {
        val folder = DouyinAccountStore.safeFolderName(nickname)
        val libraryDir = File(accountDir, "library/$folder")
        if (libraryDir.exists()) libraryDir.deleteRecursively()
        libraryDir.mkdirs()
        val vbzDir = File(accountDir, "vbz")
        vbzDir.mkdirs()
        vbzDir.listFiles()?.filter { it.extension.equals("vbz", true) || it.name == "vbz_manifest.json" }
            ?.forEach { it.delete() }

        val chapters = ArrayList<File>()
        val vbzFiles = ArrayList<File>()
        val imageWorks = works.filter { it.isImagePost }.sortedBy { it.index }
        val videoWorks = works.filter { !it.isImagePost }.sortedBy { it.index }
        val total = imageWorks.size + videoWorks.size
        var done = 0

        for (work in imageWorks) {
            val pages = work.images.sortedBy { it.number }.map { it.file }
            if (pages.isEmpty()) throw DouyinMediaException("work #${work.index} has no images")
            for (page in pages) {
                if (DouyinMediaFormat.imageExtensionOf(page) == null || page.length() < 256) {
                    throw DouyinMediaException("missing image: ${page.name}")
                }
            }
            val title = "第${work.index.toString().padStart(3, '0')}话_${DouyinPackageRules.safeTitle(work.desc)}"
            val cbz = File(libraryDir, "$title.cbz")
            writeCbz(cbz, work, pages, nickname)
            chapters.add(cbz)
            done += 1
            onProgress(done, total)
        }

        val reportWorks = ArrayList<JsonObject>()
        for (work in videoWorks) {
            val video = work.videoFile
            if (video == null || !video.isFile || video.length() < 256) {
                throw DouyinMediaException("missing selected video for work #${work.index}")
            }
            val title = "第${work.index.toString().padStart(3, '0')}集_${DouyinPackageRules.safeTitle(work.desc)}"
            val vbz = File(vbzDir, "$title.vbz")
            writeVbz(vbz, work, video, nickname, douyinId, covers[work.index], reportWorks)
            vbzFiles.add(vbz)
            done += 1
            onProgress(done, total)
        }

        val seriesXml = DouyinPackageRules.seriesComicInfo(nickname, douyinId, chapters.size)
        File(libraryDir, "ComicInfo.xml").writeText(seriesXml, Charsets.UTF_8)
        val report = buildJsonObject {
            put("account", nickname)
            putNullable("douyin_id", douyinId)
            put("count", vbzFiles.size)
            put("works", JsonArray(reportWorks))
        }
        File(vbzDir, "vbz_manifest.json").writeText(
            prettyJson.encodeToString(JsonObject.serializer(), report),
            Charsets.UTF_8,
        )
        return DouyinPackagedLibrary(
            libraryDir = libraryDir,
            vbzDir = vbzDir,
            chapters = chapters,
            vbzFiles = vbzFiles,
        )
    }

    private fun writeCbz(cbz: File, work: DouyinDownloadedWork, pages: List<File>, nickname: String) {
        val title = cbz.nameWithoutExtension
        val width = maxOf(2, pages.size.toString().length)
        val xml = DouyinPackageRules.chapterComicInfo(
            series = nickname,
            title = title,
            number = work.index,
            pageCount = pages.size,
            writer = nickname,
            summary = work.desc,
            notes = "来源：抖音主页；作品 #${work.index.toString().padStart(3, '0')}",
        )
        val tmp = File(cbz.parentFile, cbz.name + ".part")
        try {
            ZipOutputStream(FileOutputStream(tmp).buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("ComicInfo.xml"))
                zip.write(xml.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                for ((zeroBased, page) in pages.withIndex()) {
                    val ext = DouyinMediaFormat.imageExtensionOf(page) ?: ".jpg"
                    val name = (zeroBased + 1).toString().padStart(width, '0') + ext
                    zip.putNextEntry(ZipEntry(name))
                    page.inputStream().buffered().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            ZipFile(tmp).use { zf ->
                if (zf.getEntry("ComicInfo.xml") == null) {
                    throw DouyinMediaException("CBZ verification failed: ${cbz.name}")
                }
            }
            replaceFile(tmp, cbz)
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun writeVbz(
        vbz: File,
        work: DouyinDownloadedWork,
        video: File,
        nickname: String,
        douyinId: String?,
        coverFile: DouyinCoverFile?,
        report: MutableList<JsonObject>,
    ) {
        val title = "#${work.index.toString().padStart(3, '0')} ${DouyinPackageRules.safeTitle(work.desc)}"
        val coverBytes = coverFile?.file?.takeIf { it.isFile }?.let { file ->
            runCatching { coverEncoder(file.readBytes(), 1280, 90) }.getOrNull()
        }
        val manifest = buildJsonObject {
            put("format", "vbz")
            put("version", 1)
            put("title", title)
            if (coverBytes != null) put("cover", "cover.jpg") else put("cover", JsonNull)
            put(
                "pages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("type", "video")
                            put("file", "video.mp4")
                        }
                    )
                }
            )
            put(
                "source",
                buildJsonObject {
                    put("platform", "douyin")
                    put("account", nickname)
                    putNullable("douyin_id", douyinId)
                    put("index", work.index)
                    put("aweme_id", work.awemeId)
                    put("desc", work.desc)
                    putNullable("url", work.videoUrl)
                }
            )
        }
        val manifestJson = prettyJson.encodeToString(JsonObject.serializer(), manifest)
        val tmp = File(vbz.parentFile, vbz.name + ".part")
        try {
            ZipOutputStream(FileOutputStream(tmp).buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("manifest.json"))
                zip.write(manifestJson.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                if (coverBytes != null) putStored(zip, "cover.jpg", coverBytes)
                putStoredFile(zip, "video.mp4", video)
            }
            ZipFile(tmp).use { zf ->
                val names = zf.entries().asSequence().map { it.name }.toList()
                if (names.firstOrNull() != "manifest.json" || "video.mp4" !in names) {
                    throw DouyinMediaException("VBZ layout wrong for ${vbz.name}: $names")
                }
            }
            replaceFile(tmp, vbz)
            report.add(
                buildJsonObject {
                    put("index", work.index)
                    put("file", vbz.name)
                    put("bytes", vbz.length())
                    put("pages", 1)
                    put("title", title)
                    put("video_bytes", video.length())
                    put("cover", coverBytes != null)
                    put("aweme_id", work.awemeId)
                }
            )
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun putStored(zip: ZipOutputStream, name: String, bytes: ByteArray) {
        val crc = CRC32().apply { update(bytes) }
        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = bytes.size.toLong()
            compressedSize = bytes.size.toLong()
            this.crc = crc.value
        }
        zip.putNextEntry(entry)
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun putStoredFile(zip: ZipOutputStream, name: String, file: File) {
        val crc = CRC32()
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                crc.update(buffer, 0, read)
            }
        }
        val entry = ZipEntry(name).apply {
            method = ZipEntry.STORED
            size = file.length()
            compressedSize = file.length()
            this.crc = crc.value
        }
        zip.putNextEntry(entry)
        file.inputStream().buffered().use { it.copyTo(zip) }
        zip.closeEntry()
    }

    private fun replaceFile(tmp: File, target: File) {
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
            tmp.delete()
        }
    }

    private fun kotlinx.serialization.json.JsonObjectBuilder.putNullable(key: String, value: String?) {
        if (value == null) put(key, JsonNull) else put(key, value)
    }
}
