package com.dsh.vbz.plugin.comic

/**
 * 从图片字节头部解析宽高比（width / height），纯 Kotlin，不依赖 Android 或图片解码库。
 *
 * 支持：JPEG SOF、PNG IHDR、WebP VP8 / VP8L / VP8X、GIF（可选）。
 * 未知格式、损坏/截断头部或非法尺寸回退 [DEFAULT_RATIO]；结果限制在
 * [MIN_RATIO]..[MAX_RATIO]，避免极端比例把竖滑容器压成细条或无限拉高。
 */
object ImageAspectRatio {
    const val DEFAULT_RATIO = 0.75f
    const val MIN_RATIO = 0.2f
    const val MAX_RATIO = 5.0f

    fun ratio(bytes: ByteArray?): Float {
        if (bytes == null || bytes.size < 4) return DEFAULT_RATIO
        val parsed = when {
            isJpeg(bytes) -> jpegRatio(bytes)
            isPng(bytes) -> pngRatio(bytes)
            isGif(bytes) -> gifRatio(bytes)
            isWebp(bytes) -> webpRatio(bytes)
            else -> null
        }
        if (parsed == null || !parsed.isFinite() || parsed <= 0f) return DEFAULT_RATIO
        return parsed.coerceIn(MIN_RATIO, MAX_RATIO)
    }

    private fun isJpeg(bytes: ByteArray): Boolean =
        bytes.size >= 2 && u8(bytes, 0) == 0xFF && u8(bytes, 1) == 0xD8

    private fun isPng(bytes: ByteArray): Boolean {
        if (bytes.size < 24) return false
        val signature = intArrayOf(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        return signature.indices.all { u8(bytes, it) == signature[it] }
    }

    private fun isGif(bytes: ByteArray): Boolean {
        if (bytes.size < 10) return false
        return ascii(bytes, 0, 6) == "GIF87a" || ascii(bytes, 0, 6) == "GIF89a"
    }

    private fun isWebp(bytes: ByteArray): Boolean {
        return bytes.size >= 16 &&
            ascii(bytes, 0, 4) == "RIFF" &&
            ascii(bytes, 8, 4) == "WEBP"
    }

    private fun jpegRatio(bytes: ByteArray): Float? {
        var offset = 2
        while (offset + 1 < bytes.size) {
            if (u8(bytes, offset) != 0xFF) {
                offset++
                continue
            }
            var markerPos = offset
            while (markerPos < bytes.size && u8(bytes, markerPos) == 0xFF) {
                markerPos++
            }
            if (markerPos >= bytes.size) return null
            val marker = u8(bytes, markerPos)
            offset = markerPos + 1
            // 独立标记（无长度字段）
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) continue
            // SOS/EOI 出现在 SOF 之前，说明没有可用尺寸
            if (marker == 0xD9 || marker == 0xDA) return null
            if (offset + 2 > bytes.size) return null
            val length = be16(bytes, offset)
            if (length < 2 || offset + length > bytes.size) return null
            if (marker in SOF_MARKERS) {
                if (length < 7 || offset + 7 > bytes.size) return null
                val height = be16(bytes, offset + 3)
                val width = be16(bytes, offset + 5)
                if (width <= 0 || height <= 0) return null
                return width.toFloat() / height.toFloat()
            }
            offset += length
        }
        return null
    }

    private fun pngRatio(bytes: ByteArray): Float? {
        // PNG 签名 8 字节后是 IHDR：长度(4) + "IHDR"(4) + width(4) + height(4)
        if (bytes.size < 24) return null
        if (ascii(bytes, 12, 4) != "IHDR") return null
        val width = u32BE(bytes, 16)
        val height = u32BE(bytes, 20)
        if (width <= 0L || height <= 0L) return null
        return width.toFloat() / height.toFloat()
    }

    private fun gifRatio(bytes: ByteArray): Float? {
        val width = le16(bytes, 6)
        val height = le16(bytes, 8)
        if (width <= 0 || height <= 0) return null
        return width.toFloat() / height.toFloat()
    }

    private fun webpRatio(bytes: ByteArray): Float? {
        if (bytes.size < 20) return null
        return when (ascii(bytes, 12, 4)) {
            "VP8 " -> {
                if (bytes.size < 30) return null
                // chunk data 位于 20：3 字节 frame tag，随后 9D 01 2A 起始码
                if (u8(bytes, 23) != 0x9D || u8(bytes, 24) != 0x01 || u8(bytes, 25) != 0x2A) {
                    return null
                }
                val width = le16(bytes, 26) and 0x3FFF
                val height = le16(bytes, 28) and 0x3FFF
                if (width <= 0 || height <= 0) return null
                width.toFloat() / height.toFloat()
            }
            "VP8L" -> {
                if (bytes.size < 25 || u8(bytes, 20) != 0x2F) return null
                val bits = u32LE(bytes, 21)
                val width = ((bits and 0x3FFFL) + 1L)
                val height = (((bits shr 14) and 0x3FFFL) + 1L)
                if (width <= 0L || height <= 0L) return null
                width.toFloat() / height.toFloat()
            }
            "VP8X" -> {
                if (bytes.size < 30) return null
                val width = 1L + u24LE(bytes, 24)
                val height = 1L + u24LE(bytes, 27)
                if (width <= 0L || height <= 0L) return null
                width.toFloat() / height.toFloat()
            }
            else -> null
        }
    }

    private fun u8(bytes: ByteArray, index: Int): Int = bytes[index].toInt() and 0xFF

    private fun le16(bytes: ByteArray, index: Int): Int =
        u8(bytes, index) or (u8(bytes, index + 1) shl 8)

    private fun be16(bytes: ByteArray, index: Int): Int =
        (u8(bytes, index) shl 8) or u8(bytes, index + 1)

    private fun u24LE(bytes: ByteArray, index: Int): Long =
        u8(bytes, index).toLong() or
            (u8(bytes, index + 1).toLong() shl 8) or
            (u8(bytes, index + 2).toLong() shl 16)

    private fun u32LE(bytes: ByteArray, index: Int): Long =
        u8(bytes, index).toLong() or
            (u8(bytes, index + 1).toLong() shl 8) or
            (u8(bytes, index + 2).toLong() shl 16) or
            (u8(bytes, index + 3).toLong() shl 24)

    private fun u32BE(bytes: ByteArray, index: Int): Long =
        (u8(bytes, index).toLong() shl 24) or
            (u8(bytes, index + 1).toLong() shl 16) or
            (u8(bytes, index + 2).toLong() shl 8) or
            u8(bytes, index + 3).toLong()

    private fun ascii(bytes: ByteArray, index: Int, length: Int): String {
        if (index < 0 || index + length > bytes.size) return ""
        val chars = CharArray(length)
        for (i in 0 until length) {
            chars[i] = (u8(bytes, index + i)).toChar()
        }
        return String(chars)
    }

    private val SOF_MARKERS = setOf(
        0xC0, 0xC1, 0xC2, 0xC3,
        0xC5, 0xC6, 0xC7,
        0xC9, 0xCA, 0xCB,
        0xCD, 0xCE, 0xCF
    )
}
