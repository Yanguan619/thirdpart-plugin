package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_zhiyin_manke
import com.dsh.vbz.resources.plugin_name_zhiyin_manke
import com.dsh.vbz.ui.SourcePluginScreen

/**
 * 知音漫客：原生搜索、结果列表、作品详情/目录与免费章节原生图片阅读只读取公开数据；
 * 登录、付费、验证码与锁定章节在应用内 WebView 打开官方页面完成。
 */
object ZhiyinMankePlugin {
    val definition = PluginDefinition(
        id = "zhiyin_manke",
        name = "知音漫客",
        description = "搜索作品/作者，查看公开的封面、简介与目录；免费章节在应用内原生图片阅读，登录、付费与锁定章节在应用内官网页面完成。",
        nameRes = Res.string.plugin_name_zhiyin_manke,
        descriptionRes = Res.string.plugin_desc_zhiyin_manke,
        category = PluginCategory.COMIC,
        enabledKey = "zhiyin_manke_plugin_enabled",
        accent = PluginAccent.PRIMARY,
        icon = Icons.Rounded.AutoStories,
        entry = { SourcePluginScreen("zhiyin_manke") }
    )
}
