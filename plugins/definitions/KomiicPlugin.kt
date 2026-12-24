package com.dsh.vbz.plugins

import com.dsh.vbz.plugin.komiic.KomiicSite
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_komiic
import com.dsh.vbz.resources.plugin_name_komiic
import com.dsh.vbz.ui.SourcePluginScreen

object KomiicPlugin {
    val definition = PluginDefinition(
        id = KomiicSite.SOURCE_ID,
        name = KomiicSite.SOURCE_NAME,
        description = "搜索、浏览并查看匿名公开作品详情与目录；常规站点公开章节在应用内原生图片阅读，" +
            "图片与临时票据只留在内存；登录、付费、验证码或额度受限内容留在 Komiic 官方页面完成。",
        nameRes = Res.string.plugin_name_komiic,
        descriptionRes = Res.string.plugin_desc_komiic,
        category = PluginCategory.COMIC,
        enabledKey = "komiic_plugin_enabled",
        accent = PluginAccent.PRIMARY,
        defaultEnabled = true,
        entry = { SourcePluginScreen(KomiicSite.SOURCE_ID) }
    )
}
