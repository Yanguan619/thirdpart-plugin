package com.dsh.vbz.plugin.comic

import android.graphics.Bitmap
import android.graphics.BitmapFactory

/** 自动裁剪后的内容区域（右/下为开区间）。 */
data class PageCropBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

/**
 * 漫画页白边自动裁剪。
 *
 * 只裁剪四边连续、整列/整行都是近白色的空白带；不会裁掉页面内的白色画稿。
 * 为防止极端图片（几乎全白、扫描异常）被裁成细条，单边最多裁 25%，裁剪后
 * 宽高都必须保留至少 40%。不满足条件时返回 null，保持原图。
 */
object ComicPageCropper {
    private const val MAX_ANALYZE_DIMENSION = 512
    private const val MAX_CROP_FRACTION = 0.25f
    private const val MIN_CONTENT_FRACTION = 0.40f
    private const val MIN_WHITE_CHANNEL = 236
    private const val MAX_CHROMA = 24

    fun isBlankPixel(pixel: Int): Boolean {
        val alpha = (pixel ushr 24) and 0xFF
        if (alpha < 16) return true
        val r = (pixel ushr 16) and 0xFF
        val g = (pixel ushr 8) and 0xFF
        val b = pixel and 0xFF
        val minChannel = minOf(r, g, b)
        val maxChannel = maxOf(r, g, b)
        return minChannel >= MIN_WHITE_CHANNEL && maxChannel - minChannel <= MAX_CHROMA
    }

    /**
     * 纯函数裁剪边界检测，便于单测；[isBlank] 返回指定坐标是否为白色空白。
     */
    fun detectCropBounds(
        width: Int,
        height: Int,
        isBlank: (x: Int, y: Int) -> Boolean
    ): PageCropBounds? {
        if (width <= 0 || height <= 0) return null
        val maxCropX = (width * MAX_CROP_FRACTION).toInt()
        val maxCropY = (height * MAX_CROP_FRACTION).toInt()

        var left = 0
        while (left < width) {
            if (left > maxCropX) return null
            if (!columnBlank(left, height, isBlank)) break
            left++
        }
        if (left >= width) return null

        var right = width - 1
        while (right > left) {
            if (width - 1 - right > maxCropX) return null
            if (!columnBlank(right, height, isBlank)) break
            right--
        }

        var top = 0
        while (top < height) {
            if (top > maxCropY) return null
            if (!rowBlank(top, left, right, isBlank)) break
            top++
        }
        if (top >= height) return null

        var bottom = height - 1
        while (bottom > top) {
            if (height - 1 - bottom > maxCropY) return null
            if (!rowBlank(bottom, left, right, isBlank)) break
            bottom--
        }

        val bounds = PageCropBounds(left, top, right + 1, bottom + 1)
        if (bounds.width == width && bounds.height == height) return null
        if (bounds.width < width * MIN_CONTENT_FRACTION) return null
        if (bounds.height < height * MIN_CONTENT_FRACTION) return null
        return bounds
    }

    private fun columnBlank(
        x: Int,
        height: Int,
        isBlank: (x: Int, y: Int) -> Boolean
    ): Boolean {
        for (y in 0 until height) {
            if (!isBlank(x, y)) return false
        }
        return true
    }

    private fun rowBlank(
        y: Int,
        left: Int,
        right: Int,
        isBlank: (x: Int, y: Int) -> Boolean
    ): Boolean {
        for (x in left..right) {
            if (!isBlank(x, y)) return false
        }
        return true
    }

    /** 解码一份小尺寸采样图估算裁剪后的宽高比；解码失败或无裁剪返回 null。 */
    fun analyzeAspectRatio(bytes: ByteArray): Float? {
        if (bytes.isEmpty()) return null
        return try {
            val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOptions)
            val sourceWidth = boundsOptions.outWidth
            val sourceHeight = boundsOptions.outHeight
            if (sourceWidth <= 0 || sourceHeight <= 0) return null
            var sampleSize = 1
            while (
                maxOf(sourceWidth, sourceHeight) / sampleSize > MAX_ANALYZE_DIMENSION
            ) {
                sampleSize *= 2
            }
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
            try {
                analyzeAspectRatio(bitmap)
            } finally {
                bitmap.recycle()
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** 对已解码（可采样）位图估算裁剪白边后的宽高比；无裁剪或检测失败返回 null。 */
    fun analyzeAspectRatio(bitmap: Bitmap): Float? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        val bounds = boundsOf(bitmap) ?: return null
        val ratio = bounds.width.toFloat() / bounds.height.toFloat()
        if (!ratio.isFinite() || ratio <= 0f) return null
        return ratio.coerceIn(ImageAspectRatio.MIN_RATIO, ImageAspectRatio.MAX_RATIO)
    }

    /** 裁剪已解码位图；不需要裁剪或检测失败时原样返回 [bitmap]。 */
    fun crop(bitmap: Bitmap): Bitmap {
        val bounds = try {
            boundsOf(bitmap)
        } catch (_: Throwable) {
            null
        } ?: return bitmap
        return try {
            Bitmap.createBitmap(
                bitmap,
                bounds.left,
                bounds.top,
                bounds.width,
                bounds.height
            )
        } catch (_: Throwable) {
            bitmap
        }
    }

    private fun boundsOf(bitmap: Bitmap): PageCropBounds? {
        if (bitmap.isRecycled) return null
        return detectCropBounds(bitmap.width, bitmap.height) { x, y ->
            isBlankPixel(bitmap.getPixel(x, y))
        }
    }
}
