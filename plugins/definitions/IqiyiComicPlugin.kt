package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_iqiyi_comic
import com.dsh.vbz.resources.plugin_name_iqiyi_comic
import com.dsh.vbz.ui.SourcePluginScreen

/**
 * 爱奇艺漫画：原生搜索/详情/目录/免费章节图片阅读。
 *
 * 公开 H5 元数据与免费章节图片通过官方公开接口获取，图片只在应用内原生阅读器
 * 显示；锁定/付费章节不请求图片，登录、付费、验证码与官网兜底仍在应用内
 * 官方 WebView 完成，站外跳转与 App scheme 会被拦截。
 */
object IqiyiComicPlugin {
    val definition = PluginDefinition(
        id = "iqiyi_comic",
        name = "爱奇艺漫画",
        description = "原生搜索作品、查看详情与章节并在应用内阅读免费章节图片；" +
            "锁定/付费章节不抓取，登录、付费与验证码在应用内官方页面完成。",
        nameRes = Res.string.plugin_name_iqiyi_comic,
        descriptionRes = Res.string.plugin_desc_iqiyi_comic,
        category = PluginCategory.COMIC,
        enabledKey = "iqiyi_comic_plugin_enabled",
        accent = PluginAccent.PRIMARY,
        icon = Icons.Rounded.AutoStories,
        entry = { SourcePluginScreen("iqiyi_comic") }
    )
}
