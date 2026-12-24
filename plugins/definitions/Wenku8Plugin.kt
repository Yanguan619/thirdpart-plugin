package com.dsh.vbz.plugins

import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_wenku8
import com.dsh.vbz.resources.plugin_name_wenku8
import com.dsh.vbz.ui.SourcePluginScreen

/**
 * 轻小说文库插件：检索书名/作者、查看封面/简介/目录，正文在官方页面阅读。
 * 只做信息源，不搬运正文；页面状态由 [Wenku8PluginScreen] 自己的 ViewModel 管理。
 */
object Wenku8Plugin {
    val definition = PluginDefinition(
        id = "wenku8",
        name = "轻小说文库",
        description = "检索书名或作者，查看封面、简介与目录；正文在 Wenku8 官方页面阅读，" +
            "不批量下载或搬运到本地。",
        nameRes = Res.string.plugin_name_wenku8,
        descriptionRes = Res.string.plugin_desc_wenku8,
        category = PluginCategory.NOVEL,
        enabledKey = "wenku8_plugin_enabled",
        accent = PluginAccent.TERTIARY,
        entry = { SourcePluginScreen("wenku8") }
    )
}
