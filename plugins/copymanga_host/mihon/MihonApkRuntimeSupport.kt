package com.dsh.vbz.plugin.mihon

import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.util.Collections
import java.util.IdentityHashMap

internal fun directDexBuffer(bytes: ByteArray): ByteBuffer =
    ByteBuffer.allocateDirect(bytes.size).apply {
        put(bytes)
        flip()
    }

internal fun supportsMultiDexLoading(sdkInt: Int): Boolean = sdkInt >= 27

internal fun definingDexIndex(
    dexFiles: List<ByteArray>,
    classDescriptor: String
): Int? {
    var found: Int? = null
    dexFiles.forEachIndexed { index, dex ->
        if (CopyMangaApkInspector.dexDefinesClass(dex, classDescriptor) && found == null) {
            found = index
        }
    }
    return found
}

internal fun classifyMihonLoadFailure(error: Throwable): MihonApkValidationException {
    if (error is MihonApkValidationException) return error
    if (error is InvocationTargetException) {
        val target = error.targetException ?: error
        return when (target) {
            is LinkageError -> MihonApkValidationException(
                "APK 使用的 Mihon API 超出当前兼容层范围：${target.message ?: "类链接失败"}"
            )

            is SecurityException -> MihonApkValidationException("系统拒绝加载该 APK 的 DEX。")
            else -> MihonApkValidationException(
                "CopyManga 扩展初始化失败：${target.message ?: target.javaClass.simpleName}"
            )
        }
    }
    if (error is ClassNotFoundException) {
        val linkage = findLinkageFailure(error)
        if (linkage != null) {
            val detail = linkage.message?.trim()?.takeIf { it.isNotEmpty() }
                ?: linkage.javaClass.simpleName
            return MihonApkValidationException(
                "宿主缺少或无法链接 Mihon 兼容类（release 混淆/裁剪或 API 不兼容）：$detail"
            )
        }
        return MihonApkValidationException(
            "APK 中未找到可用的 CopyManga 扩展入口：${error.message ?: "入口类无效"}"
        )
    }
    if (error is LinkageError) {
        return MihonApkValidationException(
            "APK 使用的 Mihon API 超出当前兼容层范围：${error.message ?: "类链接失败"}"
        )
    }
    if (error is SecurityException) {
        return MihonApkValidationException("系统拒绝加载该 APK 的 DEX。")
    }
    if (error is IOException) {
        return MihonApkValidationException(
            "APK 的 DEX 加载失败：${error.message ?: "无法读取"}"
        )
    }
    if (error is IllegalArgumentException) {
        return MihonApkValidationException(
            "APK 的 DEX 参数无效：${error.message ?: "无法加载"}"
        )
    }
    if (error is ReflectiveOperationException) {
        return MihonApkValidationException(
            "APK 中未找到可用的 CopyManga 扩展入口：${error.message ?: "入口类无效"}"
        )
    }
    return MihonApkValidationException(
        "CopyManga 扩展加载失败：${error.message ?: error.javaClass.simpleName}"
    )
}

private fun findLinkageFailure(error: Throwable): LinkageError? {
    val map = IdentityHashMap<Throwable, Boolean>()
    val seen: MutableSet<Throwable> = Collections.newSetFromMap(map)
    return findLinkageFailure(error, seen)
}

private fun findLinkageFailure(
    error: Throwable,
    seen: MutableSet<Throwable>
): LinkageError? {
    if (!seen.add(error)) return null
    if (error is LinkageError) return error
    error.suppressed.forEach { suppressed ->
        findLinkageFailure(suppressed, seen)?.let { return it }
    }
    error.cause?.let { cause ->
        findLinkageFailure(cause, seen)?.let { return it }
    }
    return null
}
