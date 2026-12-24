package com.dsh.vbz.plugin.mihon

import android.content.Context
import android.os.Build
import dalvik.system.InMemoryDexClassLoader
import eu.kanade.tachiyomi.source.Source as MihonSource
import eu.kanade.tachiyomi.source.online.HttpSource
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer

/**
 * 仅面向 CopyManga 的内存 DEX 类加载器。
 *
 * APK 本身只保存在应用私有目录作为待加载数据；执行时 DEX 被读入内存，
 * 不安装、不合并进宿主 APK，也不把 APK 解压到可执行目录。
 */
object MihonApkRuntime {
    private const val COPY_MANGA_CLASS =
        "eu.kanade.tachiyomi.extension.zh.copymanga.CopyManga"
    private const val COPY_MANGA_EXTENSION_ID = 6696312508930833206L

    private data class CachedRuntime(
        val sha256: String,
        val source: MihonSource,
        val classLoader: ClassLoader,
        val dexBuffers: List<ByteBuffer>
    )

    private val lock = Any()
    private var cached: CachedRuntime? = null

    fun source(context: Context): MihonSource {
        val store = CopyMangaApkStore(context)
        val imported = store.active()
            ?: throw MihonApkValidationException("尚未导入 CopyManga 扩展 APK。")
        return source(imported)
    }

    fun source(imported: ImportedCopyMangaApk): MihonSource {
        val hash = imported.inspection.sha256
        synchronized(lock) {
            cached?.takeIf { it.sha256 == hash }?.let { runtime ->
                if (runtime.dexBuffers.isEmpty()) {
                    throw MihonApkValidationException("CopyManga 扩展内存缓存无效，请重新导入。")
                }
                return runtime.source
            }
            cached = null
            val loaded = load(imported)
            cached = loaded
            return loaded.source
        }
    }

    fun invalidate() {
        synchronized(lock) {
            cached = null
        }
    }

    private fun load(imported: ImportedCopyMangaApk): CachedRuntime {
        MihonHostRuntime.install(MihonHostRuntime.requireApplication())
        val dexFiles = CopyMangaApkInspector.readDexFiles(imported.file)
        if (definingDexIndex(
                dexFiles,
                CopyMangaApkInspector.COPY_MANGA_CLASS_DESCRIPTOR
            ) == null
        ) {
            throw MihonApkValidationException("APK 的 DEX class_def 中不包含 CopyManga 扩展类。")
        }
        // ART 的 DexFile 直接引用 direct buffer 的原生内存，旧版本不会保留 Java 侧引用；
        // buffer 必须随 ClassLoader 一起缓存，否则 GC 后类查找会失败。
        val dexBuffers = dexFiles.map(::directDexBuffer)
        val loader = try {
            createClassLoader(dexBuffers)
        } catch (e: Exception) {
            throw classifyMihonLoadFailure(e)
        } catch (e: LinkageError) {
            throw classifyMihonLoadFailure(e)
        }
        val previous = Thread.currentThread().contextClassLoader
        Thread.currentThread().contextClassLoader = loader
        try {
            val type = loader.loadClass(COPY_MANGA_CLASS)
            val source = type.getDeclaredConstructor().newInstance() as? HttpSource
                ?: throw MihonApkValidationException("CopyManga 扩展未实现 Mihon Source 接口。")
            if (source.id != COPY_MANGA_EXTENSION_ID ||
                source.lang != "zh" ||
                !source.name.contains("拷贝漫画")
            ) {
                throw MihonApkValidationException("APK 中的 CopyManga 扩展标识不匹配。")
            }
            return CachedRuntime(
                sha256 = imported.inspection.sha256,
                source = source,
                classLoader = loader,
                dexBuffers = dexBuffers
            )
        } catch (e: MihonApkValidationException) {
            throw e
        } catch (e: Exception) {
            throw classifyMihonLoadFailure(e)
        } catch (e: LinkageError) {
            throw classifyMihonLoadFailure(e)
        } finally {
            Thread.currentThread().contextClassLoader = previous
        }
    }

    private fun createClassLoader(dexBuffers: List<ByteBuffer>): ClassLoader {
        require(dexBuffers.isNotEmpty())
        val parent = MihonApkRuntime::class.java.classLoader
        if (dexBuffers.size == 1) {
            return InMemoryDexClassLoader(dexBuffers.single(), parent)
        }
        if (!supportsMultiDexLoading(Build.VERSION.SDK_INT)) {
            throw MihonApkValidationException(
                "当前 Android API ${Build.VERSION.SDK_INT} 不支持多 DEX 的 Mihon 扩展 APK（需要 API 27+）。"
            )
        }
        val constructor = try {
            InMemoryDexClassLoader::class.java.getConstructor(
                Array<ByteBuffer>::class.java,
                ClassLoader::class.java
            )
        } catch (e: NoSuchMethodException) {
            throw MihonApkValidationException(
                "当前 Android 版本不支持加载多 DEX 的 Mihon 扩展 APK。"
            )
        }
        return try {
            constructor.newInstance(dexBuffers.toTypedArray(), parent) as ClassLoader
        } catch (e: InvocationTargetException) {
            throw classifyMihonLoadFailure(e)
        } catch (e: ReflectiveOperationException) {
            throw MihonApkValidationException(
                "无法创建多 DEX 内存类加载器：${e.message ?: "反射失败"}"
            )
        }
    }
}
