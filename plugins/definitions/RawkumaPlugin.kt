package com.dsh.vbz.plugins

import com.dsh.vbz.plugin.rawkuma.RawkumaSite
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_rawkuma
import com.dsh.vbz.resources.plugin_name_rawkuma
import com.dsh.vbz.ui.SourcePluginScreen

object RawkumaPlugin {
    val definition = PluginDefinition(
        id = RawkumaSite.SOURCE_ID,
        name = RawkumaSite.SOURCE_NAME,
        description = "搜索、浏览并查看公开作品详情与目录；匿名公开章节在应用内原生图片阅读，" +
            "图片不落盘、不下载；登录或受限内容留在 Rawkuma 官方页面完成。",
        nameRes = Res.string.plugin_name_rawkuma,
        descriptionRes = Res.string.plugin_desc_rawkuma,
        category = PluginCategory.COMIC,
        enabledKey = "rawkuma_plugin_enabled",
        accent = PluginAccent.TERTIARY,
        defaultEnabled = true,
        entry = {
            SourcePluginScreen(
                sourceId = RawkumaSite.SOURCE_ID,
                detailTimeoutMillis = RawkumaSite.DETAIL_LOAD_TIMEOUT_MILLIS
            )
        }
    )
}
