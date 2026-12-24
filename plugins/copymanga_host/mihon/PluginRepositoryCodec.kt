package com.dsh.vbz.plugin.mihon

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale

object PluginRepositoryUrls {
    fun requireHttps(raw: String): HttpUrl {
        val value = raw.trim()
        if (value.isEmpty() || value.length > MAX_URL_LENGTH) {
            throw MihonApkValidationException("仓库索引地址为空或过长。")
        }
        val url = value.toHttpUrlOrNull()
            ?: throw MihonApkValidationException("仓库索引地址格式无效。")
        if (!url.isHttps) {
            throw MihonApkValidationException("仓库索引只允许 HTTPS。")
        }
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) {
            throw MihonApkValidationException("仓库索引地址不能包含用户名或密码。")
        }
        if (url.fragment != null) {
            throw MihonApkValidationException("仓库索引地址不能包含片段。")
        }
        return url
    }

    fun sameOrigin(first: HttpUrl, second: HttpUrl): Boolean =
        first.scheme == second.scheme &&
            first.host == second.host &&
            first.port == second.port

    fun isJsonlIndex(indexUrl: HttpUrl): Boolean =
        indexUrl.encodedPath.endsWith(".jsonl")

    /** 同源同目录的 `index.jsonl.sig` 地址；仅对 `.jsonl` 索引起作用。 */
    fun signatureUrl(indexUrl: HttpUrl): HttpUrl {
        if (!indexUrl.isHttps) {
            throw MihonApkValidationException("仓库索引只允许 HTTPS。")
        }
        if (!isJsonlIndex(indexUrl)) {
            throw MihonApkValidationException("仓库索引不是 .jsonl 文件。")
        }
        return indexUrl.newBuilder()
            .encodedPath(indexUrl.encodedPath + ".sig")
            .build()
    }

    internal fun resolveSameOriginRedirect(
        origin: HttpUrl,
        current: HttpUrl,
        location: String
    ): HttpUrl {
        val next = current.resolve(location)
            ?: throw MihonApkValidationException("仓库重定向地址无效。")
        if (!next.isHttps || !sameOrigin(origin, next)) {
            throw MihonApkValidationException("仓库重定向必须保持 HTTPS 且同源。")
        }
        return next
    }

    internal fun resolveApk(indexUrl: HttpUrl, apkName: String): HttpUrl {
        val resolved = indexUrl.resolve(apkName)
            ?: throw MihonApkValidationException("插件 APK 地址无效。")
        if (!resolved.isHttps || !sameOrigin(indexUrl, resolved)) {
            throw MihonApkValidationException("插件 APK 必须与仓库索引同源并使用 HTTPS。")
        }
        val basePath = indexUrl.encodedPath.substringBeforeLast('/', missingDelimiterValue = "")
            .plus("/")
        if (!resolved.encodedPath.startsWith(basePath)) {
            throw MihonApkValidationException("插件 APK 路径越出仓库目录。")
        }
        return resolved
    }

    private const val MAX_URL_LENGTH = 2_048
}

object PluginRepositoryCodec {
    const val MAX_INDEX_BYTES = 512L * 1024
    const val MAX_PAYLOAD_BYTES = 256L * 1024
    const val MAX_SIGNATURE_BYTES = 16L * 1024

    private const val MAX_PLUGIN_COUNT = 64
    private const val MAX_PUBLIC_KEY_BYTES = 512
    private const val MAX_SIGNATURE_FIELD_BYTES = 256
    private val SHA256 = Regex("[0-9a-f]{64}")
    private val APK_NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,159}")

    private val json = Json {
        ignoreUnknownKeys = false
        isLenient = false
        encodeDefaults = true
    }

    private val jsonlJson = Json {
        ignoreUnknownKeys = true
        isLenient = false
        encodeDefaults = true
    }

    fun decode(indexUrl: HttpUrl, bytes: ByteArray): VerifiedPluginRepository {
        if (bytes.isEmpty() || bytes.size > MAX_INDEX_BYTES) {
            throw MihonApkValidationException("仓库索引为空或超过 512 KiB 限制。")
        }
        val envelope = try {
            json.decodeFromString<SignedPluginRepositoryEnvelope>(
                bytes.toString(Charsets.UTF_8)
            )
        } catch (_: Exception) {
            throw MihonApkValidationException("仓库索引不是有效的签名清单。")
        }
        if (envelope.schema != 1) {
            throw MihonApkValidationException("不支持该仓库索引版本。")
        }

        val publicKeyBytes = decodeBase64(
            envelope.publicKey,
            "仓库签名公钥",
            MAX_PUBLIC_KEY_BYTES
        )
        val signatureBytes = decodeBase64(
            envelope.signature,
            "仓库签名",
            MAX_SIGNATURE_FIELD_BYTES
        )
        val payloadBytes = decodeBase64(
            envelope.payload,
            "仓库索引内容",
            MAX_PAYLOAD_BYTES.toInt()
        )
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest(publicKeyBytes)
            .toHex()
        if (!envelope.keyId.equals(fingerprint, ignoreCase = true)) {
            throw MihonApkValidationException("仓库签名公钥指纹不匹配。")
        }

        verifySignature(publicKeyBytes, payloadBytes, signatureBytes)
        val payload = try {
            json.decodeFromString<PluginRepositoryPayload>(
                payloadBytes.toString(Charsets.UTF_8)
            )
        } catch (_: Exception) {
            throw MihonApkValidationException("仓库索引内容格式无效。")
        }
        if (payload.schema != 1) {
            throw MihonApkValidationException("不支持该仓库清单版本。")
        }
        requireText(payload.id, "仓库 ID")
        requireText(payload.name, "仓库名称")
        if (payload.plugins.size > MAX_PLUGIN_COUNT) {
            throw MihonApkValidationException("仓库插件数量超过限制。")
        }

        val ids = HashSet<String>()
        val verified = ArrayList<VerifiedRepositoryPlugin>()
        for (entry in payload.plugins) {
            requireText(entry.id, "插件 ID")
            if (!ids.add(entry.id)) {
                throw MihonApkValidationException("仓库包含重复插件：${entry.id}")
            }
            val allowed = PluginRepositoryAllowlist.find(entry.id) ?: continue
            verified += verifyAllowedPlugin(indexUrl, entry, allowed)
        }
        return VerifiedPluginRepository(
            indexUrl = indexUrl,
            keyFingerprint = fingerprint,
            payload = payload,
            plugins = verified
        )
    }

    /**
     * 校验同源 `index.jsonl.sig` 信封（对 `index.jsonl` 原始字节的 P-256 签名），
     * 再解析纯 JSONL 索引。任何错误都会整体失败，不返回部分条目。
     */
    fun decodeJsonl(
        indexUrl: HttpUrl,
        indexBytes: ByteArray,
        signatureBytes: ByteArray
    ): VerifiedPluginRepository {
        if (indexBytes.isEmpty() || indexBytes.size > MAX_INDEX_BYTES) {
            throw MihonApkValidationException("仓库索引为空或超过 512 KiB 限制。")
        }
        if (signatureBytes.isEmpty() || signatureBytes.size > MAX_SIGNATURE_BYTES) {
            throw MihonApkValidationException("仓库签名文件为空或超过 16 KiB 限制。")
        }
        val envelope = try {
            json.decodeFromString<SignedPluginRepositoryIndexEnvelope>(
                signatureBytes.toString(Charsets.UTF_8)
            )
        } catch (_: Exception) {
            throw MihonApkValidationException("仓库索引签名不是有效的签名信封。")
        }
        if (envelope.schema != 1) {
            throw MihonApkValidationException("不支持该仓库签名信封版本。")
        }
        requireText(envelope.id, "仓库 ID")
        requireText(envelope.name, "仓库名称")

        val publicKeyBytes = decodeBase64(
            envelope.publicKey,
            "仓库签名公钥",
            MAX_PUBLIC_KEY_BYTES
        )
        val signatureBytesValue = decodeBase64(
            envelope.signature,
            "仓库签名",
            MAX_SIGNATURE_FIELD_BYTES
        )
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest(publicKeyBytes)
            .toHex()
        if (!envelope.keyId.equals(fingerprint, ignoreCase = true)) {
            throw MihonApkValidationException("仓库签名公钥指纹不匹配。")
        }
        verifySignature(publicKeyBytes, indexBytes, signatureBytesValue)

        val parsed = parseJsonlIndex(indexBytes)
        val verified = ArrayList<VerifiedRepositoryPlugin>()
        for (entry in parsed.mihonEntries) {
            val allowed = PluginRepositoryAllowlist.find(entry.id) ?: continue
            verified += verifyAllowedPlugin(indexUrl, entry, allowed)
        }
        return VerifiedPluginRepository(
            indexUrl = indexUrl,
            keyFingerprint = fingerprint,
            payload = PluginRepositoryPayload(
                schema = 1,
                id = envelope.id,
                name = envelope.name,
                plugins = parsed.mihonEntries
            ),
            plugins = verified,
            builtinPlugins = parsed.builtinEntries
        )
    }

    fun decode(
        indexUrl: HttpUrl,
        indexBytes: ByteArray,
        signatureBytes: ByteArray
    ): VerifiedPluginRepository = decodeJsonl(indexUrl, indexBytes, signatureBytes)

    fun encodeSigned(
        payload: PluginRepositoryPayload,
        publicKey: ByteArray,
        signer: (ByteArray) -> ByteArray
    ): ByteArray {
        val payloadBytes = json.encodeToString(
            PluginRepositoryPayload.serializer(),
            payload
        ).toByteArray(Charsets.UTF_8)
        val fingerprint = MessageDigest.getInstance("SHA-256")
            .digest(publicKey)
            .toHex()
        val envelope = SignedPluginRepositoryEnvelope(
            schema = 1,
            keyId = fingerprint,
            publicKey = Base64.getEncoder().encodeToString(publicKey),
            payload = Base64.getEncoder().encodeToString(payloadBytes),
            signature = Base64.getEncoder().encodeToString(signer(payloadBytes))
        )
        return json.encodeToString(
            SignedPluginRepositoryEnvelope.serializer(),
            envelope
        ).toByteArray(Charsets.UTF_8)
    }

    private fun verifyAllowedPlugin(
        indexUrl: HttpUrl,
        entry: PluginRepositoryEntry,
        allowed: AllowedMihonPlugin
    ): VerifiedRepositoryPlugin {
        if (entry.packageName != allowed.packageName ||
            entry.className != allowed.className ||
            entry.extensionId != allowed.extensionId
        ) {
            throw MihonApkValidationException("插件 ${entry.id} 不在当前兼容允许列表内。")
        }
        requireText(entry.name, "插件名称")
        requireText(entry.sourceName, "来源名称")
        requireText(entry.version, "插件版本")
        if (entry.lang != "zh") {
            throw MihonApkValidationException("插件 ${entry.id} 的语言不在允许列表内。")
        }
        if (entry.code !in 1..Int.MAX_VALUE.toLong()) {
            throw MihonApkValidationException("插件 ${entry.id} 的 versionCode 无效。")
        }
        if (entry.size !in 1..CopyMangaApkInspector.MAX_APK_BYTES) {
            throw MihonApkValidationException("插件 ${entry.id} 的 APK 大小超出限制。")
        }
        val sha256 = entry.sha256.lowercase(Locale.ROOT)
        if (!SHA256.matches(sha256)) {
            throw MihonApkValidationException("插件 ${entry.id} 的 APK SHA-256 无效。")
        }
        if (!entry.signerSha256.equals(allowed.signerSha256, ignoreCase = true)) {
            throw MihonApkValidationException("插件 ${entry.id} 的签名证书不在允许列表内。")
        }
        if (!APK_NAME.matches(entry.apk)) {
            throw MihonApkValidationException("插件 ${entry.id} 的 APK 文件名无效。")
        }
        return VerifiedRepositoryPlugin(
            entry = entry.copy(
                sha256 = sha256,
                signerSha256 = allowed.signerSha256
            ),
            apkUrl = PluginRepositoryUrls.resolveApk(indexUrl, entry.apk),
            allowed = allowed
        )
    }

    private fun verifySignature(
        publicKeyBytes: ByteArray,
        payloadBytes: ByteArray,
        signatureBytes: ByteArray
    ) {
        try {
            val key = KeyFactory.getInstance("EC")
                .generatePublic(X509EncodedKeySpec(publicKeyBytes))
            if (key !is ECPublicKey || key.params.order.bitLength() != 256) {
                throw MihonApkValidationException("仓库签名公钥必须使用 P-256 曲线。")
            }
            val verifier = Signature.getInstance("SHA256withECDSA")
            verifier.initVerify(key)
            verifier.update(payloadBytes)
            if (!verifier.verify(signatureBytes)) {
                throw MihonApkValidationException("仓库索引签名校验失败。")
            }
        } catch (e: MihonApkValidationException) {
            throw e
        } catch (_: Exception) {
            throw MihonApkValidationException("仓库签名公钥或签名格式无效。")
        }
    }

    private fun decodeBase64(
        value: String,
        label: String,
        maxBytes: Int
    ): ByteArray {
        if (value.isEmpty() || value.length > maxBytes * 2) {
            throw MihonApkValidationException("$label 为空或超过大小限制。")
        }
        val decoded = try {
            Base64.getDecoder().decode(value)
        } catch (_: IllegalArgumentException) {
            throw MihonApkValidationException("$label 不是有效的 Base64。")
        }
        if (decoded.isEmpty() || decoded.size > maxBytes) {
            throw MihonApkValidationException("$label 为空或超过大小限制。")
        }
        return decoded
    }

    private fun parseJsonlIndex(indexBytes: ByteArray): ParsedJsonlIndex {
        val ids = HashSet<String>()
        val mihonEntries = ArrayList<PluginRepositoryEntry>()
        val builtinEntries = ArrayList<BuiltinPluginCatalogEntry>()
        var lineNumber = 0
        for (line in indexBytes.toString(Charsets.UTF_8).lineSequence()) {
            lineNumber += 1
            if (line.isBlank()) continue
            if (mihonEntries.size + builtinEntries.size >= MAX_PLUGIN_COUNT) {
                throw MihonApkValidationException("仓库条目数量超过限制。")
            }
            val element = try {
                jsonlJson.parseToJsonElement(line)
            } catch (_: Exception) {
                throw MihonApkValidationException("仓库索引第 $lineNumber 行不是有效 JSON。")
            }
            val obj = element as? JsonObject
                ?: throw MihonApkValidationException("仓库索引第 $lineNumber 行必须是 JSON 对象。")
            val kindElement = obj["kind"] as? JsonPrimitive
            if (kindElement == null || !kindElement.isString) {
                throw MihonApkValidationException("仓库索引第 $lineNumber 行缺少有效的 kind。")
            }
            when (kindElement.content) {
                "mihon_apk" -> {
                    val raw = try {
                        jsonlJson.decodeFromString(
                            JsonlMihonPluginEntry.serializer(),
                            obj.toString()
                        )
                    } catch (_: Exception) {
                        throw MihonApkValidationException(
                            "仓库索引第 $lineNumber 行 mihon_apk 字段无效。"
                        )
                    }
                    requireText(raw.id, "插件 ID")
                    if (!ids.add(raw.id)) {
                        throw MihonApkValidationException("仓库包含重复插件：${raw.id}")
                    }
                    mihonEntries += PluginRepositoryEntry(
                        id = raw.id,
                        name = raw.name,
                        packageName = raw.packageName,
                        className = raw.className,
                        extensionId = raw.extensionId,
                        sourceName = raw.sourceName,
                        lang = raw.lang,
                        code = raw.code,
                        version = raw.version,
                        apk = raw.apk,
                        sha256 = raw.sha256,
                        size = raw.size,
                        signerSha256 = raw.signerSha256
                    )
                }

                "builtin" -> {
                    val raw = try {
                        jsonlJson.decodeFromString(
                            JsonlBuiltinPluginEntry.serializer(),
                            obj.toString()
                        )
                    } catch (_: Exception) {
                        throw MihonApkValidationException(
                            "仓库索引第 $lineNumber 行 builtin 字段无效。"
                        )
                    }
                    requireText(raw.id, "内置插件 ID")
                    requireText(raw.name, "内置插件名称")
                    if (!ids.add(raw.id)) {
                        throw MihonApkValidationException("仓库包含重复条目：${raw.id}")
                    }
                    builtinEntries += BuiltinPluginCatalogEntry(
                        id = raw.id,
                        name = raw.name,
                        description = raw.description,
                        category = raw.category,
                        mediaKinds = raw.mediaKinds,
                        capabilities = raw.capabilities
                    )
                }

                else -> throw MihonApkValidationException(
                    "仓库索引第 $lineNumber 行 kind 无效。"
                )
            }
        }
        if (mihonEntries.isEmpty() && builtinEntries.isEmpty()) {
            throw MihonApkValidationException("仓库索引为空。")
        }
        return ParsedJsonlIndex(mihonEntries, builtinEntries)
    }

    private fun requireText(value: String, label: String) {
        if (value.isBlank() || value.length > 160) {
            throw MihonApkValidationException("$label 为空或过长。")
        }
    }
}

private data class ParsedJsonlIndex(
    val mihonEntries: List<PluginRepositoryEntry>,
    val builtinEntries: List<BuiltinPluginCatalogEntry>
)

@Serializable
private data class JsonlMihonPluginEntry(
    val kind: String,
    val id: String,
    val name: String,
    @SerialName("pkg")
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

@Serializable
private data class JsonlBuiltinPluginEntry(
    val kind: String,
    val id: String,
    val name: String,
    val description: String,
    val category: String? = null,
    val mediaKinds: List<String> = emptyList(),
    val capabilities: List<String> = emptyList()
)
