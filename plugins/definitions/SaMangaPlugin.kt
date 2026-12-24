package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_sa_manga
import com.dsh.vbz.resources.plugin_name_sa_manga
import com.dsh.vbz.ui.SourcePluginScreen

/**
 * 飒漫画：Mihon 式原生搜索/详情/目录 + 公开章节原生图片阅读。
 *
 * 公开章节由共享 `PluginComicReader` 原生阅读，图片只内存缓存、不落盘；
 * 锁定/付费/已购章节与登录、付费、验证码继续在应用内官方 WebView 完成，
 * 解析客户端不携带/不共享 WebView Cookie 或 token。
 */
object SaMangaPlugin {
    val definition = PluginDefinition(
        id = "sa_manga",
        name = "飒漫画",
        description = "搜索/推荐作品、查看公开的封面、简介与目录；公开章节在应用内原生图片阅读，" +
            "付费/锁定/已购章节与登录、验证码在应用内官方页面完成；图片不落盘、不下载。",
        nameRes = Res.string.plugin_name_sa_manga,
        descriptionRes = Res.string.plugin_desc_sa_manga,
        category = PluginCategory.COMIC,
        enabledKey = "sa_manga_plugin_enabled",
        accent = PluginAccent.SECONDARY,
        icon = Icons.Rounded.AutoStories,
        entry = { SourcePluginScreen("sa_manga") }
    )
}
