package com.dsh.vbz.plugin.mihon

import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.jar.JarFile
import java.util.zip.ZipEntry

data class CopyMangaApkInspection(
    val sha256: String,
    val signerSha256: String,
    val sizeBytes: Long,
    val dexCount: Int
)

class MihonApkValidationException(message: String) : Exception(message)

/**
 * CopyManga 扩展 APK 的结构、签名与目标类校验。
 *
 * 这里不执行 APK 中的类。只有 V1/JAR 签名完整、所有代码项签名者一致、
 * 含有效 DEX 且确实包含 CopyManga 扩展类时才返回元数据。
 */
object CopyMangaApkInspector {
    const val MAX_APK_BYTES = 20L * 1024 * 1024
    const val MAX_DEX_BYTES = 32L * 1024 * 1024
    const val MAX_TOTAL_UNCOMPRESSED_BYTES = 96L * 1024 * 1024
    const val MAX_ZIP_ENTRIES = 2_048

    internal const val COPY_MANGA_CLASS_DESCRIPTOR =
        "Leu/kanade/tachiyomi/extension/zh/copymanga/CopyManga;"

    fun inspect(file: File): CopyMangaApkInspection =
        inspect(file, COPY_MANGA_CLASS_DESCRIPTOR, "CopyManga")

    fun inspect(file: File, allowed: AllowedMihonPlugin): CopyMangaApkInspection =
        inspect(file, allowed.classDescriptor, allowed.pluginId)

    private fun inspect(
        file: File,
        expectedClassDescriptor: String,
        pluginLabel: String
    ): CopyMangaApkInspection {
        requireFile(file)
        val signer = verifySignedContents(file)
        val dexEntries = collectDexEntries(file)
        var hasClass = false
        for (entry in dexEntries) {
            val dex = file.readDex(entry, MAX_DEX_BYTES)
            if (dexDefinesClass(dex, expectedClassDescriptor, entry.name)) {
                hasClass = true
            }
        }
        if (!hasClass) {
            throw MihonApkValidationException(
                "APK 不包含 $pluginLabel 扩展类，不能按该插件加载。"
            )
        }
        return CopyMangaApkInspection(
            sha256 = sha256(file),
            signerSha256 = signer,
            sizeBytes = file.length(),
            dexCount = dexEntries.size
        )
    }

    fun readDexFiles(file: File): List<ByteArray> {
        requireFile(file)
        var totalBytes = 0L
        return collectDexEntries(file).map { entry ->
            val dex = file.readDex(entry, MAX_DEX_BYTES)
            totalBytes += dex.size
            if (totalBytes > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                throw MihonApkValidationException("APK 的 DEX 总大小超过限制。")
            }
            dex
        }
    }

    internal fun dexDefinesClass(
        dex: ByteArray,
        classDescriptor: String,
        label: String = "DEX"
    ): Boolean {
        validateDexHeader(dex, label)
        val stringIdsSize = readUInt(dex, 56)
        val stringIdsOff = readUInt(dex, 60)
        val typeIdsSize = readUInt(dex, 64)
        val typeIdsOff = readUInt(dex, 68)
        val classDefsSize = readUInt(dex, 96)
        val classDefsOff = readUInt(dex, 100)

        requireTable(dex, label, "string_ids", stringIdsSize, 4, stringIdsOff)
        requireTable(dex, label, "type_ids", typeIdsSize, 4, typeIdsOff)
        requireTable(dex, label, "class_defs", classDefsSize, 32, classDefsOff)
        if (classDefsSize == 0) return false

        val expected = classDescriptor.toByteArray(Charsets.US_ASCII)
        for (index in 0 until classDefsSize) {
            val classIndex = readUInt(dex, classDefsOff + index * 32)
            if (classIndex !in 0 until typeIdsSize) {
                throw MihonApkValidationException("$label 的 class_def type_idx 越界。")
            }
            val descriptorIndex = readUInt(dex, typeIdsOff + classIndex * 4)
            if (descriptorIndex !in 0 until stringIdsSize) {
                throw MihonApkValidationException("$label 的 type_id descriptor_idx 越界。")
            }
            val stringDataOff = readUInt(dex, stringIdsOff + descriptorIndex * 4)
            if (stringDataOff < 112 || stringDataOff >= dex.size) {
                throw MihonApkValidationException("$label 的 string_data 偏移越界。")
            }
            if (stringDataMatches(dex, stringDataOff, expected, label)) {
                return true
            }
        }
        return false
    }

    fun sha256(file: File): String = file.inputStream().use(::sha256)

    private fun requireFile(file: File) {
        if (!file.isFile) {
            throw MihonApkValidationException("APK 文件不存在。")
        }
        if (file.length() !in 1..MAX_APK_BYTES) {
            throw MihonApkValidationException("APK 为空或超过 20 MiB 限制。")
        }
    }

    private fun verifySignedContents(file: File): String {
        var signerFingerprint: String? = null
        try {
            JarFile(file, true).use { jar ->
                val seenEntries = HashSet<String>()
                var entryCount = 0
                var totalBytes = 0L
                for (entry in jar.entries()) {
                    if (!seenEntries.add(entry.name)) {
                        throw MihonApkValidationException("APK 含重复 ZIP 路径：${entry.name}")
                    }
                    entryCount += 1
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        throw MihonApkValidationException("APK 文件项过多。")
                    }
                    if (entry.isDirectory) continue

                    val actualBytes = jar.getInputStream(entry).use { input ->
                        drain(input) { totalBytes += it }
                    }
                    if (totalBytes > MAX_TOTAL_UNCOMPRESSED_BYTES) {
                        throw MihonApkValidationException("APK 解压后体积过大。")
                    }
                    if (actualBytes < 0L) {
                        throw MihonApkValidationException("无法读取 APK 文件项：${entry.name}")
                    }
                    if (entry.name.startsWith("META-INF/", ignoreCase = true)) continue

                    val certificate = entry.certificates
                        ?.filterIsInstance<X509Certificate>()
                        ?.firstOrNull()
                        ?: throw MihonApkValidationException(
                            "APK 缺少完整签名，或使用了当前兼容层不支持的纯 V2 签名。"
                        )
                    val current = MessageDigest.getInstance("SHA-256")
                        .digest(certificate.encoded)
                        .toHex()
                    val expected = signerFingerprint
                    if (expected != null && expected != current) {
                        throw MihonApkValidationException("APK 内存在多个不同签名者。")
                    }
                    signerFingerprint = current
                }
            }
        } catch (e: MihonApkValidationException) {
            throw e
        } catch (e: SecurityException) {
            throw MihonApkValidationException("APK 签名校验失败：${e.message ?: "内容已被修改"}")
        } catch (e: Exception) {
            throw MihonApkValidationException("APK 结构或签名无效：${e.message ?: "无法读取"}")
        }
        return signerFingerprint
            ?: throw MihonApkValidationException("APK 没有可验证的签名者。")
    }

    private fun collectDexEntries(file: File): List<ZipEntry> {
        val dexByName = LinkedHashMap<Int, ZipEntry>()
        try {
            JarFile(file, false).use { jar ->
                val names = HashSet<String>()
                val entries = jar.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!names.add(entry.name)) {
                        throw MihonApkValidationException("APK 含重复 ZIP 路径：${entry.name}")
                    }
                    if (entry.isDirectory || !entry.name.startsWith("classes")) continue
                    val index = dexIndex(entry.name)
                    if (index == null) {
                        if (entry.name.matches(Regex("classes\\d+\\.dex"))) {
                            throw MihonApkValidationException("APK 的 DEX 编号无效：${entry.name}")
                        }
                        continue
                    }
                    if (dexByName.put(index, entry) != null) {
                        throw MihonApkValidationException("APK 含重复 DEX：${entry.name}")
                    }
                }
            }
        } catch (e: MihonApkValidationException) {
            throw e
        } catch (e: Exception) {
            throw MihonApkValidationException("无法读取 APK 的 DEX：${e.message ?: "格式错误"}")
        }
        val highest = dexByName.keys.maxOrNull()
            ?: throw MihonApkValidationException("APK 不含 classes.dex。")
        val expected = (1..highest).toList()
        if (dexByName.keys.sorted() != expected) {
            throw MihonApkValidationException("APK 的 DEX 编号不连续。")
        }
        return expected.map { dexByName.getValue(it) }
    }

    private fun dexIndex(name: String): Int? = when {
        name == "classes.dex" -> 1
        else -> Regex("classes(\\d+)\\.dex").matchEntire(name)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?.takeIf { it >= 2 }
    }

    private fun File.readDex(entry: ZipEntry, limit: Long): ByteArray {
        if (entry.size > limit) {
            throw MihonApkValidationException("${entry.name} 超过大小限制。")
        }
        val bytes = JarFile(this, false).use { jar ->
            jar.getInputStream(entry).use { input -> input.readLimited(limit, entry.name) }
        }
        validateDexHeader(bytes, entry.name)
        return bytes
    }

    private fun validateDexHeader(bytes: ByteArray, label: String) {
        if (bytes.size < 112 ||
            bytes[0] != 'd'.code.toByte() ||
            bytes[1] != 'e'.code.toByte() ||
            bytes[2] != 'x'.code.toByte() ||
            bytes[3] != '\n'.code.toByte() ||
            bytes[7] != 0.toByte()
        ) {
            throw MihonApkValidationException("$label 不是有效的 DEX 文件。")
        }
        val version = String(bytes, 4, 3, Charsets.US_ASCII)
        if (version !in setOf("035", "037", "038", "039", "040", "041")) {
            throw MihonApkValidationException("不支持的 DEX 版本：$version")
        }
        if ((readUInt(bytes, 32).toLong() and 0xFFFFFFFFL) != bytes.size.toLong()) {
            throw MihonApkValidationException("$label 的 DEX 长度与头声明不一致。")
        }
        if (readUInt(bytes, 36) != 112) {
            throw MihonApkValidationException("$label 的 DEX 头长度无效。")
        }
        if (readUInt(bytes, 40) != 0x12345678) {
            throw MihonApkValidationException("$label 的 DEX 字节序不受支持。")
        }
    }

    private fun requireTable(
        bytes: ByteArray,
        label: String,
        name: String,
        size: Int,
        itemSize: Int,
        offset: Int
    ) {
        if (size < 0 || offset < 0) {
            throw MihonApkValidationException("$label 的 $name 表无效。")
        }
        if (size == 0) return
        if (offset < 112) {
            throw MihonApkValidationException("$label 的 $name 表与头部重叠。")
        }
        val end = offset.toLong() + size.toLong() * itemSize.toLong()
        if (end > bytes.size.toLong()) {
            throw MihonApkValidationException("$label 的 $name 表越界。")
        }
    }

    private fun stringDataMatches(
        bytes: ByteArray,
        start: Int,
        expected: ByteArray,
        label: String
    ): Boolean {
        val (_, dataStart) = readUleb128(bytes, start, label)
        var index = dataStart
        var expectedIndex = 0
        var matches = true
        while (true) {
            if (index >= bytes.size) {
                throw MihonApkValidationException("$label 的 string_data 未以 0 结尾。")
            }
            val value = bytes[index].toInt() and 0xFF
            if (value == 0) {
                return matches && expectedIndex == expected.size
            }
            if (matches) {
                if (expectedIndex >= expected.size ||
                    value != (expected[expectedIndex].toInt() and 0xFF)
                ) {
                    matches = false
                } else {
                    expectedIndex += 1
                }
            }
            index += 1
        }
    }

    private fun readUleb128(
        bytes: ByteArray,
        start: Int,
        label: String
    ): Pair<Int, Int> {
        var value = 0
        var shift = 0
        var index = start
        repeat(5) {
            if (index >= bytes.size) {
                throw MihonApkValidationException("$label 的 ULEB128 越界。")
            }
            val current = bytes[index].toInt() and 0xFF
            index += 1
            value = value or ((current and 0x7F) shl shift)
            if ((current and 0x80) == 0) {
                return value to index
            }
            shift += 7
        }
        throw MihonApkValidationException("$label 的 ULEB128 过长。")
    }

    private fun readUInt(bytes: ByteArray, offset: Int): Int {
        if (offset < 0 || offset > bytes.size - 4) {
            throw MihonApkValidationException("DEX 字段偏移越界。")
        }
        return (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
    }

    private fun InputStream.readLimited(limit: Long, label: String): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) {
                throw MihonApkValidationException("$label 超过大小限制。")
            }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun drain(input: InputStream, onBytes: (Int) -> Unit): Long {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return total
            total += count
            onBytes(count)
        }
    }

    private fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            digest.update(buffer, 0, count)
        }
        return digest.digest().toHex()
    }
}

internal fun ByteArray.toHex(): String =
    joinToString("") { byte -> "%02x".format(Locale.ROOT, byte.toInt() and 0xFF) }
