package com.dsh.vbz.plugin.registry

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.CollectionsBookmark
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Extension
import androidx.compose.material.icons.rounded.LiveTv
import androidx.compose.material.icons.rounded.Movie
import androidx.compose.material.icons.rounded.Animation
import androidx.compose.material.icons.rounded.VideoLibrary
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.vector.ImageVector
import com.dsh.vbz.data.ReadingHistoryEntry
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.settings_plugin_category_anime
import com.dsh.vbz.resources.settings_plugin_category_audio
import com.dsh.vbz.resources.settings_plugin_category_comic
import com.dsh.vbz.resources.settings_plugin_category_download
import com.dsh.vbz.resources.settings_plugin_category_motion_comic
import com.dsh.vbz.resources.settings_plugin_category_novel
import com.dsh.vbz.resources.settings_plugin_category_other
import com.dsh.vbz.resources.settings_plugin_category_short_drama
import com.dsh.vbz.resources.settings_plugin_category_video
import org.jetbrains.compose.resources.StringResource

/**
 * 插件中心的分类。只影响分组标题、默认图标和默认配色，不限制插件能力；
 * 新增站点不需要在这里加分类，只有出现新的内容大类时才扩充。
 */
enum class PluginCategory(
    val label: String,
    val defaultIcon: ImageVector,
    val labelRes: StringResource
) {
    DOWNLOAD("下载", Icons.Rounded.Download, Res.string.settings_plugin_category_download),
    NOVEL("小说", Icons.Rounded.AutoStories, Res.string.settings_plugin_category_novel),
    AUDIO("听书", Icons.Rounded.Headphones, Res.string.settings_plugin_category_audio),
    SHORT_DRAMA("短剧", Icons.Rounded.LiveTv, Res.string.settings_plugin_category_short_drama),
    MOTION_COMIC("漫剧", Icons.Rounded.Animation, Res.string.settings_plugin_category_motion_comic),
    COMIC("漫画", Icons.Rounded.CollectionsBookmark, Res.string.settings_plugin_category_comic),
    ANIME("动漫", Icons.Rounded.Movie, Res.string.settings_plugin_category_anime),
    VIDEO("视频", Icons.Rounded.VideoLibrary, Res.string.settings_plugin_category_video),
    OTHER("其他", Icons.Rounded.Extension, Res.string.settings_plugin_category_other),
}

/** 插件卡片图标底色，沿用现有 Material 配色角色，不引入新的品牌色。 */
enum class PluginAccent {
    PRIMARY,
    SECONDARY,
    TERTIARY
}

/**
 * 平台交给插件入口/后台观察的宿主能力。
 *
 * 插件不要直接依赖 VbzApp / VbzViewModel；需要平台动作时用这里的回调，
 * 这样各站点副本可以独立实现、合并时只替换插件自己的文件。
 */
class PluginHost(
    /** 重新扫描本地文件夹并刷新书架，例如下载任务结束后。 */
    val rescanLibrary: () -> Unit = {},
    /** 关闭当前插件页回到插件中心，插件内部可自行决定何时调用。 */
    val closePlugin: () -> Unit = {},
    /**
     * 原生阅读/播放成功打开公开章节后记录历史。
     *
     * 回调必须非阻塞，仓储失败不能阻断阅读流程；只传公开元数据，
     * 不传 Cookie、token、正文或图片。
     */
    val recordReadingHistory: (ReadingHistoryEntry) -> Unit = {}
)

/** 当前插件树可读取的宿主能力；测试和预览未提供时自动降级为 no-op。 */
val LocalPluginHost = staticCompositionLocalOf { PluginHost() }

/**
 * 插件页可在自带页面标题时覆盖宿主顶栏标题，避免同一屏出现两个标题；
 * 未设置时宿主顶栏继续显示插件定义名称。
 */
val LocalPluginTopBarTitle = compositionLocalOf<MutableState<String?>?> { null }

/** 插件页自行提供完整顶栏（如可折叠标题栏）时置 true，宿主不再叠加第二套顶栏。 */
val LocalPluginCustomTopBar = compositionLocalOf<MutableState<Boolean>?> { null }

/**
 * 一个自包含的插件定义，是插件注册、启停、入口与路由的唯一事实来源。
 *
 * - [id]：全局唯一，同时就是路由键（插件中心 → 插件页）。不要复用已上线插件的 id。
 * - [enabledKey]：DataStore 布尔设置键，必须全局唯一且发布后不要改，
 *   否则用户已有的启停状态会丢失。约定沿用 `<站点>_plugin_enabled`。
 * - [entry]：插件主界面。VbzApp 统一负责路由、返回、顶栏标题和切换动画，
 *   插件只组合自己的 Screen。
 * - [backgroundEffect]：可选，应用根部常驻组合（仅在插件启用时），
 *   用于插件页关闭后仍需运行的观察，例如抖音任务成功后重扫书架。
 *   常规页面状态请放在 [entry] 自己的 ViewModel 里。
 */
data class PluginDefinition(
    val id: String,
    val name: String,
    val description: String,
    val category: PluginCategory,
    val enabledKey: String,
    val entry: @Composable (PluginHost) -> Unit,
    val nameRes: StringResource? = null,
    val descriptionRes: StringResource? = null,
    val defaultEnabled: Boolean = true,
    val accent: PluginAccent = PluginAccent.SECONDARY,
    val icon: ImageVector = category.defaultIcon,
    val backgroundEffect: (@Composable (PluginHost) -> Unit)? = null
)
