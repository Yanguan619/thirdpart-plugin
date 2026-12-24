package com.dsh.vbz.plugin.mihon

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class ImportedCopyMangaApk(
    val file: File,
    val displayName: String,
    val inspection: CopyMangaApkInspection,
    val install: PluginInstallMetadata? = null
)

class CopyMangaApkStore(
    context: Context
) {
    private val applicationContext = context.applicationContext ?: context
    private val pluginRoot = File(applicationContext.filesDir, PLUGIN_DIRECTORY)
    private val activeFile = File(pluginRoot, ACTIVE_FILE_NAME)
    private val pendingFile = File(pluginRoot, PENDING_FILE_NAME)
    private val nameFile = File(pluginRoot, NAME_FILE_NAME)
    private val installFile = File(pluginRoot, INSTALL_FILE_NAME)
    private val json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        encodeDefaults = true
    }

    fun active(): ImportedCopyMangaApk? {
        if (!activeFile.isFile) return null
        ensureInsideRoot(activeFile)
        return try {
            val inspection = CopyMangaApkInspector.inspect(activeFile)
            ImportedCopyMangaApk(
                file = activeFile,
                displayName = readDisplayName(),
                inspection = inspection,
                install = readInstallMetadata()?.takeIf { metadata ->
                    metadata.sha256 == inspection.sha256 &&
                        metadata.signerSha256 == inspection.signerSha256
                }
            )
        } catch (_: Exception) {
            null
        }
    }

    fun stage(uri: Uri): ImportedCopyMangaApk {
        val displayName = queryDisplayName(uri)
        val input = applicationContext.contentResolver.openInputStream(uri)
            ?: throw MihonApkValidationException("无法读取所选 APK。")
        return input.use { source -> stage(source, displayName) }
    }

    fun stage(input: InputStream, displayName: String): ImportedCopyMangaApk {
        ensureRoot()
        val target = pendingFile
        input.use { source ->
            FileOutputStream(target).use { output ->
                copyLimited(source, output, CopyMangaApkInspector.MAX_APK_BYTES)
                output.fd.sync()
            }
        }
        val inspection = CopyMangaApkInspector.inspect(target)
        return ImportedCopyMangaApk(target, displayName, inspection)
    }

    fun confirm(staged: ImportedCopyMangaApk): ImportedCopyMangaApk {
        ensureRoot()
        ensureInsideRoot(staged.file)
        if (staged.file.canonicalPath != pendingFile.canonicalPath) {
            throw MihonApkValidationException("待导入 APK 路径无效。")
        }
        val current = CopyMangaApkInspector.inspect(pendingFile)
        if (current.sha256 != staged.inspection.sha256 ||
            current.signerSha256 != staged.inspection.signerSha256
        ) {
            throw MihonApkValidationException("待导入 APK 在确认前发生变化，请重新选择。")
        }
        val install = staged.install?.also { metadata ->
            validateInstallMetadata(metadata, current)
        }
        try {
            Files.move(
                pendingFile.toPath(),
                activeFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            val backup = File(pluginRoot, ".copymanga.backup")
            if (backup.exists()) backup.delete()
            val hadActive = activeFile.exists()
            if (hadActive && !activeFile.renameTo(backup)) {
                throw MihonApkValidationException("无法备份已导入的 APK。")
            }
            if (!pendingFile.renameTo(activeFile)) {
                if (hadActive) backup.renameTo(activeFile)
                throw MihonApkValidationException("无法保存已导入的 APK。")
            }
            if (hadActive) backup.delete()
        }
        activeFile.setReadOnly()
        nameFile.writeText(staged.displayName, Charsets.UTF_8)
        if (install == null) {
            installFile.delete()
        } else {
            runCatching { writeInstallMetadata(install) }
                .onFailure { installFile.delete() }
        }
        MihonApkRuntime.invalidate()
        return ImportedCopyMangaApk(activeFile, staged.displayName, current, install)
    }

    fun cancelPending() {
        if (pendingFile.exists()) pendingFile.delete()
    }

    fun remove() {
        MihonApkRuntime.invalidate()
        if (pendingFile.exists()) pendingFile.delete()
        if (activeFile.exists()) activeFile.delete()
        if (nameFile.exists()) nameFile.delete()
        if (installFile.exists()) installFile.delete()
    }

    private fun ensureRoot() {
        if (!pluginRoot.exists() && !pluginRoot.mkdirs()) {
            throw MihonApkValidationException("无法创建插件目录。")
        }
        ensureInsideRoot(pluginRoot)
    }

    private fun ensureInsideRoot(file: File) {
        val root = pluginRoot.canonicalFile
        val target = file.canonicalFile
        if (target != root && !target.path.startsWith(root.path + File.separator)) {
            throw MihonApkValidationException("插件文件路径越界。")
        }
    }

    private fun queryDisplayName(uri: Uri): String {
        val queried = runCatching {
            applicationContext.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (index >= 0) cursor.getString(index) else null
                } else {
                    null
                }
            }
        }.getOrNull()
        return queried
            ?.substringAfterLast('/')
            ?.substringAfterLast('\\')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(160)
            ?: "copy-manga-plugin.apk"
    }

    private fun readDisplayName(): String =
        nameFile.takeIf(File::isFile)
            ?.readText(Charsets.UTF_8)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.take(160)
            ?: "copy-manga-plugin.apk"

    private fun validateInstallMetadata(
        metadata: PluginInstallMetadata,
        inspection: CopyMangaApkInspection
    ) {
        if (metadata.sha256 != inspection.sha256 ||
            metadata.signerSha256 != inspection.signerSha256
        ) {
            throw MihonApkValidationException("仓库安装记录与暂存 APK 不一致。")
        }
        val allowed = PluginRepositoryAllowlist.find(metadata.pluginId)
            ?: throw MihonApkValidationException("仓库插件不在允许列表内。")
        if (metadata.signerSha256 != allowed.signerSha256) {
            throw MihonApkValidationException("仓库插件签名证书不在允许列表内。")
        }
        PluginRepositoryUrls.requireHttps(metadata.repositoryUrl)
        if (metadata.versionCode !in 1..Int.MAX_VALUE.toLong()) {
            throw MihonApkValidationException("仓库插件 versionCode 无效。")
        }
    }

    private fun readInstallMetadata(): PluginInstallMetadata? {
        if (!installFile.isFile) return null
        return runCatching {
            json.decodeFromString<PluginInstallMetadata>(
                installFile.readText(Charsets.UTF_8)
            )
        }.getOrNull()
    }

    private fun writeInstallMetadata(metadata: PluginInstallMetadata) {
        val temp = File(pluginRoot, ".install.tmp")
        temp.outputStream().use {
            it.write(json.encodeToString(metadata).toByteArray(Charsets.UTF_8))
            it.fd.sync()
        }
        try {
            Files.move(
                temp.toPath(),
                installFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Exception) {
            Files.move(
                temp.toPath(),
                installFile.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
    }

    private fun copyLimited(
        input: InputStream,
        output: FileOutputStream,
        maxBytes: Long
    ) {
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) {
                throw MihonApkValidationException("APK 超过 20 MiB 限制。")
            }
            output.write(buffer, 0, count)
        }
        if (total <= 0L) {
            throw MihonApkValidationException("所选 APK 为空。")
        }
    }

    private companion object {
        const val PLUGIN_DIRECTORY = "mihon_plugins/copymanga"
        const val ACTIVE_FILE_NAME = "copymanga.apk"
        const val PENDING_FILE_NAME = ".copymanga.pending"
        const val NAME_FILE_NAME = "source-name.txt"
        const val INSTALL_FILE_NAME = "install.json"
    }
}
