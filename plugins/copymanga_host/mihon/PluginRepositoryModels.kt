package com.dsh.vbz.plugin.mihon

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl

data class AllowedMihonPlugin(
    val pluginId: String,
    val packageName: String,
    val className: String,
    val extensionId: Long,
    val signerSha256: String
) {
    val classDescriptor: String
        get() = "L${className.replace('.', '/')};"
}

object PluginRepositoryAllowlist {
    val plugins: List<AllowedMihonPlugin> = listOf(
        AllowedMihonPlugin(
            pluginId = "copymanga",
            packageName = "eu.kanade.tachiyomi.extension.zh.copymanga",
            className = "eu.kanade.tachiyomi.extension.zh.copymanga.CopyManga",
            extensionId = 6696312508930833206L,
            signerSha256 =
                "896d1ca35175c42baf61b1a157e4354df9568beed4ccc82a03762d1167005e79"
        )
    )

    fun find(pluginId: String): AllowedMihonPlugin? =
        plugins.firstOrNull { it.pluginId == pluginId }
}

@Serializable
data class SignedPluginRepositoryEnvelope(
    val schema: Int,
    val keyId: String,
    val publicKey: String,
    val payload: String,
    val signature: String
)

/**
 * 同源 `index.jsonl.sig` 信封；签名覆盖 `index.jsonl` 的原始字节。
 * 仓库 ID/名称以本信封为准，不再放在 JSONL 行内。
 */
@Serializable
data class SignedPluginRepositoryIndexEnvelope(
    val schema: Int,
    val id: String,
    val name: String,
    val keyId: String,
    val publicKey: String,
    val signature: String
)

/** 自研/内置插件的只读目录条目；没有可下载 APK，不进入 [VerifiedPluginRepository.plugins]。 */
@Serializable
data class BuiltinPluginCatalogEntry(
    val id: String,
    val name: String,
    val description: String,
    val category: String? = null,
    val mediaKinds: List<String> = emptyList(),
    val capabilities: List<String> = emptyList()
)

@Serializable
data class PluginRepositoryPayload(
    val schema: Int,
    val id: String,
    val name: String,
    val plugins: List<PluginRepositoryEntry>
)

@Serializable
data class PluginRepositoryEntry(
    val id: String,
    val name: String,
    @SerialName("package")
    val packageName: String,
    val className: String,
    val extensionId: Long,
    val sourceName: String,
    val lang: String,
    val code: Long,
    val version: String,
    val apk: String,
    val sha256: String,
    val size: Long,
    val signerSha256: String
)

data class VerifiedPluginRepository(
    val indexUrl: HttpUrl,
    val keyFingerprint: String,
    val payload: PluginRepositoryPayload,
    val plugins: List<VerifiedRepositoryPlugin>,
    /** `index.jsonl` 中 `kind="builtin"` 的只读目录；不参与 APK 下载。 */
    val builtinPlugins: List<BuiltinPluginCatalogEntry> = emptyList()
)

data class VerifiedRepositoryPlugin(
    val entry: PluginRepositoryEntry,
    val apkUrl: HttpUrl,
    val allowed: AllowedMihonPlugin
)

enum class RepositoryTrust {
    TRUSTED,
    FIRST_USE,
    KEY_CHANGED
}

data class RepositoryCheck(
    val repository: VerifiedPluginRepository,
    val trust: RepositoryTrust
)

@Serializable
data class PluginInstallMetadata(
    val pluginId: String,
    val repositoryUrl: String,
    val repositoryKeyFingerprint: String,
    val versionCode: Long,
    val versionName: String,
    val sha256: String,
    val signerSha256: String
)
