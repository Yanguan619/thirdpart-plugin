package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_wasm_plugins
import com.dsh.vbz.resources.plugin_name_wasm_plugins
import com.dsh.vbz.ui.WasmPluginsScreen

/** WASM ZIP 书源插件宿主管理入口（第三方，用户主动导入）。 */
object WasmPluginsPlugin {
    val definition = PluginDefinition(
        id = "wasm_plugins",
        name = "WASM 插件宿主",
        description = "在隔离解释沙箱中导入并管理第三方 WASM ZIP 书源插件。",
        nameRes = Res.string.plugin_name_wasm_plugins,
        descriptionRes = Res.string.plugin_desc_wasm_plugins,
        category = PluginCategory.OTHER,
        enabledKey = "wasm_plugins_plugin_enabled",
        accent = PluginAccent.TERTIARY,
        icon = Icons.Rounded.Extension,
        defaultEnabled = true,
        entry = { _ -> WasmPluginsScreen() }
    )
}
