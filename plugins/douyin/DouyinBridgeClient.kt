package com.dsh.vbz.plugin

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

const val DOUYIN_BRIDGE_BASE = "http://127.0.0.1:8765"
const val DOUYIN_BRIDGE_TOKEN = "vbz-local-bridge-6f1c3a8e9d2b4a70"

@Serializable
data class DouyinJobDto(
    val id: String = "",
    val profile: String = "",
    val status: String = "queued",
    val stage: String = "",
    val progress: Float = 0f,
    val message: String = "",
    val logs: List<String> = emptyList(),
    val account: String? = null,
    val collection: String? = null,
    val selected: Int = 0,
    val total: Int = 0,
    val error: String? = null,
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("updated_at") val updatedAt: String = ""
) {
    val isActive: Boolean get() = status == "queued" || status == "running"
    val isSuccess: Boolean get() = status == "success"
}

@Serializable
private data class SubmitRequest(val profile: String)

@Serializable
private data class ErrorDto(val error: String? = null)

class DouyinBridgeException(message: String) : Exception(message)

class DouyinBridgeClient {
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    private val client = OkHttpClient.Builder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .build()

    suspend fun health(): Boolean = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url("$DOUYIN_BRIDGE_BASE/health")
                .header("X-Vbz-Token", DOUYIN_BRIDGE_TOKEN)
                .build()
            client.newCall(request).execute().use { it.isSuccessful }
        } catch (_: Exception) {
            false
        }
    }

    suspend fun submit(profile: String): DouyinJobDto = withContext(Dispatchers.IO) {
        val body = json.encodeToString(SubmitRequest.serializer(), SubmitRequest(profile))
        val request = Request.Builder()
            .url("$DOUYIN_BRIDGE_BASE/jobs")
            .header("X-Vbz-Token", DOUYIN_BRIDGE_TOKEN)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        executeJobRequest(request, "提交下载任务")
    }

    suspend fun job(id: String): DouyinJobDto = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$DOUYIN_BRIDGE_BASE/jobs/$id")
            .header("X-Vbz-Token", DOUYIN_BRIDGE_TOKEN)
            .get()
            .build()
        executeJobRequest(request, "获取任务状态")
    }

    suspend fun cancel(id: String): DouyinJobDto = withContext(Dispatchers.IO) {
        val request = Request.Builder()
            .url("$DOUYIN_BRIDGE_BASE/jobs/$id/cancel")
            .header("X-Vbz-Token", DOUYIN_BRIDGE_TOKEN)
            .post("{}".toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        executeJobRequest(request, "取消下载任务")
    }

    private fun executeJobRequest(request: Request, label: String): DouyinJobDto {
        val response = try {
            client.newCall(request).execute()
        } catch (e: Exception) {
            throw DouyinBridgeException("${label}失败：本机下载服务未连接")
        }
        response.use {
            val body = it.body?.string().orEmpty()
            if (it.isSuccessful) {
                return try {
                    json.decodeFromString(DouyinJobDto.serializer(), body)
                } catch (e: Exception) {
                    throw DouyinBridgeException("${label}失败：服务返回数据格式异常")
                }
            }
            val detail = runCatching {
                json.decodeFromString(ErrorDto.serializer(), body).error
            }.getOrNull()
            throw DouyinBridgeException(
                detail?.takeIf { value -> value.isNotBlank() }
                    ?: "${label}失败：服务返回 ${it.code}"
            )
        }
    }
}
