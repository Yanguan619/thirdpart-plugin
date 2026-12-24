package com.dsh.vbz.plugin.douyin

import android.content.Context
import java.net.URI

/**
 * 用户自行配置的 OpenAI 兼容视觉模型 provider。
 *
 * 只保存在应用私有的 SharedPreferences 中，不进入 DataStore 备份白名单，
 * API Key 不会被导出、不写入业务日志。
 */
data class DouyinProviderConfig(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
) {
    val isComplete: Boolean
        get() = baseUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()

    val chatCompletionsUrl: String
        get() = baseUrl.trimEnd('/') + "/chat/completions"
}

object DouyinProviderConfigValidator {
    /**
     * 规范化并校验 provider 配置；无法安全使用时返回 null。
     * 允许 http/https（用户可配置局域网或本机 agent 网关），拒绝 UserInfo、其他协议与空主机。
     */
    fun normalize(baseUrl: String, apiKey: String, model: String): DouyinProviderConfig? {
        val rawUrl = baseUrl.trim().trimEnd('/')
        val key = apiKey.trim()
        val modelName = model.trim()
        if (rawUrl.isEmpty() || key.isEmpty() || modelName.isEmpty()) return null
        val uri = runCatching { URI(rawUrl) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "http" && scheme != "https") return null
        if (!uri.userInfo.isNullOrEmpty()) return null
        if (uri.host.isNullOrBlank()) return null
        if (!uri.query.isNullOrEmpty() || !uri.fragment.isNullOrEmpty()) return null
        val port = uri.port
        if (port != -1 && port !in 1..65535) return null
        return DouyinProviderConfig(baseUrl = rawUrl, apiKey = key, model = modelName)
    }
}

/**
 * 抖音 Agent 的本机偏好：provider 配置与目标书架目录授权 URI。
 * 不放进 SettingsRepository 的 DataStore，也不参与备份导出。
 */
class DouyinAgentPrefs(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("douyin_agent_prefs", Context.MODE_PRIVATE)

    fun loadProvider(): DouyinProviderConfig? {
        val baseUrl = prefs.getString(KEY_BASE_URL, "").orEmpty()
        val apiKey = prefs.getString(KEY_API_KEY, "").orEmpty()
        val model = prefs.getString(KEY_MODEL, "").orEmpty()
        return DouyinProviderConfigValidator.normalize(baseUrl, apiKey, model)
    }

    fun saveProvider(config: DouyinProviderConfig) {
        prefs.edit()
            .putString(KEY_BASE_URL, config.baseUrl)
            .putString(KEY_API_KEY, config.apiKey)
            .putString(KEY_MODEL, config.model)
            .apply()
    }

    fun targetTreeUri(): String? =
        prefs.getString(KEY_TARGET_TREE_URI, null)?.takeIf { it.isNotBlank() }

    fun saveTargetTreeUri(uri: String?) {
        prefs.edit().apply {
            if (uri.isNullOrBlank()) remove(KEY_TARGET_TREE_URI) else putString(KEY_TARGET_TREE_URI, uri)
        }.apply()
    }

    private companion object {
        const val KEY_BASE_URL = "provider_base_url"
        const val KEY_API_KEY = "provider_api_key"
        const val KEY_MODEL = "provider_model"
        const val KEY_TARGET_TREE_URI = "target_tree_uri"
    }
}
