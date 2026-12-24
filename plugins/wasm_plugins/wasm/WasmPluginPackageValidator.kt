package com.dsh.vbz.plugin.wasm

import org.apache.commons.compress.archivers.zip.ZipFile
import java.io.File
import java.security.MessageDigest

/**
 * ZIP 书源插件的安装前校验：归档安全约束 → manifest 校验 → entry 哈希校验。
 * 只读检查，不写磁盘、不加载/执行任何插件代码。
 */
object WasmPluginPackageValidator {
    const val MAX_ZIP_BYTES = 8L * 1024 * 1024
    const val MAX_UNCOMPRESSED_BYTES = 24L * 1024 * 1024
    const val MAX_ENTRIES = 16
    const val MAX_RATIO = 20L
    const val MAX_ENTRY_BYTES = 16L * 1024 * 1024
    private const val MAX_MANIFEST_BYTES = 64 * 1024

    fun inspect(file: File): WasmPluginInspectResult {
        if (!file.isFile) {
            return fail(WasmPluginError.IO_ERROR, "找不到插件包。")
        }
        if (file.length() > MAX_ZIP_BYTES) {
            return fail(WasmPluginError.ZIP_TOO_LARGE, "插件包超过 8 MiB 限制。")
        }
        return try {
            ZipFile.builder().setFile(file).get().use { zip ->
                val entries = zip.entries.asSequence().toList()
                if (entries.size > MAX_ENTRIES) {
                    return fail(
                        WasmPluginError.TOO_MANY_ENTRIES,
                        "插件包条目数超过 $MAX_ENTRIES 个限制。"
                    )
                }
                var totalUncompressed = 0L
                val seen = HashSet<String>()
                for (entry in entries) {
                    val name = entry.name
                    if (!WasmPluginManifestParser.isSafeRelativePath(name.trimEnd('/'))) {
                        return fail(WasmPluginError.UNSAFE_PATH, "插件包包含非法路径：$name")
                    }
                    if (entry.isUnixSymlink) {
                        return fail(WasmPluginError.SYMLINK, "插件包不允许符号链接：$name")
                    }
                    if (!seen.add(name)) {
                        return fail(WasmPluginError.UNSAFE_PATH, "插件包包含重复路径：$name")
                    }
                    if (entry.isDirectory) continue
                    val size = entry.size
                    if (size < 0) {
                        return fail(WasmPluginError.IO_ERROR, "无法读取条目大小：$name")
                    }
                    totalUncompressed += size
                    if (totalUncompressed > MAX_UNCOMPRESSED_BYTES) {
                        return fail(
                            WasmPluginError.UNCOMPRESSED_TOO_LARGE,
                            "插件包解压后超过 24 MiB 限制。"
                        )
                    }
                    val compressed = entry.compressedSize
                    if (size > 0 && compressed <= 0) {
                        return fail(
                            WasmPluginError.COMPRESSION_RATIO_TOO_HIGH,
                            "条目压缩比异常：$name"
                        )
                    }
                    if (compressed > 0 && size / compressed > MAX_RATIO) {
                        return fail(
                            WasmPluginError.COMPRESSION_RATIO_TOO_HIGH,
                            "条目压缩比超过 20:1：$name"
                        )
                    }
                    if (name.endsWith("plugin.wasm") && size > MAX_ENTRY_BYTES) {
                        return fail(WasmPluginError.ENTRY_TOO_LARGE, "plugin.wasm 超过 16 MiB 限制。")
                    }
                }

                val manifestEntry = zip.getEntry("manifest.json")
                    ?: return fail(WasmPluginError.MISSING_MANIFEST, "插件包缺少 manifest.json。")
                if (manifestEntry.size > MAX_MANIFEST_BYTES) {
                    return fail(WasmPluginError.INVALID_MANIFEST, "manifest.json 超过 64 KiB 限制。")
                }
                val manifestBytes = zip.getInputStream(manifestEntry).use { it.readBytes() }
                if (manifestBytes.size > MAX_MANIFEST_BYTES) {
                    return fail(WasmPluginError.INVALID_MANIFEST, "manifest.json 超过 64 KiB 限制。")
                }
                val parsed = WasmPluginManifestParser.parse(manifestBytes)
                if (parsed is WasmPluginInspectResult.Failure) return parsed
                val manifest = (parsed as WasmPluginInspectResult.Success).manifest

                val entryEntry = zip.getEntry(manifest.entry)
                    ?: return fail(WasmPluginError.MISSING_ENTRY, "插件包缺少入口文件：${manifest.entry}")
                if (entryEntry.isDirectory) {
                    return fail(WasmPluginError.MISSING_ENTRY, "入口路径不是文件：${manifest.entry}")
                }
                if (entryEntry.size > MAX_ENTRY_BYTES) {
                    return fail(WasmPluginError.ENTRY_TOO_LARGE, "入口文件超过 16 MiB 限制。")
                }
                val entryBytes = zip.getInputStream(entryEntry).use { it.readBytes() }
                if (entryBytes.size > MAX_ENTRY_BYTES) {
                    return fail(WasmPluginError.ENTRY_TOO_LARGE, "入口文件超过 16 MiB 限制。")
                }
                val actualSha = sha256Hex(entryBytes)
                if (!actualSha.equals(manifest.sha256, ignoreCase = true)) {
                    return fail(WasmPluginError.SHA256_MISMATCH, "入口文件 SHA-256 与 manifest 不一致。")
                }
                val icon = manifest.icon
                if (icon != null) {
                    if (!icon.endsWith(".png") && !icon.endsWith(".webp")) {
                        return fail(WasmPluginError.INVALID_MANIFEST, "icon 只允许 png/webp。")
                    }
                    if (zip.getEntry(icon) == null) {
                        return fail(WasmPluginError.MISSING_ENTRY, "manifest 声明的 icon 不存在：$icon")
                    }
                }
                WasmPluginInspectResult.Success(
                    manifest = manifest,
                    manifestBytes = manifestBytes,
                    entryBytes = entryBytes
                )
            }
        } catch (e: Exception) {
            fail(WasmPluginError.IO_ERROR, "读取插件包失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun fail(error: WasmPluginError, message: String): WasmPluginInspectResult.Failure =
        WasmPluginInspectResult.Failure(error, message)
}
