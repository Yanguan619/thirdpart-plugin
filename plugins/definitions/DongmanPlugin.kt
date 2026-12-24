package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_dongman
import com.dsh.vbz.resources.plugin_name_dongman
import com.dsh.vbz.ui.SourcePluginScreen

object DongmanPlugin {
    val definition = PluginDefinition(
        id = "dongman",
        name = "咚漫漫画",
        description = "搜索咚漫官方作品、查看简介与目录，公开免费章节在应用内原生图片阅读；" +
            "登录、验证码、咚币购买与付费章节在应用内官方网页完成；图片只在内存显示，不下载、不落盘。",
        nameRes = Res.string.plugin_name_dongman,
        descriptionRes = Res.string.plugin_desc_dongman,
        category = PluginCategory.COMIC,
        enabledKey = "dongman_plugin_enabled",
        defaultEnabled = true,
        accent = PluginAccent.TERTIARY,
        icon = Icons.Rounded.AutoStories,
        entry = { SourcePluginScreen("dongman") }
    )
}
