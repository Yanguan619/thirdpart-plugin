package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ExtensionOff
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_copymanga
import com.dsh.vbz.resources.plugin_name_copymanga
import com.dsh.vbz.ui.CopyMangaPluginScreen

/** CopyManga：从签名仓库更新或由用户导入 Mihon APK，经校验后在内存中加载。 */
object CopyMangaPlugin {
    val definition = PluginDefinition(
        id = "copymanga",
        name = "拷贝漫画",
        description = "从签名仓库验证更新或手动导入 CopyManga 的 Mihon 扩展 APK；搜索、详情和目录在应用内原生展示，" +
            "阅读统一通过应用内官方 WebView 打开。APK 不安装，只在内存中加载。",
        nameRes = Res.string.plugin_name_copymanga,
        descriptionRes = Res.string.plugin_desc_copymanga,
        category = PluginCategory.COMIC,
        enabledKey = "copymanga_plugin_enabled",
        accent = PluginAccent.SECONDARY,
        defaultEnabled = true,
        icon = Icons.Rounded.ExtensionOff,
        entry = { CopyMangaPluginScreen() }
    )
}
