package com.dsh.vbz.plugin.mihon

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
private data class RepositoryPin(
    val indexUrl: String,
    val keyFingerprint: String,
    val repositoryId: String,
    val repositoryName: String
)

@Serializable
private data class RepositoryPinFile(
    val pins: List<RepositoryPin> = emptyList(),
    val lastIndexUrl: String? = null
)

class PluginRepositoryPinStore(
    private val stateFile: File
) {
    constructor(context: Context) : this(
        File(
            File((context.applicationContext ?: context).filesDir, "mihon_plugins"),
            "repository/pins.json"
        )
    )

    private val json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        encodeDefaults = true
    }

    fun trust(url: VerifiedPluginRepository): RepositoryTrust {
        val state = load()
        val existing = state.pins.firstOrNull { it.indexUrl == url.indexUrl.toString() }
        if (existing == null) return RepositoryTrust.FIRST_USE
        return if (existing.keyFingerprint == url.keyFingerprint) {
            RepositoryTrust.TRUSTED
        } else {
            RepositoryTrust.KEY_CHANGED
        }
    }

    fun confirm(
        repository: VerifiedPluginRepository
    ) {
        val state = load()
        val url = repository.indexUrl.toString()
        val existing = state.pins.firstOrNull { it.indexUrl == url }
        if (existing != null && existing.keyFingerprint != repository.keyFingerprint) {
            throw MihonApkValidationException("仓库签名公钥已变化，已拒绝覆盖原信任记录。")
        }
        val record = RepositoryPin(
            indexUrl = url,
            keyFingerprint = repository.keyFingerprint,
            repositoryId = repository.payload.id,
            repositoryName = repository.payload.name
        )
        val pins = state.pins.filterNot { it.indexUrl == url } + record
        write(state.copy(pins = pins, lastIndexUrl = url))
    }

    fun rememberLastUrl(url: String) {
        val state = load()
        write(state.copy(lastIndexUrl = url))
    }

    fun lastUrl(): String? = load().lastIndexUrl

    private fun load(): RepositoryPinFile {
        if (!stateFile.isFile) return RepositoryPinFile()
        return try {
            json.decodeFromString(stateFile.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            throw MihonApkValidationException("仓库信任记录损坏，已拒绝继续。")
        }
    }

    private fun write(state: RepositoryPinFile) {
        val parent = stateFile.parentFile
            ?: throw MihonApkValidationException("仓库信任记录路径无效。")
        if (!parent.exists() && !parent.mkdirs()) {
            throw MihonApkValidationException("无法创建仓库信任目录。")
        }
        val bytes = json.encodeToString(state).toByteArray(Charsets.UTF_8)
        val temp = File(parent, ".pins.tmp")
        try {
            temp.outputStream().use {
                it.write(bytes)
                it.fd.sync()
            }
            try {
                Files.move(
                    temp.toPath(),
                    stateFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: Exception) {
                Files.move(
                    temp.toPath(),
                    stateFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (_: Exception) {
            temp.delete()
            throw MihonApkValidationException("无法保存仓库信任记录。")
        }
    }
}
