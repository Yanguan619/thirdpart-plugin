package com.dsh.vbz.plugin.mihon

import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

class PluginRepositoryClient(
    private val callFactory: Call.Factory = defaultCallFactory()
) {
    fun fetch(rawUrl: String): VerifiedPluginRepository {
        val indexUrl = PluginRepositoryUrls.requireHttps(rawUrl)
        if (PluginRepositoryUrls.isJsonlIndex(indexUrl)) {
            return fetchJsonl(indexUrl)
        }
        val bytes = executeBytes(
            startUrl = indexUrl,
            maxBytes = PluginRepositoryCodec.MAX_INDEX_BYTES,
            accept = "application/json, application/octet-stream"
        )
        return PluginRepositoryCodec.decode(indexUrl, bytes)
    }

    private fun fetchJsonl(indexUrl: HttpUrl): VerifiedPluginRepository {
        val indexBytes = executeBytes(
            startUrl = indexUrl,
            maxBytes = PluginRepositoryCodec.MAX_INDEX_BYTES,
            accept = "application/x-ndjson, application/json, application/octet-stream"
        )
        val signatureBytes = executeBytes(
            startUrl = PluginRepositoryUrls.signatureUrl(indexUrl),
            maxBytes = PluginRepositoryCodec.MAX_SIGNATURE_BYTES,
            accept = "application/json, application/octet-stream"
        )
        return PluginRepositoryCodec.decodeJsonl(indexUrl, indexBytes, signatureBytes)
    }

    fun download(plugin: VerifiedRepositoryPlugin, target: File) {
        val parent = target.parentFile
        if (parent == null || !parent.isDirectory && !parent.mkdirs()) {
            throw MihonApkValidationException("无法创建插件下载目录。")
        }
        try {
            executeFile(
                startUrl = plugin.apkUrl,
                target = target,
                maxBytes = CopyMangaApkInspector.MAX_APK_BYTES,
                accept = "application/vnd.android.package-archive, application/octet-stream"
            )
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    private fun executeBytes(
        startUrl: HttpUrl,
        maxBytes: Long,
        accept: String
    ): ByteArray {
        val response = execute(startUrl, accept)
        response.use {
            val body = it.body
                ?: throw MihonApkValidationException("仓库服务器返回了空响应。")
            if (body.contentLength() > maxBytes) {
                throw MihonApkValidationException("仓库响应超过大小限制。")
            }
            return body.byteStream().use { input ->
                input.readLimited(maxBytes, "仓库响应")
            }
        }
    }

    private fun executeFile(
        startUrl: HttpUrl,
        target: File,
        maxBytes: Long,
        accept: String
    ) {
        val response = execute(startUrl, accept)
        response.use {
            val body = it.body
                ?: throw MihonApkValidationException("仓库服务器返回了空响应。")
            if (body.contentLength() > maxBytes) {
                throw MihonApkValidationException("插件 APK 超过大小限制。")
            }
            body.byteStream().use { input ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > maxBytes) {
                            throw MihonApkValidationException("插件 APK 超过大小限制。")
                        }
                        output.write(buffer, 0, count)
                    }
                    if (total <= 0L) {
                        throw MihonApkValidationException("插件 APK 为空。")
                    }
                    output.fd.sync()
                }
            }
        }
    }

    private fun execute(startUrl: HttpUrl, accept: String) =
        try {
            executeFollowingRedirects(startUrl, accept)
        } catch (e: MihonApkValidationException) {
            throw e
        } catch (e: Exception) {
            throw MihonApkValidationException(
                "仓库请求失败：${e.message ?: e.javaClass.simpleName}"
            )
        }

    private fun executeFollowingRedirects(
        startUrl: HttpUrl,
        accept: String
    ): okhttp3.Response {
        var current = startUrl
        repeat(MAX_REDIRECTS + 1) { redirectIndex ->
            val request = Request.Builder()
                .url(current)
                .header("Accept", accept)
                .header("Cache-Control", "no-store")
                .get()
                .build()
            val response = callFactory.newCall(request).execute()
            if (!response.isRedirect) {
                if (!response.isSuccessful) {
                    response.close()
                    throw MihonApkValidationException(
                        "仓库服务器返回 HTTP ${response.code}。"
                    )
                }
                return response
            }
            val location = response.header("Location")
            response.close()
            if (redirectIndex == MAX_REDIRECTS || location.isNullOrBlank()) {
                throw MihonApkValidationException("仓库重定向次数过多或缺少目标地址。")
            }
            current = PluginRepositoryUrls.resolveSameOriginRedirect(
                origin = startUrl,
                current = current,
                location = location
            )
        }
        throw MihonApkValidationException("仓库重定向次数过多。")
    }

    private fun InputStream.readLimited(maxBytes: Long, label: String): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0L
        while (true) {
            val count = read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) {
                throw MihonApkValidationException("$label 超过大小限制。")
            }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    companion object {
        private const val MAX_REDIRECTS = 3

        private fun defaultCallFactory(): Call.Factory =
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .build()
    }
}
