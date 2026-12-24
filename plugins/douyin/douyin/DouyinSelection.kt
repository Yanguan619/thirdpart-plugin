package com.dsh.vbz.plugin.douyin

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

data class DouyinDecision(
    val index: Int,
    val select: Boolean,
    val reason: String,
    val tags: List<String>,
)

data class DouyinSelectionResult(
    val selectedIndices: List<Int>,
    val decisions: List<DouyinDecision>,
    val total: Int,
    val rawResponses: List<String>,
    val model: String,
)

/**
 * 视觉筛选的内置 skill 与纯逻辑，规则对齐 `douyin-profile-batch/tools/auto_select.py`。
 */
object DouyinSelection {
    const val BATCH_SIZE = 4
    const val MAX_DESC_LENGTH = 160
    const val MAX_TOKENS = 1800

    /** 内置筛选 skill：用户偏好与输出契约。 */
    const val PREFERENCE_TEXT =
        "你是抖音主页作品筛选助手。请按用户偏好判断以下每个作品是否下载。\n" +
            "用户偏好：有设计感的露肤穿搭；优先肩颈、锁骨、胸口、腰腹、大腿露出（深V、方领、大圆领、露肩、挂脖、抹胸、吊带、短上衣、短裙短裤、开衩裙）；版型修身收腰、材质有看点；妆造完整、画面精致上镜；气质偏清冷甜美、复古、轻熟、甜酷、新中式。排除高领长袖长裙、厚外套、披肩、围巾、宽松卫衣、普通T恤、居家通勤基础款、纯脸部特写、看不出服装设计、局部小镂空被厚重外层压住。人物若像未成年人或明显性暗示必须排除。\n" +
            "对每个作品只看提供的封面图；图片帖和视频帖同等看封面。\n" +
            "只输出 JSON 数组，每个元素：{\"index\":编号整数,\"select\":true或false,\"reason\":\"简短中文原因\",\"tags\":[\"服装特征\"]}。不要输出任何其他文字。"

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val codeFenceRegex = Regex("^```(?:json)?\\s*|\\s*```$", RegexOption.IGNORE_CASE)
    private val whitespaceRegex = Regex("\\s+")

    fun compactDescription(desc: String): String =
        whitespaceRegex.replace(desc, " ").trim().take(MAX_DESC_LENGTH)

    /** 从 `/chat/completions` 响应中取出 `choices[0].message.content`。 */
    fun extractMessageContent(responseBody: String): String? {
        val root = runCatching { json.parseToJsonElement(responseBody) }.getOrNull() as? JsonObject
            ?: return null
        val choices = root["choices"] as? JsonArray ?: return null
        val first = choices.firstOrNull() as? JsonObject ?: return null
        val message = first["message"] as? JsonObject ?: return null
        val content = message["content"] as? JsonPrimitive ?: return null
        if (!content.isString) return null
        return content.content.takeIf { it.isNotBlank() }
    }

    fun parseDecisions(text: String): List<DouyinDecision> {
        if (text.isBlank()) throw IllegalArgumentException("empty model response")
        val cleaned = codeFenceRegex.replace(text.trim(), "").trim()
        val direct = runCatching { json.parseToJsonElement(cleaned) }.getOrNull()
        val objects = decisionsFromElement(direct)
        if (objects != null) return objects.mapNotNull(::parseDecision)

        val candidates = ArrayList<JsonObject>()
        for (start in cleaned.indices) {
            if (cleaned[start] != '[') continue
            val end = matchingBracket(cleaned, start) ?: continue
            val parsed = runCatching {
                json.parseToJsonElement(cleaned.substring(start, end + 1))
            }.getOrNull() as? JsonArray ?: continue
            parsed.mapNotNullTo(candidates) { it as? JsonObject }
        }
        if (candidates.isNotEmpty()) return candidates.mapNotNull(::parseDecision)
        throw IllegalArgumentException("cannot parse model response: ${cleaned.take(300)}")
    }

    fun selectedIndices(
        decisions: List<DouyinDecision>,
        total: Int,
        excluded: Set<Int> = emptySet(),
        included: Set<Int> = emptySet(),
        indicesFilter: Set<Int>? = null,
    ): List<Int> {
        val selected = sortedSetOf<Int>()
        for (decision in decisions) {
            if (decision.index !in 1..total) continue
            if (indicesFilter != null && decision.index !in indicesFilter) continue
            if (decision.select && decision.index !in excluded) selected.add(decision.index)
        }
        for (idx in included) {
            if (idx in 1..total && (indicesFilter == null || idx in indicesFilter)) selected.add(idx)
        }
        return selected.toList()
    }

    fun batchIndices(indices: List<Int>, batchSize: Int = BATCH_SIZE): List<List<Int>> {
        val size = batchSize.coerceAtLeast(1)
        return indices.chunked(size)
    }

    private fun decisionsFromElement(element: JsonElement?): List<JsonObject>? {
        if (element is JsonArray) return element.mapNotNull { it as? JsonObject }
        if (element is JsonObject) {
            val list = (element["works"] ?: element["results"] ?: element["items"]) as? JsonArray
                ?: return null
            return list.mapNotNull { it as? JsonObject }
        }
        return null
    }

    private fun parseDecision(obj: JsonObject): DouyinDecision? {
        val indexPrimitive = obj["index"] as? JsonPrimitive ?: return null
        val index = indexPrimitive.intOrNull ?: indexPrimitive.content.trim().toIntOrNull() ?: return null
        val select = (obj["select"] as? JsonPrimitive)?.let { primitive ->
            primitive.booleanOrNull ?: when (primitive.content.trim().lowercase()) {
                "true", "1", "yes" -> true
                "false", "0", "no" -> false
                else -> null
            }
        } ?: false
        val reason = (obj["reason"] as? JsonPrimitive)?.content.orEmpty()
        val tags = (obj["tags"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.takeIf { tag -> tag.isString }?.content }
            ?.filter { it.isNotBlank() }
            .orEmpty()
        return DouyinDecision(index = index, select = select, reason = reason, tags = tags)
    }

    private fun matchingBracket(text: String, start: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '[' -> depth += 1
                ']' -> {
                    depth -= 1
                    if (depth == 0) return i
                }
            }
        }
        return null
    }
}
