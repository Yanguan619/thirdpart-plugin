package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.MenuBook
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_fanqie
import com.dsh.vbz.resources.plugin_name_fanqie
import com.dsh.vbz.ui.FanqieHubScreen

/**
 * 番茄小说插件：原生检索书名/作者、查看作品详情（标签/简介/状态）与目录；
 * 章节正文读取官方网页，锁定/登录/付费/人机验证内容留在应用内官方 WebView。
 * 页面状态由 [FanqiePluginScreen] 自己的 ViewModel 管理；注册行由主仓合并时统一添加。
 */
object FanqiePlugin {
    val definition = PluginDefinition(
        id = "fanqie",
        name = "番茄小说",
        description = "检索番茄小说书名或作者，查看封面、简介、标签与目录；章节正文、登录与付费内容" +
            "在应用内番茄官方网页阅读，不下载或搬运正文。",
        nameRes = Res.string.plugin_name_fanqie,
        descriptionRes = Res.string.plugin_desc_fanqie,
        category = PluginCategory.NOVEL,
        enabledKey = "fanqie_plugin_enabled",
        accent = PluginAccent.PRIMARY,
        icon = Icons.AutoMirrored.Rounded.MenuBook,
        defaultEnabled = true,
        entry = { host -> FanqieHubScreen(host) }
    )
}
