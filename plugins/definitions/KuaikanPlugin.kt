package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_kuaikan
import com.dsh.vbz.resources.plugin_name_kuaikan
import com.dsh.vbz.ui.SourcePluginScreen

/** 快看漫画：原生搜索、目录与公开章节图片阅读；登录/付费/受限章节走应用内官方 WebView。 */
object KuaikanPlugin {
    val definition = PluginDefinition(
        id = "kuaikan",
        name = "快看漫画",
        description = "搜索作品、查看公开的封面、简介与目录；公开免费章节原生图片阅读，" +
            "登录、付费与受限章节在应用内 WebView 打开快看漫画官方页面完成。",
        nameRes = Res.string.plugin_name_kuaikan,
        descriptionRes = Res.string.plugin_desc_kuaikan,
        category = PluginCategory.COMIC,
        enabledKey = "kuaikan_plugin_enabled",
        accent = PluginAccent.TERTIARY,
        icon = Icons.Rounded.AutoStories,
        entry = { SourcePluginScreen("kuaikan") }
    )
}
