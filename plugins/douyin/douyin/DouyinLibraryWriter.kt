package com.dsh.vbz.plugin.douyin

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.File

class DouyinDeliveryException(message: String) : Exception(message)

data class DouyinDeliveryResult(
    val folderName: String,
    val folderUri: String,
    val writtenFiles: Int,
)

/**
 * 把打包好的 CBZ/ComicInfo 与 VBZ 写入用户通过 SAF 授权的书架目录。
 * 不新增存储权限；目标目录需由用户在界面上手动授权读写。
 */
class DouyinLibraryWriter(private val context: Context) {
    fun deliver(
        treeUri: String,
        nickname: String,
        packaged: DouyinPackagedLibrary,
    ): DouyinDeliveryResult {
        val tree = runCatching { DocumentFile.fromTreeUri(context, Uri.parse(treeUri)) }.getOrNull()
            ?: throw DouyinDeliveryException("invalid shelf folder")
        if (!tree.exists() || !tree.isDirectory) throw DouyinDeliveryException("shelf folder unavailable")
        val folderName = DouyinAccountStore.safeFolderName(nickname)
        val targetDir = tree.findFile(folderName)?.takeIf { it.isDirectory }
            ?: tree.createDirectory(folderName)
            ?: throw DouyinDeliveryException("cannot create shelf directory")
        if (!targetDir.canWrite()) throw DouyinDeliveryException("shelf folder is not writable")

        val sources = ArrayList<File>()
        packaged.libraryDir.listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.let(sources::addAll)
        packaged.vbzDir.listFiles()
            ?.filter { it.isFile && it.extension.equals("vbz", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?.let(sources::addAll)
        if (sources.isEmpty()) throw DouyinDeliveryException("nothing to deliver")

        var written = 0
        for (source in sources) {
            val existing = targetDir.findFile(source.name)
            val doc = if (existing != null && existing.isFile) {
                existing
            } else {
                if (existing != null) existing.delete()
                targetDir.createFile(mimeFor(source.name), source.name)
                    ?: throw DouyinDeliveryException("cannot create file: ${source.name}")
            }
            val output = context.contentResolver.openOutputStream(doc.uri, "wt")
                ?: throw DouyinDeliveryException("cannot open file: ${source.name}")
            output.use { out ->
                source.inputStream().buffered().use { input -> input.copyTo(out) }
            }
            written += 1
        }
        return DouyinDeliveryResult(
            folderName = folderName,
            folderUri = targetDir.uri.toString(),
            writtenFiles = written,
        )
    }

    private fun mimeFor(name: String): String = when {
        name.endsWith(".cbz", ignoreCase = true) -> "application/vnd.comicbook+zip"
        name.endsWith(".vbz", ignoreCase = true) -> "application/zip"
        name.endsWith(".xml", ignoreCase = true) -> "text/xml"
        else -> "application/octet-stream"
    }
}
