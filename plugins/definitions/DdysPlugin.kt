package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Movie
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_ddys
import com.dsh.vbz.resources.plugin_name_ddys
import com.dsh.vbz.ui.DdysPluginScreen

/**
 * 低调影视插件（混合方案）：应用内官网验证 + 原生搜索/详情/选集/播放。
 *
 * 官网当前要求访客密码、人机验证与会员登录：用户先在应用内官方 WebView 完成验证/登录，
 * 随后插件仅在内存中读取官方域会话，用官方 WordPress REST/HTML 做原生搜索、详情、
 * 选集与直链播放；不自动填写密码或验证码、不注入 JS、不绕过验证/付费/DRM、不把
 * Cookie 发往站外或持久化。WebView 只用于验证/登录和无法提取播放地址时的官方兜底。
 */
object DdysPlugin {
    val definition = PluginDefinition(
        id = "ddys",
        name = "低调影视",
        description = "先完成官方站点访客验证/登录，随后原生搜索、详情、选集与播放；" +
            "插件不自动填密码、不抓取门禁内容、不绕过验证。",
        nameRes = Res.string.plugin_name_ddys,
        descriptionRes = Res.string.plugin_desc_ddys,
        category = PluginCategory.VIDEO,
        enabledKey = "ddys_plugin_enabled",
        accent = PluginAccent.TERTIARY,
        icon = Icons.Rounded.Movie,
        entry = { host ->
            DdysPluginScreen(host = host)
        }
    )
}
