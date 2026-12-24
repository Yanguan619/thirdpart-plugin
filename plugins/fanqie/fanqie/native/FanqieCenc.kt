package com.dsh.vbz.plugin.fanqie.native

import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/**
 * 番茄 MP4/M4A 的 CENC-AES-CTR 内存解密（只处理内存字节，不写盘）。
 *
 * 移植自参考实现：从 moov 读取 encv/enca、tenc、stsz、stsc、stco/co64、senc，
 * 生成等长的头改写补丁与加密区间，再按 AES-CTR 的 128-bit 计数器逐样本解密并
 * 把 encv/enca 改为 sinf/frma 声明的真实编码、sinf 置为 free。
 */
object FanqieCenc {
    private const val MAX_STSZ_SAMPLES = 10_000_000

    private data class Box(val off: Int, val size: Int, val header: Int, val type: String)

    private data class Patch(val off: Long, val bytes: ByteArray)

    private data class EncRange(
        val off: Long,
        val size: Long,
        val counter0: ByteArray,
        val base: Long
    )

    private data class SampleRange(val off: Long, val size: Long)

    private data class StscEntry(val firstChunk: Int, val samplesPerChunk: Int)

    private data class SubSample(val clear: Int, val encrypted: Int)

    private data class SencEntry(val iv: ByteArray, val subsamples: List<SubSample>)

    private data class CencIndex(val patches: List<Patch>, val ranges: List<EncRange>)

    fun needsDecrypt(data: ByteArray): Boolean =
        trackBoxes(data).any { it["encv"]?.isNotEmpty() == true || it["enca"]?.isNotEmpty() == true }

    /**
     * 返回解密后的新字节数组。未加密文件原样返回副本；密钥长度只接受 16/24/32 字节。
     */
    fun decrypt(data: ByteArray, key: ByteArray): ByteArray {
        require(key.size == 16 || key.size == 24 || key.size == 32) { "invalid CENC content key length" }
        val out = data.copyOf()
        val index = buildIndex(data, data.size.toLong()) ?: return out
        applyIndex(out, index, key)
        return out
    }

    private fun buildIndex(data: ByteArray, fileLen: Long): CencIndex? {
        val patches = ArrayList<Patch>()
        val ranges = ArrayList<EncRange>()
        var anyEncrypted = false
        for (boxes in trackBoxes(data)) {
            if (boxes["encv"]?.isNotEmpty() == true || boxes["enca"]?.isNotEmpty() == true) {
                anyEncrypted = true
            }
            collectPatches(data, boxes, 0L, patches)
            val sencBoxes = boxes["senc"].orEmpty()
            val stszBoxes = boxes["stsz"].orEmpty()
            val stscBoxes = boxes["stsc"].orEmpty()
            if (sencBoxes.isEmpty() || stszBoxes.isEmpty() || stscBoxes.isEmpty()) continue
            val chunkBox = boxes["stco"]?.firstOrNull() ?: boxes["co64"]?.firstOrNull() ?: continue
            val sampleSizes = parseStsz(data, stszBoxes[0])
            val chunkOffsets = parseChunkOffsets(data, chunkBox)
            val stscEntries = parseStsc(data, stscBoxes[0])
            val samples = sampleOffsets(stscEntries, chunkOffsets, sampleSizes)
            var ivSize = trackIvSize(data, boxes)
            if (ivSize == 0) ivSize = 8
            val sencEntries = parseSenc(data, sencBoxes[0], ivSize)
            val n = minOf(samples.size, sencEntries.size)
            for (i in 0 until n) {
                val sample = samples[i]
                val entry = sencEntries[i]
                if (sample.size <= 0L) continue
                val needsKeystream = entry.subsamples.isEmpty() || entry.subsamples.any { it.encrypted > 0 }
                if (needsKeystream && entry.iv.size != 8 && entry.iv.size != 16) {
                    throw IllegalArgumentException("unsupported CENC IV size: ${entry.iv.size}")
                }
                val counter0 = ByteArray(16)
                val copyLen = minOf(entry.iv.size, 16)
                System.arraycopy(entry.iv, 0, counter0, 0, copyLen)
                if (entry.subsamples.isNotEmpty()) {
                    var pos = sample.off
                    var base = 0L
                    for (sub in entry.subsamples) {
                        pos += sub.clear.toLong()
                        if (sub.encrypted > 0) {
                            val off = pos
                            val size = sub.encrypted.toLong()
                            if (off + size <= fileLen) {
                                ranges += EncRange(off, size, counter0.copyOf(), base)
                                base += size
                            }
                        }
                        pos += sub.encrypted.toLong()
                    }
                } else {
                    val off = sample.off
                    val size = sample.size
                    if (off + size <= fileLen) {
                        ranges += EncRange(off, size, counter0, 0L)
                    }
                }
            }
        }
        if (!anyEncrypted) return null
        patches.sortBy { it.off }
        ranges.sortBy { it.off }
        return CencIndex(patches, ranges)
    }

    private fun applyIndex(buf: ByteArray, index: CencIndex, key: ByteArray) {
        val len = buf.size
        for (patch in index.patches) {
            val start = patch.off
            if (start >= len) continue
            val srcStart = 0
            val srcEnd = minOf(patch.bytes.size.toLong(), len - start).toInt()
            if (srcEnd > srcStart) {
                System.arraycopy(patch.bytes, srcStart, buf, start.toInt(), srcEnd)
            }
        }
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        for (range in index.ranges) {
            val start = range.off
            val end = minOf(range.off + range.size, len.toLong())
            if (start >= end) continue
            val firstPos = range.base + (start - range.off)
            val blockOff = (firstPos % 16L).toInt()
            val span = (end - start)
            val blocks = ((blockOff + span + 15L) / 16L).toInt()
            val counters = ByteArray(blocks * 16)
            val firstBlock = firstPos / 16L
            for (i in 0 until blocks) {
                val counter = counterPlus(range.counter0, firstBlock + i)
                System.arraycopy(counter, 0, counters, i * 16, 16)
            }
            val keystream = cipher.doFinal(counters)
            val dstStart = start.toInt()
            val count = span.toInt()
            for (i in 0 until count) {
                buf[dstStart + i] = (buf[dstStart + i].toInt() xor keystream[blockOff + i].toInt()).toByte()
            }
        }
    }

    private fun counterPlus(counter0: ByteArray, blocks: Long): ByteArray {
        var hi = readU64(counter0, 0)
        var lo = readU64(counter0, 8)
        val newLo = lo + blocks
        if (java.lang.Long.compareUnsigned(newLo, lo) < 0) hi += 1
        lo = newLo
        val out = ByteArray(16)
        writeU64(out, 0, hi)
        writeU64(out, 8, lo)
        return out
    }

    private fun collectPatches(
        data: ByteArray,
        boxes: Map<String, List<Box>>,
        baseOff: Long,
        out: MutableList<Patch>
    ) {
        for ((type, fallback) in listOf("encv" to "hvc1", "enca" to "mp4a")) {
            for (b in boxes[type].orEmpty()) {
                if (b.off + 8 <= data.size) {
                    val replacement = sampleEntryFormat(data, b).ifEmpty { fallback }
                    out += Patch(baseOff + b.off + 4, replacement.encodeToByteArray())
                }
                val childStart = childrenStart(type, b.off, b.header) ?: continue
                for (child in iterBoxes(data, childStart, b.off + b.size)) {
                    if (child.type == "sinf") {
                        val header = ByteArray(8)
                        writeU32(header, 0, 8)
                        "free".encodeToByteArray().copyInto(header, 4)
                        out += Patch(baseOff + child.off, header)
                        val start = child.off + 8
                        val end = minOf(child.off + child.size, data.size)
                        if (start < end) {
                            out += Patch(baseOff + start, ByteArray(end - start))
                        }
                        break
                    }
                }
            }
        }
    }

    private fun sampleEntryFormat(data: ByteArray, entry: Box): String {
        val childStart = childrenStart(entry.type, entry.off, entry.header) ?: return ""
        for (child in iterBoxes(data, childStart, entry.off + entry.size)) {
            if (child.type != "sinf") continue
            for (grand in iterBoxes(data, child.off + child.header, child.off + child.size)) {
                if (grand.type != "frma" || grand.off + 12 > data.size) continue
                val fmt = data.copyOfRange(grand.off + 8, grand.off + 12)
                if (fmt.all { (it.toInt() and 0xFF) in 0x20..0x7E }) return fmt.toString(Charsets.US_ASCII)
            }
        }
        return ""
    }

    private fun trackBoxes(data: ByteArray): List<Map<String, List<Box>>> {
        val tracks = ArrayList<Map<String, List<Box>>>()
        for (b in iterBoxes(data, 0, data.size)) {
            if (b.type != "moov") continue
            for (child in iterBoxes(data, b.off + b.header, b.off + b.size)) {
                if (child.type != "trak") continue
                val found = LinkedHashMap<String, MutableList<Box>>()
                walkBoxes(data, child.off + child.header, child.off + child.size, found)
                tracks += found
            }
        }
        return tracks
    }

    private fun walkBoxes(
        data: ByteArray,
        childStart: Int,
        childEnd: Int,
        found: MutableMap<String, MutableList<Box>>
    ) {
        for (b in iterBoxes(data, childStart, childEnd)) {
            found.getOrPut(b.type) { ArrayList() } += b
            val nestedStart = childrenStart(b.type, b.off, b.header)
            if (nestedStart != null && nestedStart < b.off + b.size) {
                walkBoxes(data, nestedStart, b.off + b.size, found)
            }
        }
    }

    private fun iterBoxes(data: ByteArray, start: Int, endIn: Int): List<Box> {
        val end = minOf(endIn, data.size)
        val boxes = ArrayList<Box>()
        var off = start
        while (off + 8 <= end) {
            var sizeLong = readU32(data, off).toLong()
            val type = data.copyOfRange(off + 4, off + 8).toString(Charsets.US_ASCII)
            var header = 8
            if (sizeLong == 1L) {
                if (off + 16 > end) break
                val size64 = readU64(data, off + 8)
                if (size64 < 0 || size64 > Int.MAX_VALUE) break
                sizeLong = size64
                header = 16
            } else if (sizeLong == 0L) {
                sizeLong = (end - off).toLong()
            }
            if (sizeLong < header || sizeLong > Int.MAX_VALUE || off + sizeLong > end) break
            boxes += Box(off, sizeLong.toInt(), header, type)
            off += sizeLong.toInt()
        }
        return boxes
    }

    private fun childrenStart(type: String, off: Int, header: Int): Int? = when (type) {
        "moov", "trak", "mdia", "minf", "stbl", "dinf", "edts", "udta" -> off + header
        "stsd" -> off + header + 8
        "encv", "avc1", "hvc1", "hev1" -> off + header + 78
        "enca", "mp4a" -> off + header + 28
        else -> null
    }

    private fun parseStsz(data: ByteArray, b: Box): List<Long> {
        var p = b.off + 12
        if (p + 8 > data.size) return emptyList()
        val sampleSize = readU32(data, p).toLong()
        val sampleCount = readU32(data, p + 4)
        p += 8
        val out = ArrayList<Long>()
        if (sampleSize != 0L) {
            if (sampleCount > MAX_STSZ_SAMPLES) return emptyList()
            val total = sampleCount.toLong() * sampleSize
            if (total > data.size) return emptyList()
            for (i in 0 until sampleCount) out += sampleSize
            return out
        }
        var i = 0
        while (i < sampleCount && p + i * 4 + 4 <= data.size) {
            out += readU32(data, p + i * 4).toLong()
            i++
        }
        return out
    }

    private fun parseChunkOffsets(data: ByteArray, b: Box): List<Long> {
        var p = b.off + 12
        if (p + 4 > data.size) return emptyList()
        val entryCount = readU32(data, p)
        p += 4
        val out = ArrayList<Long>()
        if (b.type == "co64") {
            var i = 0
            while (i < entryCount && p + i * 8 + 8 <= data.size) {
                out += readU64(data, p + i * 8)
                i++
            }
        } else {
            var i = 0
            while (i < entryCount && p + i * 4 + 4 <= data.size) {
                out += readU32(data, p + i * 4).toLong()
                i++
            }
        }
        return out
    }

    private fun parseStsc(data: ByteArray, b: Box): List<StscEntry> {
        var p = b.off + 12
        if (p + 4 > data.size) return emptyList()
        val entryCount = readU32(data, p)
        p += 4
        val out = ArrayList<StscEntry>()
        var i = 0
        while (i < entryCount && p + i * 12 + 12 <= data.size) {
            out += StscEntry(readU32(data, p + i * 12), readU32(data, p + i * 12 + 4))
            i++
        }
        return out
    }

    private fun sampleOffsets(
        stscEntries: List<StscEntry>,
        chunkOffsets: List<Long>,
        sampleSizes: List<Long>
    ): List<SampleRange> {
        val offsets = ArrayList<SampleRange>()
        var sampleIndex = 0
        var stscIndex = 0
        chunkOffsets.forEachIndexed { chunkIndex, chunkOff ->
            val oneBasedChunk = chunkIndex + 1
            while (stscIndex + 1 < stscEntries.size &&
                stscEntries[stscIndex + 1].firstChunk <= oneBasedChunk
            ) {
                stscIndex++
            }
            if (stscIndex >= stscEntries.size) return offsets
            var off = chunkOff
            val perChunk = stscEntries[stscIndex].samplesPerChunk
            for (k in 0 until perChunk) {
                if (sampleIndex >= sampleSizes.size) return offsets
                val size = sampleSizes[sampleIndex]
                offsets += SampleRange(off, size)
                off += size
                sampleIndex++
            }
        }
        return offsets
    }

    private fun trackIvSize(data: ByteArray, boxes: Map<String, List<Box>>): Int {
        for (b in boxes["tenc"].orEmpty()) {
            if (b.size >= 32 && b.off + 16 <= data.size) {
                return data[b.off + 15].toInt() and 0xFF
            }
        }
        return 0
    }

    private fun parseSenc(data: ByteArray, b: Box, ivSize: Int): List<SencEntry> {
        if (b.off + 16 > data.size) return emptyList()
        val flags = ((data[b.off + 9].toInt() and 0xFF) shl 16) or
            ((data[b.off + 10].toInt() and 0xFF) shl 8) or
            (data[b.off + 11].toInt() and 0xFF)
        val sampleCount = readU32(data, b.off + 12)
        var p = b.off + 16
        val end = minOf(b.off + b.size, data.size)
        val entries = ArrayList<SencEntry>()
        for (i in 0 until sampleCount) {
            if (p + ivSize > end) break
            val iv = data.copyOfRange(p, p + ivSize)
            p += ivSize
            val subs = ArrayList<SubSample>()
            if (flags and 0x02 != 0) {
                if (p + 2 > end) break
                val subCount = readU16(data, p)
                p += 2
                for (j in 0 until subCount) {
                    if (p + 6 > end) break
                    subs += SubSample(readU16(data, p), readU32(data, p + 2))
                    p += 6
                }
            }
            entries += SencEntry(iv, subs)
        }
        return entries
    }

    private fun readU16(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 8) or (data[off + 1].toInt() and 0xFF)

    private fun readU32(data: ByteArray, off: Int): Int =
        ((data[off].toInt() and 0xFF) shl 24) or
            ((data[off + 1].toInt() and 0xFF) shl 16) or
            ((data[off + 2].toInt() and 0xFF) shl 8) or
            (data[off + 3].toInt() and 0xFF)

    private fun readU64(data: ByteArray, off: Int): Long {
        var value = 0L
        for (i in 0 until 8) value = (value shl 8) or (data[off + i].toLong() and 0xFF)
        return value
    }

    private fun writeU32(out: ByteArray, off: Int, value: Int) {
        out[off] = (value ushr 24).toByte()
        out[off + 1] = (value ushr 16).toByte()
        out[off + 2] = (value ushr 8).toByte()
        out[off + 3] = value.toByte()
    }

    private fun writeU64(out: ByteArray, off: Int, value: Long) {
        for (i in 0 until 8) out[off + i] = (value ushr (56 - i * 8)).toByte()
    }
}
