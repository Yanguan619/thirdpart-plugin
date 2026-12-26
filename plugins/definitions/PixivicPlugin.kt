package com.dsh.vbz.plugins

import com.dsh.vbz.plugin.pixivic.PixivicSite
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.ui.SourcePluginScreen

/**
 * 虾萌 ShareMoe（m.pixivic.com）插件（归档定义，仅作源码留档，不参与打包）。
 * 应用内实际安装由 thirdpart-plugin 仓库的 pixivic.vbzplugin 动态加载。
 */
object PixivicPlugin {
    val definition = PluginDefinition(
        id = PixivicSite.SOURCE_ID,
        name = PixivicSite.SOURCE_NAME,
        description = "浏览虾萌匿名公开的日榜、月榜、电脑/手机壁纸与官方专题，查看详情并原生图片阅读；" +
            "搜索、登录与受限作品请在虾萌官方页面查看，图片仅内存加载不保存。",
        category = PluginCategory.COMIC,
        enabledKey = "pixivic_plugin_enabled",
        accent = PluginAccent.PRIMARY,
        defaultEnabled = true,
        entry = { SourcePluginScreen(PixivicSite.SOURCE_ID) }
    )
}
