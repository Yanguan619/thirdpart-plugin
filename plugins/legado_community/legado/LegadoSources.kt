package com.dsh.vbz.plugin.legado

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * 用户主动导入的 Legado 社区书源的本地注册表。
 *
 * - 只保存在应用私有 `filesDir/legado/sources.json`，不写入备份格式；
 * - 原始 JSON 经 [LegadoBookSourceParser] 校验后才入库；
 * - 导入/启用/删除都通过同步方法完成，来源实例由 [com.dsh.vbz.source.AppSources] 动态追加，
 *   不改变 [com.dsh.vbz.plugin.registry.PluginRegistry] 既有插件顺序。
 */
object LegadoSources {
    private val json = Json { ignoreUnknownKeys = true }
    private var storeFile: File? = null
    private var items: List<LegadoBookSource> = emptyList()

    @Synchronized
    fun init(context: Context) {
        val dir = File(context.filesDir, "legado").apply { mkdirs() }
        storeFile = File(dir, "sources.json")
        items = loadFrom(storeFile)
    }

    @Synchronized
    fun all(): List<LegadoBookSource> = items

    @Synchronized
    fun enabledSources(): List<LegadoBookSource> = items.filter { it.enabled }

    @Synchronized
    fun isEnabled(sourceId: String): Boolean = items.any { it.sourceId == sourceId && it.enabled }

    @Synchronized
    fun import(sourceJson: String): LegadoImportResult {
        return when (val parsed = LegadoBookSourceParser.parse(sourceJson)) {
            is LegadoImportResult.Failure -> parsed
            is LegadoImportResult.Success -> {
                val byId = LinkedHashMap<String, LegadoBookSource>()
                items.forEach { byId[it.sourceId] = it }
                parsed.sources.forEach { byId[it.sourceId] = it }
                items = byId.values.toList()
                save()
                parsed
            }
        }
    }

    @Synchronized
    fun setEnabled(sourceId: String, enabled: Boolean) {
        items = items.map { source ->
            if (source.sourceId == sourceId) source.copy(enabled = enabled) else source
        }
        save()
    }

    @Synchronized
    fun delete(sourceId: String) {
        items = items.filterNot { it.sourceId == sourceId }
        save()
    }

    /** 仅测试使用：替换内存列表，不触碰磁盘。 */
    @Synchronized
    internal fun replaceForTest(sources: List<LegadoBookSource>) {
        items = sources
    }

    @Synchronized
    internal fun clearForTest() {
        items = emptyList()
        storeFile = null
    }

    private fun save() {
        val file = storeFile ?: return
        runCatching {
            val array = JsonArray(items.map(::toJson))
            file.parentFile?.mkdirs()
            file.writeText(json.encodeToString(JsonArray.serializer(), array), Charsets.UTF_8)
        }
    }

    private fun loadFrom(file: File?): List<LegadoBookSource> {
        if (file == null || !file.exists()) return emptyList()
        return runCatching {
            when (val result = LegadoBookSourceParser.parse(file.readText(Charsets.UTF_8))) {
                is LegadoImportResult.Success -> result.sources
                is LegadoImportResult.Failure -> emptyList()
            }
        }.getOrDefault(emptyList())
    }

    private fun toJson(source: LegadoBookSource): JsonObject = JsonObject(
        mapOf(
            "bookSourceUrl" to JsonPrimitive(source.bookSourceUrl),
            "bookSourceName" to JsonPrimitive(source.bookSourceName),
            "bookSourceGroup" to JsonPrimitive(source.bookSourceGroup),
            "bookSourceType" to JsonPrimitive(source.bookSourceType),
            "bookSourceComment" to JsonPrimitive(source.bookSourceComment),
            "enabled" to JsonPrimitive(source.enabled),
            "searchUrl" to JsonPrimitive(source.searchUrl),
            "exploreUrl" to JsonPrimitive(source.exploreUrl),
            "ruleSearch" to JsonObject(
                mapOf(
                    "bookList" to JsonPrimitive(source.ruleSearch.bookList),
                    "name" to JsonPrimitive(source.ruleSearch.name),
                    "author" to JsonPrimitive(source.ruleSearch.author),
                    "intro" to JsonPrimitive(source.ruleSearch.intro),
                    "kind" to JsonPrimitive(source.ruleSearch.kind),
                    "lastChapter" to JsonPrimitive(source.ruleSearch.lastChapter),
                    "coverUrl" to JsonPrimitive(source.ruleSearch.coverUrl),
                    "bookUrl" to JsonPrimitive(source.ruleSearch.bookUrl)
                )
            ),
            "ruleBookInfo" to JsonObject(
                mapOf(
                    "name" to JsonPrimitive(source.ruleBookInfo.name),
                    "author" to JsonPrimitive(source.ruleBookInfo.author),
                    "intro" to JsonPrimitive(source.ruleBookInfo.intro),
                    "kind" to JsonPrimitive(source.ruleBookInfo.kind),
                    "lastChapter" to JsonPrimitive(source.ruleBookInfo.lastChapter),
                    "coverUrl" to JsonPrimitive(source.ruleBookInfo.coverUrl),
                    "tocUrl" to JsonPrimitive(source.ruleBookInfo.tocUrl)
                )
            ),
            "ruleToc" to JsonObject(
                mapOf(
                    "chapterList" to JsonPrimitive(source.ruleToc.chapterList),
                    "chapterName" to JsonPrimitive(source.ruleToc.chapterName),
                    "chapterUrl" to JsonPrimitive(source.ruleToc.chapterUrl)
                )
            ),
            "ruleContent" to JsonObject(
                mapOf("content" to JsonPrimitive(source.ruleContent.content))
            ),
            "header" to JsonObject(source.headers.mapValues { JsonPrimitive(it.value) }),
            "customOrder" to JsonPrimitive(source.customOrder)
        )
    )
}
