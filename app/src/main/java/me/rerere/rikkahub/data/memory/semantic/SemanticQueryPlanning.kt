package me.rerere.rikkahub.data.memory.semantic

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.*
import me.rerere.ai.ui.UIMessage

/** 查询重写结果：queries 供多路粗检索，intent 供精排（HTTP Rerank / Decision Rerank）理解当前场景。 */
data class SemanticQueryPlan(
    val queries: List<String> = emptyList(),
    val status: String,
    val intent: String = "",
)

/** 独立于原启发式 query 的重写上下文：近期按角色排列的多轮对话 + 历史摘要 + 长期状态快照 + 双“我”身份映射。 */
internal data class SemanticQueryRewriteContext(
    val turns: List<SemanticRewriteTurn>,
    val historySummary: String = "",
    val stateSnapshot: String = "",
    val currentUserMessage: String = "",
    val identity: SemanticRpIdentity = SemanticRpIdentity(),
)

internal const val MAX_REWRITE_QUERIES = 4
internal const val MAX_REWRITE_INTENT_CHARS = 360
internal const val MAX_REWRITE_QUERY_CHARS = 220

private val THINK_BLOCK_REGEX = Regex("<think(?:ing)?\\b[\\s\\S]*?</think(?:ing)?>", RegexOption.IGNORE_CASE)
private val FENCE_OPEN_REGEX = Regex("^```[a-zA-Z0-9_-]*\\s*")
private val FENCE_CLOSE_REGEX = Regex("\\s*```$")
private val LINE_PREFIX_REGEX = Regex("^\\s*(?:[-*•]\\s*)?(?:\\d+[.)、]\\s*)?")
private val INTENT_LINE_REGEX = Regex("^INTENT\\s*[:：]\\s*(.+)$", RegexOption.IGNORE_CASE)
private val QUERY_LINE_REGEX = Regex("^Q\\s*\\d*\\s*[:：]\\s*(.+)$", RegexOption.IGNORE_CASE)
private val EMPTY_QUERY_SENTINELS = setOf("none", "null", "n/a", "无", "无需", "不需要", "无须检索")

/**
 * 构造发送给重写模型的消息序列：
 * - 首条唯一 system：系统指令 + 身份映射（含可选对方 Persona）+ 可选历史摘要 + 可选长期状态快照；
 * - 末条唯一 user：带明确说话人前缀的近期对话剧本 + 收尾输出要求。
 * 既避免连续两条 user 消息导致渠道报错，也彻底消除“双方都自称‘我’”在裸 user/assistant 轮次下的人称粘连与误续写。
 */
internal fun buildSemanticQueryRewriteMessages(
    context: SemanticQueryRewriteContext,
    systemPrompt: String,
    tailPrompt: String,
): List<UIMessage> {
    val identity = context.identity
    val mapping = identity.mappingBlock(includePersona = true, maxPersonaChars = 500)
    val history = semanticContextExcerpt(context.historySummary.trim(), 3500)
    val state = semanticContextExcerpt(context.stateSnapshot.trim(), 3500)
    val systemBody = buildString {
        append(systemPrompt.trim())
        if (mapping.isNotBlank()) {
            append("\n\n")
            append(mapping)
        }
        if (history.isNotBlank()) {
            append("\n\n[历史剧情摘要（当前窗口之前的前情线索）]\n")
            append(history)
        }
        if (state.isNotBlank()) {
            append("\n\n[已确认的长期剧情状态快照（含已滚出近期窗口的物品/场景/人物/未结计划，供解析模糊指代）]\n")
            append(state)
        }
    }
    val assistantSpeaker = if (identity.characterName.isNotBlank()) "${identity.characterName}（当前扮演角色）" else "当前扮演角色"
    val userSpeaker = if (identity.userName.isNotBlank()) "${identity.userName}（对方角色）" else "对方角色"
    val transcript = context.turns.mapNotNull { turn ->
        val text = turn.text.trim()
        if (text.isBlank()) return@mapNotNull null
        val speaker = if (turn.role == "assistant") assistantSpeaker else userSpeaker
        "$speaker：$text"
    }.joinToString("\n\n")
    val userBody = buildString {
        if (transcript.isNotBlank()) {
            appendLine("[近期对话（按时间先后排列，每段前缀已标明真实说话人，双方正文中均可能自称“我”）]")
            appendLine(transcript)
            appendLine()
        }
        append(tailPrompt.trim())
    }
    return listOf(UIMessage.system(systemBody), UIMessage.user(userBody))
}

private fun sanitizeRewriteText(raw: String, maxChars: Int): String = raw
    .trim()
    .trim('"', '\'', '“', '”', '‘', '’', '`')
    .replace(Regex("\\s+"), " ")
    .trim()
    .take(maxChars)

/**
 * 容错解析查询重写输出：
 * 1. 先剥离 <think>/<thinking> 思维链与 Markdown 代码围栏，避免小模型输出思考块或代码块导致整次报废；
 * 2. 优先按柏宝书行协议解析 `INTENT:` 与最多 4 条 `Q:`，单条超限或重复只跳过该条，不作废其余有效条；
 * 3. 若未命中行协议，兼容回退解析 JSON（支持 `{"intent":"...","queries":["..."]}` 或对象数组）。
 */
internal fun parseSemanticQueryPlan(text: String, currentQuery: String = ""): SemanticQueryPlan {
    if (text.length > 24_000) return SemanticQueryPlan(status = "invalid")
    val cleaned = text
        .replace("\r\n", "\n")
        .replace('\r', '\n')
        .replace(THINK_BLOCK_REGEX, "")
        .trim()
        .replace(FENCE_OPEN_REGEX, "")
        .replace(FENCE_CLOSE_REGEX, "")
        .trim()
    if (cleaned.isBlank()) return SemanticQueryPlan(status = "invalid")

    val currentTrimmed = currentQuery.trim()
    var intent = ""
    val queries = mutableListOf<String>()
    val seen = mutableSetOf<String>()
    var sawExplicitEmpty = false

    fun addQuery(raw: String) {
        if (queries.size >= MAX_REWRITE_QUERIES) return
        val normalized = sanitizeRewriteText(raw, MAX_REWRITE_QUERY_CHARS)
        if (normalized.isBlank()) return
        if (normalized.lowercase() in EMPTY_QUERY_SENTINELS) {
            sawExplicitEmpty = true
            return
        }
        if (currentTrimmed.isNotEmpty() && normalized == currentTrimmed) return
        if (seen.add(normalized.lowercase())) queries += normalized
    }

    // 1. 优先行协议（INTENT: / Q:）
    for (rawLine in cleaned.lineSequence()) {
        val line = rawLine.replace(LINE_PREFIX_REGEX, "").trim()
        if (line.isBlank()) continue
        INTENT_LINE_REGEX.matchEntire(line)?.let { match ->
            val candidate = sanitizeRewriteText(match.groupValues[1], MAX_REWRITE_INTENT_CHARS)
            if (candidate.isNotBlank() && candidate.lowercase() !in EMPTY_QUERY_SENTINELS) intent = candidate
            continue
        }
        QUERY_LINE_REGEX.matchEntire(line)?.let { match ->
            addQuery(match.groupValues[1])
        }
    }

    // 2. JSON 兼容回退（模型偶尔输出 JSON 时仍可挽救）
    if (intent.isBlank() && queries.isEmpty() && !sawExplicitEmpty && cleaned.startsWith("{")) {
        val root = runCatching { Json.parseToJsonElement(cleaned) as? JsonObject }.getOrNull()
        if (root != null) {
            (root["intent"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.let {
                val candidate = sanitizeRewriteText(it, MAX_REWRITE_INTENT_CHARS)
                if (candidate.isNotBlank() && candidate.lowercase() !in EMPTY_QUERY_SENTINELS) intent = candidate
            }
            val array = root["queries"] as? JsonArray
            if (array != null) {
                if (array.isEmpty()) sawExplicitEmpty = true
                for (item in array) {
                    val value = when (item) {
                        is JsonPrimitive -> item.takeIf { it.isString }?.content
                        is JsonObject -> (item["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                        else -> null
                    }
                    if (value != null) addQuery(value)
                }
            }
        }
    }

    return when {
        queries.isNotEmpty() || intent.isNotBlank() -> SemanticQueryPlan(queries, "success", intent)
        sawExplicitEmpty -> SemanticQueryPlan(emptyList(), "empty", "")
        else -> SemanticQueryPlan(emptyList(), "invalid", "")
    }
}

internal data class SemanticPlannedCandidates(
    val hits: List<SemanticRankHit>,
    val baselineCandidateIds: List<String>,
    val plannedCandidateIds: List<String>,
)

/** 原融合序每两条插一条扩展独有候选，扩展间轮转；不保证旧 TopK 全部保留。 */
internal fun mergeSemanticPlannedCandidates(
    baseline: List<SemanticRankHit>, planned: List<List<SemanticRankHit>>,
): SemanticPlannedCandidates {
    val baselineIds = baseline.map { it.id }.toSet()
    val seen = baselineIds.toMutableSet()
    val routes = planned.map { route -> route.filter { it.id !in baselineIds }.iterator() }
    val additions = mutableListOf<SemanticRankHit>()
    do {
        var progressed = false
        routes.forEach { route ->
            while (route.hasNext()) {
                val next = route.next()
                progressed = true
                if (seen.add(next.id)) {
                    additions += next
                    break
                }
            }
        }
    } while (progressed)
    if (additions.isEmpty()) return SemanticPlannedCandidates(baseline, baseline.map { it.id }, emptyList())
    val merged = mutableListOf<SemanticRankHit>()
    var original = 0
    var extra = 0
    while (original < baseline.size || extra < additions.size) {
        repeat(2) { if (original < baseline.size) merged += baseline[original++] }
        if (extra < additions.size) merged += additions[extra++]
    }
    // 原分数跨查询不可比；MMR 仍负责去重，但相关性使用与融合序一致的有界排名分。
    return SemanticPlannedCandidates(
        merged.mapIndexed { index, hit -> hit.copy(score = 1.0 - index.toDouble() / merged.size) },
        baseline.map { it.id }, additions.map { it.id },
    )
}

internal data class SemanticPlannedBatch<T>(val value: T, val plannedFailed: Boolean)

/** 扩展 batch 失败恢复原 batch；外部取消不能触发第二次请求。 */
internal suspend fun <T> requestSemanticPlannedBatch(
    baseline: List<String>, planned: List<String>, request: suspend (List<String>) -> T,
): SemanticPlannedBatch<T> {
    if (planned.isEmpty()) return SemanticPlannedBatch(request(baseline), false)
    return try {
        SemanticPlannedBatch(request(baseline + planned), false)
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (_: Exception) {
        SemanticPlannedBatch(request(baseline), true)
    }
}
