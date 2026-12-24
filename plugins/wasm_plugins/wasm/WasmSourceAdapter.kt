package com.dsh.vbz.plugin.wasm

import com.dsh.vbz.source.api.BrowseSource
import com.dsh.vbz.source.api.ChapterRef
import com.dsh.vbz.source.api.ChapterSource
import com.dsh.vbz.source.api.ChapterSummary
import com.dsh.vbz.source.api.DetailSource
import com.dsh.vbz.source.api.MediaKind
import com.dsh.vbz.source.api.SearchSource
import com.dsh.vbz.source.api.SourceCapability
import com.dsh.vbz.source.api.SourceCursor
import com.dsh.vbz.source.api.SourceErrorKind
import com.dsh.vbz.source.api.SourceException
import com.dsh.vbz.source.api.SourceMetadata
import com.dsh.vbz.source.api.SourcePage
import com.dsh.vbz.source.api.SourceRef
import com.dsh.vbz.source.api.SourceTextContent
import com.dsh.vbz.source.api.SourceTimeoutException
import com.dsh.vbz.source.api.TextContentSource
import com.dsh.vbz.source.api.WorkDetail
import com.dsh.vbz.source.api.WorkRef
import com.dsh.vbz.source.api.WorkSummary
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonElement
import java.net.URI
import java.util.Locale

internal val sharedWasmSourceHttpFetcher: WasmHttpFetcher by lazy { OkHttpWasmHttpFetcher() }

internal fun invokeWasmSourcePlugin(
    pluginId: String,
    op: String,
    requestJson: String
): WasmInvokeResult = WasmPlugins.invoke(
    id = pluginId,
    op = op,
    requestJson = requestJson,
    httpFetcher = sharedWasmSourceHttpFetcher
)

/**
 * 把用户主动导入并启用的第三方 WASM ZIP 插件适配为应用统一来源契约。
 *
 * - 仅按 manifest 声明的 capabilities 暴露能力；未声明的 op 在调用插件前保守拒绝；
 * - 所有网络只经 [WasmPlugins.invoke] + [OkHttpWasmHttpFetcher]（无 Cookie/无缓存/
 *   不跟随重定向），域名白名单由运行时按 manifest `httpHosts` 校验；
 * - 不提供 `signed_http_request` 私有签名能力；
 * - metadata/note 明确标注第三方 WASM 插件，不与官方来源混淆；
 * - 非文本媒体（comic/audio/drama/motion_comic）只声明检索/详情/目录，不接原生图片/播放，
 *   避免伪造未实现能力；锁章、付费、验证码按现有边界保守拦截。
 */
class WasmSourceAdapter(
    val installed: InstalledWasmPlugin,
    private val invokePlugin: (
        pluginId: String,
        op: String,
        requestJson: String
    ) -> WasmInvokeResult = ::invokeWasmSourcePlugin
) : SearchSource, DetailSource, ChapterSource, TextContentSource, BrowseSource {
    private val manifest = installed.manifest
    private val mediaKinds = WasmSourceProtocol.mediaKindsFor(manifest.capabilities)
    private val defaultMediaKind = WasmSourceProtocol.defaultMediaKind(mediaKinds)
    private val supportsTextContent =
        "content" in manifest.capabilities && MediaKind.TEXT in mediaKinds

    override val metadata: SourceMetadata = SourceMetadata(
        id = WasmSources.sourceId(manifest.id),
        name = "${manifest.name}（${WasmSourceProtocol.THIRD_PARTY_LABEL}）",
        capabilities = buildSet {
            if ("search" in manifest.capabilities) add(SourceCapability.SEARCH)
            if ("detail" in manifest.capabilities) add(SourceCapability.DETAIL)
            if ("chapters" in manifest.capabilities) add(SourceCapability.CHAPTERS)
            if (supportsTextContent) add(SourceCapability.TEXT_CONTENT)
            if ("discover" in manifest.capabilities || "home" in manifest.capabilities) {
                add(SourceCapability.BROWSE)
            }
        },
        mediaKinds = mediaKinds
    )

    override val ref: SourceRef = SourceRef(metadata.id)

    override suspend fun search(
        query: String,
        cursor: SourceCursor?
    ): SourcePage<WorkSummary> {
        ensureCapability("search", SourceCapability.SEARCH, "搜索")
        val keyword = query.trim()
        if (keyword.isEmpty()) return SourcePage(emptyList())
        val data = invoke(
            op = "search",
            requestJson = WasmSourceProtocol.searchRequest(keyword, cursor?.value),
            label = "搜索"
        )
        return WasmSourceProtocol.parseSearch(
            data = data,
            sourceId = metadata.id,
            defaultMediaKind = defaultMediaKind,
            label = "搜索",
            urlAllowed = ::isAllowedContentUrl
        ).copy(
            note = contractNote("搜索")
        )
    }

    override suspend fun workDetail(ref: WorkRef): WorkDetail {
        requireWorkRef(ref)
        ensureCapability("detail", SourceCapability.DETAIL, "详情")
        val data = invoke(
            op = "detail",
            requestJson = WasmSourceProtocol.detailRequest(ref.remoteId),
            label = "详情"
        )
        return WasmSourceProtocol.parseDetail(
            data = data,
            ref = ref,
            sourceId = metadata.id,
            defaultMediaKind = defaultMediaKind,
            urlAllowed = ::isAllowedContentUrl
        )
    }

    override suspend fun chapters(
        ref: WorkRef,
        cursor: SourceCursor?
    ): SourcePage<ChapterSummary> {
        requireWorkRef(ref)
        ensureCapability("chapters", SourceCapability.CHAPTERS, "目录")
        val data = invoke(
            op = "chapters",
            requestJson = WasmSourceProtocol.chaptersRequest(ref.remoteId, cursor?.value),
            label = "目录"
        )
        return WasmSourceProtocol.parseChapters(data, ref, metadata.id).copy(
            note = contractNote("目录")
        )
    }

    override suspend fun content(ref: ChapterRef): SourceTextContent {
        requireChapterRef(ref)
        if (!supportsTextContent) {
            throw SourceException(
                message = "第三方 WASM 插件「${manifest.name}」未声明文本正文能力",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = metadata.id
            )
        }
        val data = invoke(
            op = "content",
            requestJson = WasmSourceProtocol.contentRequest(ref.remoteId, ref.chapterId),
            label = "正文"
        )
        return WasmSourceProtocol.parseContent(
            data = data,
            sourceId = metadata.id,
            imageUrlAllowed = ::isAllowedContentUrl
        )
    }

    override suspend fun browse(cursor: SourceCursor?): SourcePage<WorkSummary> {
        if (SourceCapability.BROWSE !in metadata.capabilities) {
            throw SourceException(
                message = "第三方 WASM 插件「${manifest.name}」未声明浏览能力",
                kind = SourceErrorKind.UNSUPPORTED,
                sourceId = metadata.id
            )
        }
        val homeOp = "home" in manifest.capabilities
        val op = if (homeOp) "home" else "discover"
        val data = invoke(
            op = op,
            requestJson = WasmSourceProtocol.browseRequest(cursor?.value, homeOp),
            label = "浏览"
        )
        return WasmSourceProtocol.parseSearch(
            data = data,
            sourceId = metadata.id,
            defaultMediaKind = defaultMediaKind,
            label = "浏览",
            urlAllowed = ::isAllowedContentUrl
        ).copy(note = contractNote("浏览"))
    }

    private suspend fun invoke(
        op: String,
        requestJson: String,
        label: String
    ): JsonElement {
        val result = try {
            invokePlugin(manifest.id, op, requestJson)
        } catch (e: CancellationException) {
            throw e
        } catch (e: WasmPluginException) {
            throw mapRuntimeFailure(e, label)
        } catch (e: Exception) {
            throw SourceException(
                message = "第三方 WASM 插件${label}失败：${e.message ?: "未知错误"}",
                kind = SourceErrorKind.UNKNOWN,
                sourceId = metadata.id,
                cause = e
            )
        }
        currentCoroutineContext().ensureActive()
        if (!result.ok) {
            val error = result.error ?: WasmError(
                code = "UNKNOWN",
                message = result.raw.take(200)
            )
            throw mapPluginError(error, label)
        }
        return result.data ?: throw SourceException(
            message = "第三方 WASM 插件${label}失败：响应缺少 data",
            kind = SourceErrorKind.PARSE,
            sourceId = metadata.id
        )
    }

    private fun ensureCapability(
        capability: String,
        sourceCapability: SourceCapability,
        label: String
    ) {
        if (capability in manifest.capabilities && sourceCapability in metadata.capabilities) {
            return
        }
        throw SourceException(
            message = "第三方 WASM 插件「${manifest.name}」未声明${label}能力",
            kind = SourceErrorKind.UNSUPPORTED,
            sourceId = metadata.id
        )
    }

    private fun mapRuntimeFailure(e: WasmPluginException, label: String): SourceException {
        val raw = e.message.orEmpty().trim()
        val kind = when {
            raw.contains("响应不是合法 JSON") ||
                raw.contains("缺少 data") ||
                raw.contains("缺少 error") ||
                raw.contains("超出大小限制") -> SourceErrorKind.PARSE
            raw.contains("超出资源限制") -> SourceErrorKind.TIMEOUT
            raw.contains("未找到 WASM 插件") ||
                raw.contains("已停用") ||
                raw.contains("校验失败") ||
                raw.contains("缺少") ||
                raw.contains("解析失败") ||
                raw.contains("实例化失败") -> SourceErrorKind.UNSUPPORTED
            else -> SourceErrorKind.UNKNOWN
        }
        val message = when {
            raw.contains("未找到 WASM 插件") -> "第三方 WASM 插件未安装或不可用"
            raw.contains("已停用") -> "第三方 WASM 插件已停用"
            raw.contains("校验失败") -> "第三方 WASM 插件校验失败，已拒绝执行"
            else -> "第三方 WASM 插件${label}失败：${raw.ifBlank { "运行时错误" }}"
        }
        return if (kind == SourceErrorKind.TIMEOUT) {
            SourceTimeoutException(message = message, sourceId = metadata.id, cause = e)
        } else {
            SourceException(message, kind, metadata.id, e)
        }
    }

    private fun mapPluginError(error: WasmError, label: String): SourceException {
        val code = error.code.trim().uppercase(Locale.ROOT)
        val detail = error.message.trim().ifEmpty { "插件返回错误 ${error.code}" }
        val message = "第三方 WASM 插件${label}失败：$detail"
        val kind = when (code) {
            "TIMEOUT", "REQUEST_TIMEOUT" -> SourceErrorKind.TIMEOUT
            "NETWORK_ERROR", "NETWORK", "HTTP_ERROR", "UPSTREAM_ERROR" -> SourceErrorKind.NETWORK
            "RATE_LIMITED", "RATE_LIMIT" -> SourceErrorKind.RATE_LIMITED
            "NOT_FOUND", "BOOK_NOT_FOUND", "CHAPTER_NOT_FOUND" -> SourceErrorKind.NOT_FOUND
            "AUTH_REQUIRED",
            "LOGIN_REQUIRED",
            "PAYMENT_REQUIRED",
            "PAID_REQUIRED",
            "VIP_REQUIRED",
            "LOCKED",
            "LOCK_REQUIRED",
            "CAPTCHA",
            "CAPTCHA_REQUIRED",
            "VERIFICATION_REQUIRED",
            "PURCHASE_REQUIRED" -> SourceErrorKind.AUTH_REQUIRED
            "UNSUPPORTED",
            "UNSUPPORTED_OP",
            "UNSUPPORTED_CAPABILITY",
            "HOST_NOT_ALLOWED",
            "PERMISSION_DENIED",
            "SIGNED_NOT_SUPPORTED" -> SourceErrorKind.UNSUPPORTED
            "PARSE_ERROR", "INVALID_RESPONSE", "MALFORMED_RESPONSE" -> SourceErrorKind.PARSE
            else -> SourceErrorKind.UNKNOWN
        }
        return if (kind == SourceErrorKind.TIMEOUT) {
            SourceTimeoutException(message = message, sourceId = metadata.id)
        } else {
            SourceException(message, kind, metadata.id)
        }
    }

    private fun contractNote(label: String): String =
        "第三方 WASM 插件（${manifest.name} v${manifest.version}）${label}结果，非官方来源"

    private fun isAllowedContentUrl(url: String): Boolean {
        val uri = runCatching { URI(url) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "https" && scheme != "http") return false
        if (uri.userInfo != null || uri.rawAuthority?.contains('@') == true) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return manifest.permissions.httpHosts.any { pattern ->
            val normalized = pattern.trim().lowercase(Locale.ROOT)
            if (normalized.startsWith("*.")) {
                val suffix = normalized.removePrefix("*")
                host.endsWith(suffix) && host.length > suffix.length
            } else {
                host == normalized
            }
        }
    }

    private fun requireWorkRef(ref: WorkRef) {
        require(ref.sourceId == metadata.id) { "作品不属于 ${metadata.id}" }
    }

    private fun requireChapterRef(ref: ChapterRef) {
        require(ref.sourceId == metadata.id) { "章节不属于 ${metadata.id}" }
    }
}
