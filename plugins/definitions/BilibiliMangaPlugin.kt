package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_bilibili_manga
import com.dsh.vbz.resources.plugin_name_bilibili_manga
import com.dsh.vbz.ui.SourcePluginScreen

/**
 * 哔哩哔哩漫画：原生搜索/结果/详情/目录 + 共享原生阅读器。
 *
 * 公开元数据与免费章节通过官方 H5 twirp 接口读取（匿名 buvid、UltraSign、
 * x-bili-data-sn、BytesData 解密、ImageToken/ImageCipher 图片解密）；
 * 登录、验证码、付费与章节解锁仍留在应用内官方 WebView。
 * 不绕登录/付费/验证码/DRM，不保存章节图片或正文，图片只做内存缓存。
 */
object BilibiliMangaPlugin {
    val definition = PluginDefinition(
        id = "bilibili_manga",
        name = "哔哩哔哩漫画",
        description = "原生搜索作品、查看详情与公开目录、阅读公开免费章节；" +
            "登录、验证、付费与解锁在应用内官网完成，不跳外部应用，不保存章节图片或正文。",
        nameRes = Res.string.plugin_name_bilibili_manga,
        descriptionRes = Res.string.plugin_desc_bilibili_manga,
        category = PluginCategory.COMIC,
        enabledKey = "bilibili_manga_plugin_enabled",
        accent = PluginAccent.SECONDARY,
        icon = Icons.Rounded.AutoStories,
        entry = { SourcePluginScreen("bilibili_manga") }
    )
}
