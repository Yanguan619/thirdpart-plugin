package com.dsh.vbz.plugin.wasm

/**
 * 用户主动导入的 WASM ZIP 插件的动态来源工厂。
 *
 * 只把已安装且启用中的插件映射为来源，id 为 `wasm:<pluginId>`，由
 * [com.dsh.vbz.source.AppSources] 在 Legado 来源之后追加，既有来源顺序不变。
 * 插件包/配置只在应用私有目录，不写备份格式。
 */
object WasmSources {
    const val ID_PREFIX = "wasm:"

    fun sourceId(pluginId: String): String = "$ID_PREFIX$pluginId"

    fun pluginIdOf(sourceId: String): String? {
        if (!sourceId.startsWith(ID_PREFIX)) return null
        return sourceId.removePrefix(ID_PREFIX).trim().takeIf { it.isNotEmpty() }
    }

    fun all(
        invokePlugin: (
            pluginId: String,
            op: String,
            requestJson: String
        ) -> WasmInvokeResult = ::invokeWasmSourcePlugin
    ): List<WasmSourceAdapter> = WasmPlugins.all()
        .filter { it.enabled }
        .map { plugin -> WasmSourceAdapter(plugin, invokePlugin) }

    fun isEnabled(sourceId: String): Boolean {
        val pluginId = pluginIdOf(sourceId) ?: return false
        return WasmPlugins.all().any { it.manifest.id == pluginId && it.enabled }
    }
}
