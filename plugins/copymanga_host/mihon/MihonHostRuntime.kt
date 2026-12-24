package com.dsh.vbz.plugin.mihon

import android.app.Application
import eu.kanade.tachiyomi.network.NetworkHelper
import kotlinx.serialization.json.Json
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.InjektScope

/**
 * Mihon 扩展兼容宿主的最小依赖容器。
 *
 * 兼容层只接受用户主动导入的 CopyManga APK；这里注册的 Application、NetworkHelper
 * 与 Json 是该扩展实际读取的宿主服务，不开放其他 Mihon 内部能力。
 */
object MihonHostRuntime {
    @Volatile
    private var application: Application? = null

    fun install(application: Application) {
        if (this.application === application) return
        synchronized(this) {
            if (this.application === application) return
            this.application = application
            val networkHelper = NetworkHelper(application)
            val json = Json {
                ignoreUnknownKeys = true
                coerceInputValues = true
                isLenient = true
            }
            Injekt = InjektScope().apply {
                addSingleton(Application::class.java, application)
                addSingleton(NetworkHelper::class.java, networkHelper)
                addSingleton(Json::class.java, json)
            }
        }
    }

    fun requireApplication(): Application =
        application ?: throw IllegalStateException("Mihon 兼容宿主尚未初始化")
}
