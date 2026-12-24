package com.dsh.vbz.plugin.douyin

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

data class DouyinSelectionProgress(
    val processed: Int,
    val total: Int,
    val selected: Int,
)

class DouyinSelectionException(message: String) : Exception(message)

/**
 * 调用用户配置的 OpenAI 兼容 `/chat/completions` 多模态接口完成封面筛选。
 * 不依赖外部 Python/DSH：请求、重试、缺失补问与结果选择逻辑都在应用内完成。
 */
class DouyinSelectionClient(
    private val transport: DouyinHttpTransport,
    private val sleep: suspend (Long) -> Unit = { delay(it) },
) {
    suspend fun select(
        posts: List<DouyinPost>,
        coverDataUrl: suspend (Int) -> String,
        config: DouyinProviderConfig,
        indicesFilter: Set<Int>? = null,
        excluded: Set<Int> = emptySet(),
        included: Set<Int> = emptySet(),
        batchSize: Int = DouyinSelection.BATCH_SIZE,
        onProgress: (DouyinSelectionProgress) -> Unit = {},
    ): DouyinSelectionResult {
        if (posts.isEmpty()) throw DouyinSelectionException("no posts available for selection")
        if (!config.isComplete) throw DouyinSelectionException("provider config incomplete")
        val total = posts.size
        val allowed = indicesFilter?.filterTo(sortedSetOf()) { it in 1..total }
        val allIndices = allowed?.toList() ?: (1..total).toList()
        if (allIndices.isEmpty()) throw DouyinSelectionException("no works selected for filtering")

        val decisions = LinkedHashMap<Int, DouyinDecision>()
        val rawResponses = ArrayList<String>()
        val batches = DouyinSelection.batchIndices(allIndices, batchSize)
        for ((batchNo, batchIndices) in batches.withIndex()) {
            val (parsedBatch, raw) = askModel(config, posts, coverDataUrl, batchIndices)
            rawResponses.add(raw)
            val byIndex = LinkedHashMap<Int, DouyinDecision>()
            for (item in parsedBatch) {
                if (item.index !in 1..total) continue
                if (allowed != null && item.index !in allowed) continue
                byIndex[item.index] = item
            }
            for (idx in batchIndices) {
                if (idx !in byIndex) {
                    val (single, rawSingle) = askModel(config, posts, coverDataUrl, listOf(idx))
                    rawResponses.add(rawSingle)
                    single.firstOrNull { it.index == idx }?.let { byIndex[idx] = it }
                }
                val decision = byIndex[idx]
                    ?: throw DouyinSelectionException("model did not return a decision for work #$idx")
                decisions[idx] = decision
            }
            val processed = minOf((batchNo + 1) * batchSize.coerceAtLeast(1), allIndices.size)
            onProgress(
                DouyinSelectionProgress(
                    processed = processed,
                    total = allIndices.size,
                    selected = decisions.values.count { it.select },
                )
            )
        }

        val selected = DouyinSelection.selectedIndices(
            decisions = decisions.values.toList(),
            total = total,
            excluded = excluded,
            included = included,
            indicesFilter = allowed,
        )
        return DouyinSelectionResult(
            selectedIndices = selected,
            decisions = decisions.values.sortedBy { it.index },
            total = total,
            rawResponses = rawResponses,
            model = config.model,
        )
    }

    private suspend fun askModel(
        config: DouyinProviderConfig,
        posts: List<DouyinPost>,
        coverDataUrl: suspend (Int) -> String,
        indices: List<Int>,
    ): Pair<List<DouyinDecision>, String> {
        val content = buildJsonArray {
            add(
                buildJsonObject {
                    put("type", "text")
                    put("text", DouyinSelection.PREFERENCE_TEXT)
                }
            )
            for (idx in indices) {
                val post = posts.getOrNull(idx - 1)
                    ?: throw DouyinSelectionException("work index out of range: #$idx")
                val desc = DouyinSelection.compactDescription(post.desc)
                val kind = if (post.isImagePost) "图片" else "视频"
                add(
                    buildJsonObject {
                        put("type", "text")
                        put("text", "\n作品 #$idx（类型：$kind），描述：$desc")
                    }
                )
                val cover = coverDataUrl(idx)
                if (cover.isBlank()) throw DouyinSelectionException("missing cover for work #$idx")
                add(
                    buildJsonObject {
                        put("type", "image_url")
                        put("image_url", buildJsonObject { put("url", cover) })
                    }
                )
            }
        }
        val payload = buildJsonObject {
            put("model", config.model)
            put(
                "messages",
                buildJsonArray {
                    add(
                        buildJsonObject {
                            put("role", "user")
                            put("content", content)
                        }
                    )
                }
            )
            put("max_tokens", DouyinSelection.MAX_TOKENS)
            put("reasoning_effort", "low")
        }
        val headers = mapOf(
            "Authorization" to "Bearer ${config.apiKey}",
            "Content-Type" to "application/json",
        )
        val bodyText = payload.toString()
        var lastError: String = "unknown"
        for (attempt in 0 until 3) {
            try {
                val response = transport.postJson(
                    url = config.chatCompletionsUrl,
                    headers = headers,
                    body = bodyText,
                    timeoutSeconds = 240,
                )
                if (response.code in setOf(429, 500, 502, 503, 504)) {
                    lastError = "HTTP ${response.code}"
                    if (attempt < 2) sleep(2000L * (attempt + 1))
                    continue
                }
                if (response.code !in 200..299) {
                    lastError = "HTTP ${response.code}"
                    if (attempt < 2) {
                        sleep(2000L * (attempt + 1))
                        continue
                    }
                    break
                }
                val text = DouyinSelection.extractMessageContent(response.body.decodeToString())
                    ?: throw IllegalArgumentException("model returned no content (probably reasoning/token limit)")
                return DouyinSelection.parseDecisions(text) to text
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                if (attempt < 2) sleep(2000L * (attempt + 1))
            }
        }
        throw DouyinSelectionException("model request failed for works $indices: $lastError")
    }
}

/** 序列化 `selected_works.json`，字段布局对齐 `auto_select.py`。 */
fun buildSelectionJson(result: DouyinSelectionResult): String {
    val payload = buildJsonObject {
        put("selected_indices", JsonArray(result.selectedIndices.map { JsonPrimitive(it) }))
        put(
            "auto_selection",
            buildJsonObject {
                put("model", result.model)
                put("created_at", java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()))
                put("criteria_version", 1)
                put("total", result.total)
                put("selected", result.selectedIndices.size)
                put("excluded_overrides", JsonArray(emptyList()))
                put("included_overrides", JsonArray(emptyList()))
                put(
                    "decisions",
                    JsonArray(
                        result.decisions.map { decision ->
                            buildJsonObject {
                                put("index", decision.index)
                                put("select", decision.select)
                                put("reason", decision.reason)
                                put(
                                    "tags",
                                    JsonArray(decision.tags.map { JsonPrimitive(it) }),
                                )
                            }
                        }
                    )
                )
                put(
                    "raw_responses",
                    JsonArray(result.rawResponses.map { JsonPrimitive(it) }),
                )
            }
        )
    }
    return JsonObject(payload).toString()
}
