package com.dsh.vbz.plugin.mihon

import android.content.Context
import java.io.File
import java.util.UUID

class PluginRepositoryManager(
    context: Context,
    private val client: PluginRepositoryClient = PluginRepositoryClient(),
    private val pins: PluginRepositoryPinStore = PluginRepositoryPinStore(context),
    private val apkStore: CopyMangaApkStore = CopyMangaApkStore(context)
) {
    private val applicationContext = context.applicationContext ?: context

    fun lastUrl(): String? = pins.lastUrl()

    fun check(rawUrl: String): RepositoryCheck {
        val repository = client.fetch(rawUrl)
        pins.rememberLastUrl(repository.indexUrl.toString())
        return RepositoryCheck(
            repository = repository,
            trust = pins.trust(repository)
        )
    }

    fun confirmTrust(repository: VerifiedPluginRepository) {
        pins.confirm(repository)
        pins.rememberLastUrl(repository.indexUrl.toString())
    }

    fun prepareInstall(
        repository: VerifiedPluginRepository,
        plugin: VerifiedRepositoryPlugin
    ): ImportedCopyMangaApk {
        if (pins.trust(repository) != RepositoryTrust.TRUSTED) {
            throw MihonApkValidationException("请先确认并固定仓库签名公钥。")
        }
        val installedCode = apkStore.active()?.install?.versionCode
        if (installedCode != null && plugin.entry.code <= installedCode) {
            throw MihonApkValidationException("当前已安装相同或更高版本，拒绝降级。")
        }

        val temp = File(
            applicationContext.cacheDir,
            ".plugin-download-${UUID.randomUUID()}.apk"
        )
        try {
            client.download(plugin, temp)
            if (temp.length() != plugin.entry.size) {
                throw MihonApkValidationException("下载的 APK 大小与仓库索引不一致。")
            }
            val staged = temp.inputStream().use { input ->
                apkStore.stage(input, plugin.entry.apk)
            }
            val inspection = CopyMangaApkInspector.inspect(staged.file, plugin.allowed)
            if (inspection.sha256 != plugin.entry.sha256) {
                throw MihonApkValidationException("下载的 APK SHA-256 与仓库索引不一致。")
            }
            if (inspection.signerSha256 != plugin.allowed.signerSha256 ||
                inspection.signerSha256 != plugin.entry.signerSha256
            ) {
                throw MihonApkValidationException("下载的 APK 签名证书不在允许列表内。")
            }
            val metadata = PluginInstallMetadata(
                pluginId = plugin.allowed.pluginId,
                repositoryUrl = repository.indexUrl.toString(),
                repositoryKeyFingerprint = repository.keyFingerprint,
                versionCode = plugin.entry.code,
                versionName = plugin.entry.version,
                sha256 = inspection.sha256,
                signerSha256 = inspection.signerSha256
            )
            return staged.copy(inspection = inspection, install = metadata)
        } catch (e: Exception) {
            apkStore.cancelPending()
            throw e
        } finally {
            temp.delete()
        }
    }
}
