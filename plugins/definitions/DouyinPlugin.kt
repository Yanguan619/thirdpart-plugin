package com.dsh.vbz.plugins

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.viewmodel.compose.viewModel
import com.dsh.vbz.plugin.registry.PluginAccent
import com.dsh.vbz.plugin.registry.PluginCategory
import com.dsh.vbz.plugin.registry.PluginDefinition
import com.dsh.vbz.plugin.registry.PluginHost
import com.dsh.vbz.resources.Res
import com.dsh.vbz.resources.plugin_desc_douyin
import com.dsh.vbz.resources.plugin_name_douyin
import com.dsh.vbz.ui.DouyinAgentScreen
import com.dsh.vbz.ui.DouyinPluginScreen
import com.dsh.vbz.ui.DouyinPluginViewModel

/**
 * 抖音下载插件：本机 bridge 提交下载任务，完成后由平台重扫书架。
 *
 * 入口和后台观察都通过 `viewModel()` 取同一个 Activity 作用域的
 * [DouyinPluginViewModel]：离开插件页后轮询仍在继续，任务成功时即使插件页
 * 已关闭也会触发重扫。
 */
object DouyinPlugin {
    val definition = PluginDefinition(
        id = "douyin",
        name = "抖音下载",
        description = "输入主页链接，自动筛选、下载并写入本地书架。",
        nameRes = Res.string.plugin_name_douyin,
        descriptionRes = Res.string.plugin_desc_douyin,
        category = PluginCategory.DOWNLOAD,
        enabledKey = "douyin_plugin_enabled",
        accent = PluginAccent.PRIMARY,
        icon = Icons.Rounded.Download,
        entry = { host ->
            var showAgent by rememberSaveable { mutableStateOf(false) }
            if (showAgent) {
                DouyinAgentScreen(
                    onBack = { showAgent = false },
                    onLibraryUpdated = host.rescanLibrary,
                )
            } else {
                val pluginViewModel: DouyinPluginViewModel = viewModel()
                DouyinPluginScreen(
                    onLibraryUpdated = host.rescanLibrary,
                    pluginViewModel = pluginViewModel,
                    onOpenAgent = { showAgent = true },
                )
            }
        },
        backgroundEffect = { host -> DouyinJobObserver(host) }
    )
}

/**
 * 驻留在应用根部的观察者：抖音任务成功后重扫书架。
 * 放在 backgroundEffect 里而不是入口里，保证用户离开插件页也不丢重扫。
 */
@Composable
private fun DouyinJobObserver(host: PluginHost) {
    val pluginViewModel: DouyinPluginViewModel = viewModel()
    val job by pluginViewModel.job.collectAsStateWithLifecycle()
    var lastRescannedJobId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(job?.id, job?.status) {
        val current = job
        if (current?.isSuccess == true && current.id != lastRescannedJobId) {
            lastRescannedJobId = current.id
            host.rescanLibrary()
        }
    }
}
