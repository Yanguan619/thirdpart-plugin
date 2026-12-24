package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_shuqi
import com.dsh.vbz.resources.plugin_name_shuqi
import com.dsh.vbz.ui.SourcePluginScreen

/**
 * 书旗小说插件：检索书名/作者、查看详情与目录，匿名免费公开章节在应用内原生阅读；
 * 登录、付费、会员、验证码或锁定章节只走应用内书旗官方网页，不共享/读取 WebView Cookie，
 * 不绕过登录/付费/验证码/DRM，不下载、不写书架、不落盘。
 */
object ShuqiPlugin {
    val definition = PluginDefinition(
        id = "shuqi",
        name = "书旗小说",
        description = "搜索书名或作者，查看封面、简介与目录，公开免费章节在应用内原生阅读；" +
            "登录、付费或锁定章节在书旗官方网页处理，不下载、不写书架。",
        nameRes = Res.string.plugin_name_shuqi,
        descriptionRes = Res.string.plugin_desc_shuqi,
        category = PluginCategory.NOVEL,
        enabledKey = "shuqi_plugin_enabled",
        defaultEnabled = true,
        accent = PluginAccent.SECONDARY,
        icon = Icons.AutoMirrored.Rounded.MenuBook,
        entry = { SourcePluginScreen("shuqi") }
    )
}
