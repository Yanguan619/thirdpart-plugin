package com.dsh.vbz.plugin.registry

import com.dsh.vbz.plugins.DongmanPlugin
import com.dsh.vbz.plugins.DouyinPlugin
import com.dsh.vbz.plugins.FanqiePlugin
import com.dsh.vbz.plugins.DdysPlugin
import com.dsh.vbz.plugins.BilibiliMangaPlugin
import com.dsh.vbz.plugins.CopyMangaPlugin
import com.dsh.vbz.plugins.IqiyiComicPlugin
import com.dsh.vbz.plugins.KuaikanPlugin
import com.dsh.vbz.plugins.KomiicPlugin
import com.dsh.vbz.plugins.RawkumaPlugin
import com.dsh.vbz.plugins.SaMangaPlugin
import com.dsh.vbz.plugins.ShuqiPlugin
import com.dsh.vbz.plugins.TencentComicPlugin
import com.dsh.vbz.plugins.Wenku8Plugin
import com.dsh.vbz.plugins.LegadoCommunityPlugin
import com.dsh.vbz.plugins.WasmPluginsPlugin
import com.dsh.vbz.plugins.ZhiyinMankePlugin

/**
 * 插件注册表：插件中心、开关、路由和后台观察都从这里读取。
 *
 * 接入新站点时只做两件事：
 * 1. 在 `com.dsh.vbz.plugins` 下新增 `XxxPlugin.kt`，提供一个自包含的
 *    [PluginDefinition]（入口直接调用该站点已有的 `XxxPluginScreen`）；
 * 2. 在下面的 [plugins] 列表加一行（顺序即插件中心内的展示顺序）。
 *
 * 不要再改 VbzApp / PluginsScreen / VbzViewModel / SettingsRepository /
 * SettingsScreen 来适配单个站点。
 */
object PluginRegistry {
    val plugins: List<PluginDefinition> = listOf(
        DouyinPlugin.definition,
        Wenku8Plugin.definition,
        TencentComicPlugin.definition,
        DongmanPlugin.definition,
        BilibiliMangaPlugin.definition,
        IqiyiComicPlugin.definition,
        KuaikanPlugin.definition,
        ZhiyinMankePlugin.definition,
        SaMangaPlugin.definition,
        DdysPlugin.definition,
        FanqiePlugin.definition,
        ShuqiPlugin.definition,
        RawkumaPlugin.definition,
        CopyMangaPlugin.definition,
        KomiicPlugin.definition,
        LegadoCommunityPlugin.definition,
        WasmPluginsPlugin.definition,
    )

    private val byId: Map<String, PluginDefinition> = plugins.associateBy { it.id }

    init {
        require(plugins.isNotEmpty()) { "插件注册表不能为空" }
        plugins.forEach { definition ->
            require(definition.id.isNotBlank()) { "插件缺少 id" }
            require(definition.name.isNotBlank()) { "插件 ${definition.id} 缺少名称" }
            require(definition.description.isNotBlank()) { "插件 ${definition.id} 缺少说明" }
            require(definition.enabledKey.isNotBlank()) { "插件 ${definition.id} 缺少设置键" }
        }
        require(byId.size == plugins.size) {
            "插件 id 重复：${plugins.groupBy { it.id }.filterValues { it.size > 1 }.keys}"
        }
        require(plugins.map { it.enabledKey }.distinct().size == plugins.size) {
            "插件设置键重复：${
                plugins.groupBy { it.enabledKey }.filterValues { it.size > 1 }.keys
            }"
        }
    }

    /** 按 id 查找；未注册时返回 null，调用方自行决定回退界面。 */
    fun find(id: String): PluginDefinition? = byId[id]

    /** 按 id 查找；未注册直接抛错，用于注册表内部与测试。 */
    fun require(id: String): PluginDefinition =
        byId[id] ?: error("未注册的插件：$id")
}
