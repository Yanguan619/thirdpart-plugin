package com.dsh.vbz.plugin.kuaikan

import kotlinx.serialization.json.Json

/**
 * 快看漫画公开响应的解析层。解析逻辑与网络、界面分离，便于单元测试。
 * 所有未知字段都会被忽略，目录只解析官方返回的元数据。
 */
object KuaikanParser {
    private const val SEARCH_LABEL = "搜索"
    private const val CATALOG_LABEL = "作品详情"

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    fun parseSuggest(raw: String): List<KuaikanSearchHit> {
        val response = try {
            json.decodeFromString(KuaikanSearchResponse.serializer(), raw)
        } catch (_: Exception) {
            throw KuaikanParseException(KuaikanErrors.dataFormat(SEARCH_LABEL))
        }
        if (response.code != 200) {
            throw KuaikanParseException(
                KuaikanErrors.apiCode(SEARCH_LABEL, response.code, response.message)
            )
        }
        return response.hits
            .asSequence()
            .filter { it.topicId > 0L && it.title.isNotBlank() }
            .map {
                it.copy(
                    title = it.title.trim(),
                    coverImageUrl = it.coverImageUrl?.trim()?.takeIf { url -> url.isNotEmpty() },
                    author = it.author?.trim()?.takeIf { author -> author.isNotEmpty() }
                )
            }
            .distinctBy { it.topicId }
            .take(MAX_SUGGESTIONS)
            .toList()
    }

    fun parseCatalog(raw: String): KuaikanCatalog {
        val response = try {
            json.decodeFromString(KuaikanCatalogResponse.serializer(), raw)
        } catch (_: Exception) {
            throw KuaikanParseException(KuaikanErrors.dataFormat(CATALOG_LABEL))
        }
        if (response.code != 200) {
            throw KuaikanParseException(
                KuaikanErrors.apiCode(CATALOG_LABEL, response.code, response.message)
            )
        }
        val data = response.data
            ?: throw KuaikanParseException(KuaikanErrors.missingData(CATALOG_LABEL))
        val topic = data.topicBasicInfo
        if (topic.id <= 0L || topic.title.isBlank()) {
            throw KuaikanParseException(KuaikanErrors.missingData(CATALOG_LABEL))
        }
        val episodes = data.comicList
            .asSequence()
            .filter { it.id > 0L && it.title.isNotBlank() }
            .map {
                it.copy(
                    title = it.title.trim(),
                    coverImageUrl = it.coverImageUrl.trim()
                )
            }
            .distinctBy { it.id }
            .toList()
        val seasons = data.seasonInfo
            .filter { it.title.isNotBlank() }
            .sortedBy { it.seasonIndex }
            .map { it.copy(title = it.title.trim()) }
        return KuaikanCatalog(
            topic = topic.copy(
                title = topic.title.trim(),
                description = topic.description.trim(),
                coverImageUrl = topic.coverImageUrl.trim(),
                signingStatus = topic.signingStatus.trim(),
                catalogUpdateRemind = topic.catalogUpdateRemind.trim(),
                updateRemind = topic.updateRemind.trim()
            ),
            episodes = episodes,
            seasons = seasons,
            totalPage = data.totalPage.coerceAtLeast(0),
            currentPage = data.currentPage.coerceAtLeast(0)
        )
    }

    private const val MAX_SUGGESTIONS = 8
}
