package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Extension
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_legado_community
import com.dsh.vbz.resources.plugin_name_legado_community
import com.dsh.vbz.ui.LegadoCommunityScreen

/** Legado 社区书源管理入口（第三方，用户主动导入）。 */
object LegadoCommunityPlugin {
    val definition = PluginDefinition(
        id = "legado_community",
        name = "Legado 社区书源",
        description = "导入 Legado JSON 社区书源，使用隔离 JS 规则引擎执行，仅访问书源自身主机。",
        nameRes = Res.string.plugin_name_legado_community,
        descriptionRes = Res.string.plugin_desc_legado_community,
        category = PluginCategory.OTHER,
        enabledKey = "legado_community_plugin_enabled",
        accent = PluginAccent.TERTIARY,
        icon = Icons.Rounded.Extension,
        defaultEnabled = true,
        entry = { _ -> LegadoCommunityScreen() }
    )
}
