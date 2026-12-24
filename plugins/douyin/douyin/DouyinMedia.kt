package com.dsh.vbz.plugin.douyin

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class DouyinMediaException(message: String) : Exception(message)

/** 媒体字节格式识别，与 `douyin_pipeline.py` 的 magic_ext 保持一致。 */
object DouyinMediaFormat {
    fun imageExtension(bytes: ByteArray): String? {
        if (bytes.size >= 12 &&
            bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) return ".webp"
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
        ) return ".jpg"
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() && bytes[1] == 'P'.code.toByte() &&
            bytes[2] == 'N'.code.toByte() && bytes[3] == 'G'.code.toByte()
        ) return ".png"
        return null
    }

    fun isMp4(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        val limit = minOf(bytes.size - 3, 64)
        for (i in 4 until limit) {
            if (bytes[i] == 'f'.code.toByte() && bytes[i + 1] == 't'.code.toByte() &&
                bytes[i + 2] == 'y'.code.toByte() && bytes[i + 3] == 'p'.code.toByte()
            ) return true
        }
        return false
    }

    fun validFile(file: File): Boolean =
        file.isFile && file.length() >= 256 && readHead(file).let { head ->
            imageExtension(head) != null || isMp4(head)
        }

    fun readHead(file: File, max: Int = 64): ByteArray =
        runCatching {
            file.inputStream().use { input ->
                val buffer = ByteArray(max)
                val read = input.read(buffer)
                if (read <= 0) ByteArray(0) else buffer.copyOf(read)
            }
        }.getOrDefault(ByteArray(0))

    fun imageExtensionOf(file: File): String? = imageExtension(readHead(file))
}

/** 封面缩略图：最长边 768，JPEG 质量 85，转成 `data:image/jpeg;base64,...`。 */
object DouyinImageEncoder {
    fun encodeDataUrl(bytes: ByteArray, maxSide: Int = 768): String {
        val jpeg = reencodeJpeg(bytes, maxSide, 85)
        val base64 = Base64.getEncoder().encodeToString(jpeg)
        return "data:image/jpeg;base64,$base64"
    }

    fun reencodeJpeg(bytes: ByteArray, maxSide: Int, quality: Int): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw DouyinMediaException("not a decodable image")
        }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxSide || bounds.outHeight / (sample * 2) >= maxSide) {
            sample *= 2
        }
        val decodeOptions = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
            ?: throw DouyinMediaException("not a decodable image")
        val longest = maxOf(decoded.width, decoded.height)
        val scaled = if (longest > maxSide) {
            val ratio = maxSide.toFloat() / longest.toFloat()
            val width = (decoded.width * ratio).toInt().coerceAtLeast(1)
            val height = (decoded.height * ratio).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(decoded, width, height, true)
        } else {
            decoded
        }
        val out = ByteArrayOutputStream()
        if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
            throw DouyinMediaException("image encode failed")
        }
        if (scaled !== decoded) scaled.recycle()
        decoded.recycle()
        return out.toByteArray()
    }
}

data class DouyinCoverFile(
    val index: Int,
    val file: File,
    val url: String?,
)

class DouyinCoverService(
    private val transport: DouyinHttpTransport,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun downloadAll(
        accountDir: File,
        posts: List<DouyinPost>,
        concurrency: Int = 4,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): Map<Int, DouyinCoverFile> = coroutineScope {
        val coversDir = File(accountDir, "covers").apply { mkdirs() }
        val semaphore = Semaphore(concurrency.coerceAtLeast(1))
        val doneCounter = AtomicInteger(0)
        val results = posts.mapIndexed { zeroBased, post ->
            val index = zeroBased + 1
            async {
                semaphore.withPermit {
                    val cover = downloadCover(coversDir, index, post)
                    val done = doneCounter.incrementAndGet()
                    onProgress(done, posts.size)
                    index to cover
                }
            }
        }.awaitAll()
        results.toMap()
    }

    private suspend fun downloadCover(
        coversDir: File,
        index: Int,
        post: DouyinPost,
    ): DouyinCoverFile {
        val existing = findValidCover(coversDir, index)
        if (existing != null) return DouyinCoverFile(index, existing, null)
        val candidates = post.coverCandidates().take(4)
        var lastError = "no_url"
        for (url in candidates) {
            for (attempt in 0 until 2) {
                val tmp = File(coversDir, ".cover_${index}_$attempt.part")
                try {
                    val outcome = transport.downloadToFile(
                        url = url,
                        headers = DouyinMediaHeaders.media(),
                        timeoutSeconds = 45,
                        target = tmp,
                    )
                    if (outcome.code !in 200..299) {
                        lastError = "HTTP ${outcome.code}"
                        continue
                    }
                    val ext = DouyinMediaFormat.imageExtensionOf(tmp)
                        ?: throw DouyinMediaException("not an image")
                    val target = uniqueCoverTarget(coversDir, index, ext)
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                    return DouyinCoverFile(index, target, url)
                } catch (e: CancellationException) {
                    tmp.delete()
                    throw e
                } catch (e: Exception) {
                    lastError = e.message ?: e.javaClass.simpleName
                    tmp.delete()
                    if (attempt == 0) sleep(400)
                }
            }
        }
        throw DouyinMediaException("missing cover for work #$index: $lastError")
    }

    private fun findValidCover(coversDir: File, index: Int): File? {
        val prefix = index.toString().padStart(3, '0')
        return coversDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("$prefix.") }
            ?.sortedBy { it.name }
            ?.firstOrNull { DouyinMediaFormat.imageExtensionOf(it) != null }
    }

    private fun uniqueCoverTarget(coversDir: File, index: Int, ext: String): File {
        val prefix = index.toString().padStart(3, '0')
        coversDir.listFiles()
            ?.filter { it.name.startsWith("$prefix.") && it.name != "$prefix$ext" }
            ?.forEach { it.delete() }
        return File(coversDir, "$prefix$ext")
    }
}

data class DouyinDownloadedImage(
    val number: Int,
    val file: File,
    val url: String?,
)

data class DouyinDownloadedWork(
    val index: Int,
    val awemeId: String,
    val desc: String,
    val isImagePost: Boolean,
    val folder: File,
    val images: List<DouyinDownloadedImage>,
    val videoFile: File?,
    val videoUrl: String?,
    val bitRate: Long,
)

class DouyinMediaDownloader(
    private val transport: DouyinHttpTransport,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun downloadSelected(
        accountDir: File,
        posts: List<DouyinPost>,
        selectedIndices: List<Int>,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): List<DouyinDownloadedWork> {
        val outRoot = File(accountDir, "selected").apply { mkdirs() }
        val works = ArrayList<DouyinDownloadedWork>()
        val sorted = selectedIndices.distinct().sorted()
        for ((position, idx) in sorted.withIndex()) {
            if (idx !in 1..posts.size) throw DouyinMediaException("selected index out of range: $idx")
            val post = posts[idx - 1]
            val folder = File(outRoot, "${idx.toString().padStart(3, '0')}_${post.awemeId}").apply { mkdirs() }
            if (post.isImagePost) {
                works.add(downloadImagePost(idx, post, folder))
            } else {
                works.add(downloadVideoPost(idx, post, folder))
            }
            onProgress(position + 1, sorted.size)
        }
        return works
    }

    private suspend fun downloadImagePost(
        index: Int,
        post: DouyinPost,
        folder: File,
    ): DouyinDownloadedWork {
        val count = post.images.size
        val width = maxOf(2, count.toString().length)
        val images = ArrayList<DouyinDownloadedImage>()
        for ((zeroBased, asset) in post.images.withIndex()) {
            val number = zeroBased + 1
            val stem = number.toString().padStart(width, '0')
            val existing = findImage(folder, stem)
            if (existing != null) {
                images.add(DouyinDownloadedImage(number, existing, null))
                continue
            }
            val file = downloadFirst(
                candidates = asset.urls,
                kind = DownloadKind.Image,
                targetStem = File(folder, stem),
            )
            images.add(DouyinDownloadedImage(number, file.file, file.url))
        }
        return DouyinDownloadedWork(
            index = index,
            awemeId = post.awemeId,
            desc = post.desc,
            isImagePost = true,
            folder = folder,
            images = images,
            videoFile = null,
            videoUrl = null,
            bitRate = 0L,
        )
    }

    private suspend fun downloadVideoPost(
        index: Int,
        post: DouyinPost,
        folder: File,
    ): DouyinDownloadedWork {
        val existing = File(folder, "video.mp4")
        if (isValidMp4(existing)) {
            return DouyinDownloadedWork(
                index = index,
                awemeId = post.awemeId,
                desc = post.desc,
                isImagePost = false,
                folder = folder,
                images = emptyList(),
                videoFile = existing,
                videoUrl = null,
                bitRate = post.video?.bitRate ?: 0L,
            )
        }
        val video = post.video ?: throw DouyinMediaException("missing video asset for work #$index")
        val downloaded = downloadFirst(
            candidates = video.playUrls,
            kind = DownloadKind.Video,
            targetStem = File(folder, "video"),
        )
        return DouyinDownloadedWork(
            index = index,
            awemeId = post.awemeId,
            desc = post.desc,
            isImagePost = false,
            folder = folder,
            images = emptyList(),
            videoFile = downloaded.file,
            videoUrl = downloaded.url,
            bitRate = video.bitRate,
        )
    }

    private data class Downloaded(val file: File, val url: String)

    private enum class DownloadKind { Image, Video }

    private suspend fun downloadFirst(
        candidates: List<String>,
        kind: DownloadKind,
        targetStem: File,
    ): Downloaded {
        var lastError = "no candidate"
        val attempts = 2
        for (url in candidates) {
            for (attempt in 0 until attempts) {
                val tmp = File(targetStem.parentFile, ".${targetStem.name}_$attempt.part")
                try {
                    val outcome = transport.downloadToFile(
                        url = url,
                        headers = DouyinMediaHeaders.media(),
                        timeoutSeconds = if (kind == DownloadKind.Video) 90 else 45,
                        target = tmp,
                    )
                    if (outcome.code !in 200..299) {
                        lastError = "HTTP ${outcome.code}"
                        continue
                    }
                    val finalFile = when (kind) {
                        DownloadKind.Image -> {
                            val ext = DouyinMediaFormat.imageExtensionOf(tmp)
                                ?: throw DouyinMediaException("not an image")
                            File(targetStem.parentFile, targetStem.name + ext)
                        }
                        DownloadKind.Video -> {
                            if (!isValidMp4(tmp)) throw DouyinMediaException("not a valid mp4")
                            File(targetStem.parentFile, targetStem.name + ".mp4")
                        }
                    }
                    if (!tmp.renameTo(finalFile)) {
                        tmp.copyTo(finalFile, overwrite = true)
                        tmp.delete()
                    }
                    return Downloaded(finalFile, url)
                } catch (e: CancellationException) {
                    tmp.delete()
                    throw e
                } catch (e: Exception) {
                    lastError = e.message ?: e.javaClass.simpleName
                    tmp.delete()
                    if (attempt < attempts - 1) sleep(if (kind == DownloadKind.Video) 700 else 400)
                }
            }
        }
        throw DouyinMediaException("download failed: $lastError")
    }

    private fun findImage(folder: File, stem: String): File? =
        folder.listFiles()
            ?.filter { it.isFile && it.nameWithoutExtension == stem }
            ?.sortedBy { it.name }
            ?.firstOrNull { DouyinMediaFormat.imageExtensionOf(it) != null }

    private fun isValidMp4(file: File): Boolean {
        if (!file.isFile || file.length() < 256) return false
        val head = DouyinMediaFormat.readHead(file)
        if (!DouyinMediaFormat.isMp4(head)) return false
        return true
    }
}
