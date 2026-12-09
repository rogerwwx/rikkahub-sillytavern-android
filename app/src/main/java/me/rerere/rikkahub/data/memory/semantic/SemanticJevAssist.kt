package me.rerere.rikkahub.data.memory.semantic

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import me.rerere.rikkahub.data.ai.jev.*
import me.rerere.ai.provider.RerankCallDiagnostics
import me.rerere.ai.provider.providers.openai.RerankHttpException
import java.util.Locale
import kotlin.math.roundToInt

class SemanticJevAssist(
    private val client: JevClient,
    private val repository: SemanticMemoryRepository,
    private val reranker: SemanticRerankClient? = null,
) {
    suspend fun configurationRevision(config: SemanticDreamSettings = SemanticDreamSettings()): String =
        config.rerankModelId?.let { reranker?.configurationRevision(it) ?: "reranker-unavailable" }
            ?: client.configurationRevision()

    /**
     * 召回重排：粗召回候选池按所选模型的相关性降序，取语义记忆设置的 topK 作为注入结果。
     *
     * 全部候选拿到分数后排序，沿用有限核心优先名额和 topK。任何一批缺答、非法值、
     * 超时或 HTTP 失败都返回原召回结果，同时记录原因；不判断草稿是否值得写入。
     */
    suspend fun rerankRecall(
        assistantId: String,
        conversationId: String,
        query: String,
        recentContext: String,
        settings: SemanticMemorySettings,
        result: SemanticRecallResult,
        rewrittenIntent: String = "",
        stateBrief: String = "",
        identity: SemanticRpIdentity = SemanticRpIdentity(),
    ): SemanticRecallResult {
        val config = settings.dream.normalized()
        if (!config.jevEnabled || !config.jevRecall) return result
        val normalized = settings.normalized()
        // 候选池在 N 内按查询权重保住主/辅助各自的路线头部，再按融合序补足；核心落在 N 之后也补进池，
        // 否则"相关核心优先名额"会因为重排而静默失效（上限 N + coreBudget）。
        val ranked = result.candidates.ifEmpty { result.hits }
        val fusionRankById = ranked.withIndex().associate { (index, hit) -> hit.memory.id to index + 1 }
        val head = selectPlannedRerankPool(ranked, config.jevCandidateCount,
            result.baselineCandidateIds, result.plannedCandidateIds, result.assistantWeight)
        val coreOutside = result.hits.filter { it.memory.isCore && head.none { h -> h.memory.id == it.memory.id } }
            .take(normalized.coreBudget)
        val pool = (head + coreOutside).distinctBy { it.memory.id }
        if (pool.isEmpty()) return result
        // position 只是池内请求序号（r<ID>）；诊断里的融合排名单独取自真实 candidates 顺序。
        val plannedIds = result.plannedCandidateIds.toSet()
        val items = pool.mapIndexed { index, hit ->
            RerankItem(hit, index, fusionRankById[hit.memory.id], hit.memory.id in plannedIds, identity)
        }
        val cleanIntent = rewrittenIntent.trim()
        val jevContext = semanticRerankContext(
            query, recentContext, stateBrief = stateBrief, rewrittenIntent = cleanIntent, identity = identity,
        )
        val httpQuery = if (cleanIntent.isNotBlank()) cleanIntent else jevContext
        val state = JevPrompts.memoryRerankState(jevContext)
        val dedicated = config.rerankModelId != null
        val backend = if (dedicated) "http" else "jev"
        val guidance = config.rerankInstruction.ifBlank { DEFAULT_SEMANTIC_RERANK_INSTRUCTION }
        val instruct = guidance.takeIf { config.rerankInstructionMode in setOf("instruct", "siliconflow") }
        val siliconFlowInstruction = config.rerankInstructionMode == "siliconflow"
        val started = System.nanoTime()
        val event = try { start(assistantId, conversationId, "recall_rerank") }
        catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { Log.w("SemanticJev", "无法记录重排诊断，使用基础召回"); return result }
        var model = "unconfigured"
        var failure: String? = null
        val batchDetails = mutableListOf<RerankBatchDiagnostic>()
        try {
            val selection = try {
                if (dedicated) requireNotNull(reranker) { "重排客户端未装配" }.select(requireNotNull(config.rerankModelId))
                    .also { model = it.model.modelId }
                else { model = client.modelVersion(); null }
            } catch (cancel: CancellationException) { throw cancel }
            catch (error: Exception) { failure = safeError(error); null }
            val (batches, skipped) = try {
                if (failure != null) emptyList<List<RerankItem>>() to 0
                else planRerankBatches(state, items, selection?.let { selected -> { batch ->
                    requireNotNull(reranker).requestBytes(selected.parameters(httpQuery, batch.map { it.text }, instruct, siliconFlowInstruction))
                } })
            } catch (error: Exception) { failure = safeError(error); emptyList<List<RerankItem>>() to 0 }
            if (failure == null) failure = if (batches.isEmpty()) "候选或检索上下文超出 64KB 请求体预算"
                else if (skipped > 0) "$skipped 条候选超出 64KB 请求体预算，未评分" else null
            val completed = if (batches.isEmpty()) true else withTimeoutOrNull(config.jevTimeoutMillis.toLong()) {
                for (batch in batches) {
                    if (failure != null) break
                    val questions = batch.associate { "r${it.position}" to it.question }
                    val diagnostic = RerankBatchDiagnostic(batch.size, batch.sumOf { it.hit.memory.content.length })
                    batchDetails += diagnostic
                    val batchStarted = System.nanoTime()
                    val response = try {
                        if (selection != null) {
                            val response = requireNotNull(reranker).rerank(selection,
                                selection.parameters(httpQuery, batch.map { it.text }, instruct, siliconFlowInstruction)) { diagnostic.httpRequest = it }
                            require(response.scores.size == batch.size && response.scores.all { it.isFinite() }) { "重排评分不完整或非法" }
                            batch.mapIndexed { index, item -> "r${item.position}" to response.scores[index] }.toMap()
                        } else client.judge(state, questions, 10000, 1) { diagnostic.request = it }.mapValues { it.value.score }
                    } catch (cancel: CancellationException) {
                        diagnostic.status = "cancelled"
                        throw cancel
                    } catch (error: Exception) {
                        failure = safeError(error)
                        emptyMap()
                    } finally {
                        diagnostic.elapsedMillis = (System.nanoTime() - batchStarted) / 1_000_000.0
                    }
                    if (response.size != questions.size) failure = failure ?: "批量缺答或非法答案"
                    diagnostic.status = if (failure == null) "success" else "failure"
                    batch.forEach { item ->
                        val score = response["r${item.position}"]
                        val maxScore = (item.question.criteria as JsonArray).lastIndex.toDouble()
                        if (score != null && score.isFinite() && (dedicated || score in 0.0..maxScore)) item.score = score
                    }
                }
                true
            }
            if (completed == null) {
                failure = failure ?: "请求预算耗尽"
                batchDetails.lastOrNull()?.status = "timeout"
            }
            if (failure == null && items.any { it.score == null }) failure = "部分候选未评分"
            // 全部候选都有分数才排序；否则保留融合顺序，绝不把部分分数混进最终排名。
            val ordered = if (failure == null)
                items.sortedWith(compareByDescending<RerankItem> { it.score ?: 0.0 }.thenBy { it.position })
            else items.sortedBy { it.position }
            val core = ordered.filter { it.hit.memory.isCore }.take(normalized.coreBudget)
            val hits = if (failure == null)
                (core + ordered).distinctBy { it.position }.take(normalized.topK).map { it.hit }
            else result.hits
            finishRerank(event, model, items, ordered, hits, failure, normalized, batchDetails, started,
                backend = backend, instructionMode = config.rerankInstructionMode,
                usedRewrittenIntent = cleanIntent.isNotBlank())
            return result.copy(hits = hits,
                filters = result.filters + ("jev_rerank_pool" to pool.size),
                durationNanos = result.durationNanos + System.nanoTime() - started,
                degraded = result.degraded + listOfNotNull(failure?.let { "${if (dedicated) "专用" else "Jev"} 重排回退：$it" }))
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                finishRerank(event, model, items, items, result.hits, "重排判断已取消", normalized,
                    batchDetails, started, cancelled = true, backend = backend, instructionMode = config.rerankInstructionMode,
                    usedRewrittenIntent = cleanIntent.isNotBlank())
            }
            throw cancel
        }
    }

    companion object {
        /** 原候选至少约 2/3，扩展独有候选约 1/3；不足互补，原内部仍保词法/向量/辅助头部。 */
        internal fun selectPlannedRerankPool(ranked: List<SemanticRecallHit>, count: Int,
            baselineCandidateIds: List<String>, plannedCandidateIds: List<String>,
            assistantWeight: Double = 0.0): List<SemanticRecallHit> {
            if (plannedCandidateIds.isEmpty()) return selectRerankPool(ranked, count, assistantWeight)
            val n = count.coerceIn(1, 100)
            if (n == 1) return ranked.take(1)
            val baselineIds = baselineCandidateIds.toSet()
            val plannedIds = plannedCandidateIds.toSet() - baselineIds
            val baseline = ranked.filter { it.memory.id in baselineIds }
            val planned = ranked.filter { it.memory.id in plannedIds }.distinctBy { it.memory.id }
            val plannedSlots = minOf(n / 3, planned.size)
            val baselineHead = selectRerankPool(baseline, n - plannedSlots, assistantWeight)
            val newHead = planned.take(n - baselineHead.size)
            val ids = (baselineHead + newHead).map { it.memory.id }.toSet()
            return ranked.filter { it.memory.id in ids }.distinctBy { it.memory.id }
        }

        /**
         * N 按查询权重四舍五入分配，混合查询各至少一槽；各查询再按向量 ceil/词法 floor 取头部。
         * 去重后按最终融合序补齐并输出；无辅助沿用原两路口径，纯承接只取辅助，N=1 沿用融合首条。
         */
        internal fun selectRerankPool(ranked: List<SemanticRecallHit>, count: Int,
            assistantWeight: Double = 0.0): List<SemanticRecallHit> {
            val n = count.coerceIn(1, 100)
            if (n == 1) return ranked.take(1)
            val weight = assistantWeight.takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: 0.0
            val assistantSlots = when (weight) {
                0.0 -> 0
                1.0 -> n
                else -> (n * weight).roundToInt().coerceIn(1, n - 1)
            }
            fun routeHeads(slots: Int, assistant: Boolean): List<SemanticRecallHit> {
                if (slots == 0) return emptyList()
                fun vectorRank(hit: SemanticRecallHit) =
                    if (assistant) hit.rank.assistantEvidence?.vectorRank else hit.rank.vectorRank
                fun lexicalRank(hit: SemanticRecallHit) =
                    if (assistant) hit.rank.assistantEvidence?.lexicalRank else hit.rank.lexicalRank
                val vector = ranked.filter { vectorRank(it) != null }
                    .sortedBy { vectorRank(it) }.take((slots + 1) / 2)
                val lexical = ranked.filter { lexicalRank(it) != null }
                    .sortedBy { lexicalRank(it) }.take(slots / 2)
                return vector + lexical
            }
            val eligible = if (weight == 1.0) ranked.filter { it.rank.assistantEvidence != null } else ranked
            val heads = routeHeads(n - assistantSlots, assistant = false) +
                routeHeads(assistantSlots, assistant = true)
            val ids = (heads + eligible).distinctBy { it.memory.id }.take(n).map { it.memory.id }.toSet()
            return eligible.filter { it.memory.id in ids }.distinctBy { it.memory.id }
        }
    }

    private suspend fun start(assistantId: String, conversationId: String, purpose: String): SemanticDiagnosticEvent {
        repository.recoverInterruptedDiagnostics()
        return SemanticDiagnosticEvent(assistantId = assistantId, conversationId = conversationId,
            operation = "jev", purpose = purpose).also {
            repository.dao.putEvent(it)
        }
    }

    /** 重排诊断：候选 id/分数/保留、批次数、耗时、分数分布与回退原因；不含正文。 */
    private suspend fun finishRerank(event: SemanticDiagnosticEvent, model: String, items: List<RerankItem>,
        ordered: List<RerankItem>, hits: List<SemanticRecallHit>, failure: String?,
        settings: SemanticMemorySettings, batches: List<RerankBatchDiagnostic>, started: Long,
        cancelled: Boolean = false, backend: String = "jev", instructionMode: String = "none",
        usedRewrittenIntent: Boolean = false) {
        val keptIds = hits.map { it.memory.id }.toSet()
        val finalRank = ordered.withIndex().associate { (index, item) -> item.hit.memory.id to index + 1 }
        val scores = items.mapNotNull { it.score }
        val details = buildJsonObject {
            put("mode", "rerank")
            put("backend", backend)
            put("usedRewrittenIntent", usedRewrittenIntent)
            if (backend == "http") put("instructionMode", instructionMode)
            put("model", model)
            put("candidates", items.size)
            put("batches", batches.size)
            put("batchDetails", JsonArray(batches.map { it.toJson() }))
            put("scored", scores.size)
            put("unscored", items.size - scores.size)
            put("topK", settings.topK)
            put("selected", hits.size)
            put("baselinePoolIds", JsonArray(items.filterNot { it.planned }.map { JsonPrimitive(it.hit.memory.id) }))
            put("plannedPoolIds", JsonArray(items.filter { it.planned }.map { JsonPrimitive(it.hit.memory.id) }))
            put("baselineSelectedIds", JsonArray(hits.filter { hit ->
                items.any { !it.planned && it.hit.memory.id == hit.memory.id }
            }.map { JsonPrimitive(it.memory.id) }))
            put("plannedSelectedIds", JsonArray(hits.filter { hit ->
                items.any { it.planned && it.hit.memory.id == hit.memory.id }
            }.map { JsonPrimitive(it.memory.id) }))
            if (backend == "jev") put("scoreMax", (items.first().question.criteria as JsonArray).lastIndex)
            put("elapsedMillis", (System.nanoTime() - started) / 1_000_000.0)
            put("scoreDistribution", scoreDistribution(scores, discrete = backend == "jev"))
            put("items", JsonArray(items.sortedBy { it.position }.map { item -> buildJsonObject {
                put("id", item.hit.memory.id)
                put("planned", item.planned)
                // 必须显式包成 JsonPrimitive：JsonObjectBuilder 的 map put 会返回旧值，elvis 会误判为 null。
                put("score", item.score?.let { JsonPrimitive(it) } ?: JsonNull)
                put("kept", item.hit.memory.id in keptIds)
                put("poolPosition", item.position + 1)
                put("fusionRank", item.fusionRank?.let(::JsonPrimitive) ?: JsonNull)
                put("finalRank", finalRank[item.hit.memory.id]?.let { JsonPrimitive(it) } ?: JsonNull)
                put("contentHash", semanticContentHash(item.hit.memory.content))
            } }))
            failure?.let { put("fallback", it) }
        }
        try {
            repository.dao.putEvent(event.copy(status = if (cancelled) "cancelled" else if (failure != null) "failure" else "success",
                durationNanos = System.nanoTime() - started, detailJson = details.toString(), error = failure))
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) { Log.w("SemanticJev", "无法保存重排诊断") }
    }
}

/** 只保存长度、计数、模型和用量，不保存候选、场景、响应正文或连接信息。 */
private class RerankBatchDiagnostic(val questions: Int, val contentChars: Int) {
    var request: JevCallDiagnostics? = null
    var httpRequest: RerankCallDiagnostics? = null
    var status: String = "running"
    var elapsedMillis: Double = 0.0

    fun toJson(): JsonObject = buildJsonObject {
        put("questions", questions)
        put("contentChars", contentChars)
        put("status", status)
        put("elapsedMillis", elapsedMillis)
        request?.let {
            put("requestedModel", it.requestedModel)
            it.responseModel?.let { model -> put("responseModel", model) }
            put("requestBytes", it.requestBytes)
            put("estimatedTextTokens", it.estimatedTextTokens)
            put("attempts", it.attempts)
            it.usage?.let { usage -> put("usage", buildJsonObject {
                usage.inputTokens?.let { count -> put("input_tokens", count) }
                usage.outputTokens?.let { count -> put("output_tokens", count) }
            }) }
        }
        httpRequest?.let {
            put("requestedModel", it.requestedModel)
            it.responseModel?.let { model -> put("responseModel", model) }
            put("requestBytes", it.requestBytes)
            put("attempts", it.attempts)
            it.usage?.let { usage -> put("usage", buildJsonObject {
                usage.inputTokens?.let { count -> put("input_tokens", count) }
                usage.outputTokens?.let { count -> put("output_tokens", count) }
            }) }
        }
    }
}

private fun safeError(error: Exception) = when (error) {
    is JevHttpException -> "HTTP ${error.code}"
    is RerankHttpException -> "HTTP ${error.code}"
    else -> "辅助请求或协议失败（${error.javaClass.simpleName}）"
}

/**
 * 一条待重排候选：池内请求序号 [position]（r<ID> 与稳定排序用）、真实融合排名 [fusionRank]
 * （取自 result.candidates 的顺序，池外核心为 null）、序列化后的 item 文本与独立问题。
 */
private class RerankItem(
    val hit: SemanticRecallHit,
    val position: Int,
    val fusionRank: Int?,
    val planned: Boolean,
    identity: SemanticRpIdentity = SemanticRpIdentity(),
) {
    val text: String = semanticRerankItemText(hit.memory, identity)
    val question: JevQuestion = JevPrompts.memoryRerank(text)
    var score: Double? = null
}

/** 按问题数上限与 64KB 请求体同时分批；单条超预算的候选不评分并计数。 */
private fun planRerankBatches(state: JsonElement, items: List<RerankItem>,
    measureRequest: ((List<RerankItem>) -> Int)? = null): Pair<List<List<RerankItem>>, Int> {
    val limit = JevClient.JEV_MAX_QUESTIONS.coerceAtMost(32)
    fun measure(candidate: List<RerankItem>) = measureRequest?.invoke(candidate)
        ?: estimateRequestBodyBytes(state, candidate.associate { "r${it.position}" to it.question })
    val batches = mutableListOf<List<RerankItem>>()
    var current = mutableListOf<RerankItem>()
    var skipped = 0
    items.forEach { item ->
        if (measure(listOf(item)) > JevClient.JEV_MAX_REQUEST_BYTES) { skipped++; return@forEach }
        if (current.isNotEmpty() && (current.size >= limit || measure(current + item) > JevClient.JEV_MAX_REQUEST_BYTES)) {
            batches += current
            current = mutableListOf()
        }
        current += item
    }
    if (current.isNotEmpty()) batches += current
    return batches to skipped
}

/**
 * 剧情检索上下文；长当前消息保留首尾（避免末尾换题丢失），资料不当作新的用户消息。
 * 显式声明双方第一人称“我”的归属，并将原始 user:/assistant: 标签映射为真实角色称呼。
 */
internal fun semanticRerankContext(
    query: String,
    recentContext: String,
    stateBrief: String = "",
    rewrittenIntent: String = "",
    identity: SemanticRpIdentity = SemanticRpIdentity(),
): String {
    val trimmed = recentContext.trim()
    var offset = (trimmed.length - JEV_RERANK_RECENT_CHARS).coerceAtLeast(0)
    // 不从 UTF-16 代理对中间开始；截取后的首行可能缺角色标签，角色从完整输入读取。
    if (offset > 0 && trimmed[offset].isLowSurrogate() && trimmed[offset - 1].isHighSurrogate()) offset++
    val rawRecent = trimmed.substring(offset)
    val userSpeaker = if (identity.userName.isNotBlank()) "${identity.userName}（对方角色）" else "对方角色"
    val assistantSpeaker = if (identity.characterName.isNotBlank()) "${identity.characterName}（当前扮演角色）" else "当前扮演角色"
    val speakerLabels = mapOf("user" to userSpeaker, "assistant" to assistantSpeaker, "system" to "系统")
    val speakers = trimmed.lineSequence()
        .map { line -> line.substringBefore(':', "").trim() }
        .mapNotNull { speakerLabels[it.lowercase(Locale.ROOT)] }
        .distinct().take(4).toList()
    val recent = rawRecent.lineSequence().joinToString("\n") { line ->
        val colon = line.indexOf(':')
        if (colon > 0) {
            val mapped = speakerLabels[line.substring(0, colon).trim().lowercase(Locale.ROOT)]
            if (mapped != null) "$mapped：${line.substring(colon + 1).trimStart()}" else line
        } else line
    }
    val currentScene = semanticContextExcerpt(query.trim(), JEV_RERANK_QUERY_CHARS)
    val intent = rewrittenIntent.trim()
    val state = stateBrief.trim()
    return buildString {
        appendLine("检索上下文（召回重排用，不是本轮用户消息）")
        appendLine("视角说明：候选记忆里的“我”是${identity.characterDisplay}（当前扮演角色）；下方最新对方发言里的“我”是${identity.userDisplay}。")
        if (intent.isNotBlank()) appendLine("当前场景意图：$intent")
        appendLine("当前对方发言（${identity.userDisplay}）：$currentScene")
        if (state.isNotBlank()) appendLine("当前已确认场景状态：$state")
        appendLine("参与人物：${speakers.ifEmpty { listOf("按最近上下文推断") }.joinToString("、")}")
        append("最近上下文：\n").append(recent)
    }
}

/**
 * 只提供人物归属和完整正文；存储时间、重要度和访问量不代表本轮剧情相关性。
 */
internal fun semanticRerankItemText(
    memory: SemanticMemoryEntity,
    identity: SemanticRpIdentity = SemanticRpIdentity(),
): String {
    val metadata = runCatching { Json.parseToJsonElement(memory.metadataJson) as? JsonObject }.getOrNull()
    val scope = (metadata?.get("scope") as? JsonPrimitive)?.contentOrNull ?: "user"
    val scopeLabel = when (scope) {
        "user" -> if (identity.userName.isNotBlank()) "关于${identity.userName}的记忆（对方相关）" else "对方相关记忆（通用事实）"
        "role" -> if (identity.characterName.isNotBlank()) "${identity.characterName}（我）的剧情记忆" else "角色专属剧情记忆"
        else -> scope
    }
    return buildString {
        appendLine("[归属] $scopeLabel")
        append("[内容] ").append(memory.content)
    }
}

/** 分数分布只保留聚合值，避免诊断里出现整段正文。 */
private fun scoreDistribution(scores: List<Double>, discrete: Boolean = true): JsonObject {
    if (scores.isEmpty()) return buildJsonObject { put("count", 0) }
    val sorted = scores.sorted()
    return buildJsonObject {
        put("count", sorted.size)
        put("min", sorted.first()); put("p50", sorted[(sorted.size - 1) / 2]); put("max", sorted.last())
        put("mean", sorted.average())
        if (discrete) put("buckets", JsonArray((0 until 5).map { index -> JsonPrimitive(sorted.count { it.toInt().coerceIn(0, 4) == index }) }))
    }
}

private const val JEV_RERANK_QUERY_CHARS = 600
private const val JEV_RERANK_RECENT_CHARS = 1300
