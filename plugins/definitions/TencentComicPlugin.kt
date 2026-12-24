package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_tencent_comic
import com.dsh.vbz.resources.plugin_name_tencent_comic
import com.dsh.vbz.ui.SourcePluginScreen

object TencentComicPlugin {
    val definition = PluginDefinition(
        id = "tencent_comic",
        name = "腾讯动漫",
        description = "搜索作品/作者，查看公开的封面、简介与目录；免费公开章节在应用内原生图片阅读，登录、付费和验证码由应用内腾讯动漫官方页面处理。",
        nameRes = Res.string.plugin_name_tencent_comic,
        descriptionRes = Res.string.plugin_desc_tencent_comic,
        category = PluginCategory.COMIC,
        enabledKey = "tencent_comic_plugin_enabled",
        defaultEnabled = true,
        accent = PluginAccent.SECONDARY,
        icon = Icons.Rounded.AutoStories,
        entry = { SourcePluginScreen("tencent_comic") }
    )
}
