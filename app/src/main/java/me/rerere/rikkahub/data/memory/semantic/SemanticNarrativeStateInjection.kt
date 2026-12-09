package me.rerere.rikkahub.data.memory.semantic

import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkahub.data.ai.context.estimateTextTokens

/** 将状态近况块与语义回忆块以空行分隔拼装，保持两段各自可独立精确匹配与审计。 */
internal fun combineSemanticNarrativePrompts(statePrompt: String?, sourcePrompt: String?): String =
    listOf(statePrompt.orEmpty(), sourcePrompt.orEmpty()).filter { it.isNotBlank() }.joinToString("\n\n")

/** 状态独立于来源计划，来源剪枝重建摘要时不会丢失状态。 */
internal data class SemanticNarrativeRequestPlan(
    val state: SemanticStateInjection?,
    val source: SemanticSourceRecallPlan,
) {
    val prompt: String get() = combineSemanticNarrativePrompts(state?.prompt, source.prompt)
    val estimatedTokens: Int get() = estimateTextTokens(prompt)
}

/** 独立状态预算与 RAG 预算各自受控，来源剪枝重建摘要时不会丢失状态。 */
internal fun planSemanticNarrativeRequest(
    state: SemanticStateInjection?,
    recalled: SemanticRecallResult,
    settings: SemanticMemorySettings,
    assistantId: String,
    conversationId: String,
    messages: List<DreamMessage> = emptyList(),
    query: String = "",
    identity: SemanticRpIdentity = SemanticRpIdentity(),
): SemanticNarrativeRequestPlan {
    val normalized = settings.normalized()
    val stateBudget = normalized.narrativeStateTokenBudget
    val acceptedState = state?.takeIf {
        normalized.enabled && normalized.narrativeStateEnabled && it.prompt.isNotBlank() &&
            estimateTextTokens(it.prompt) <= stateBudget
    }?.let { it.copy(estimatedTokens = estimateTextTokens(it.prompt)) }
    val source = planSemanticSourceRecall(recalled, normalized, assistantId, conversationId,
        messages = messages, query = query, identity = identity)
    return SemanticNarrativeRequestPlan(acceptedState, source)
}

/** 每条尾部真实原消息需完整可见；重复身份、隐藏正文和注入自身都不能充当证据。 */
internal fun semanticStateTailVisible(
    view: SemanticStateView,
    request: List<UIMessage>,
    injectedPrompts: List<String> = emptyList(),
    escapeXml: Boolean = false,
): Boolean {
    val covered = view.checkpoint.coveredCount
    if (covered !in 1..view.messages.size ||
        view.messages.map { it.messageId }.distinct().size != view.messages.size) return false
    val visible = request.filterNot { it.isSynthetic || it.isContextCheckpoint || it.isContextHidden }
        .groupBy { it.id.toString() }
    fun escaped(text: String) = if (escapeXml) text.replace("<", "&lt;").replace(">", "&gt;") else text
    var lastIndex = -1
    return view.messages.drop(covered).all { original ->
        val final = visible[original.messageId]?.singleOrNull() ?: return@all false
        val position = request.indexOf(final)
        if (position <= lastIndex || final.role.name.lowercase() != original.role) return@all false
        lastIndex = position
        val text = injectedPrompts.filter { it.isNotEmpty() }.fold(final.toText()) { result, prompt ->
            result.replace(escaped(prompt), "")
        }
        original.text.isNotBlank() && text.contains(escaped(original.text))
    }
}

/** 规划器校验：只要已验证前缀有效即可提供滚出窗口的长期状态快照（含边界提示），避免稍落后就丢失指代信息。 */
internal fun semanticStateQueryTailVisible(view: SemanticStateView, current: String, recent: String): Boolean {
    val covered = view.checkpoint.coveredCount
    if (covered !in 1..view.messages.size ||
        view.messages.map { it.messageId }.distinct().size != view.messages.size) return false
    return semanticStateMatches(view.checkpoint, view.messages)
}

/** 最后先做所有挂起检查，再同步复查来源；来源改变不能躲进无节选的状态请求。 */
internal suspend fun inspectSemanticNarrativeAttempt(
    frozenSourceRevision: Long,
    baselineCurrent: suspend () -> Boolean,
    dependenciesCurrent: suspend () -> Boolean,
    currentSourceRevision: () -> Long,
): Boolean {
    val baseline = baselineCurrent()
    val dependencies = dependenciesCurrent()
    val source = currentSourceRevision() == frozenSourceRevision
    return baseline && dependencies && source
}

internal data class SemanticPreparedRecall(val result: SemanticRecallResult?, val revision: String)

/** 结果只绑定开始时的版本；等待召回期间变化就撤回，不给旧结果重盖新版本。 */
internal suspend fun prepareSemanticBaselineRecall(
    revision: suspend () -> String,
    recall: suspend () -> SemanticRecallResult?,
): SemanticPreparedRecall {
    val before = revision()
    val result = recall()
    val after = revision()
    return SemanticPreparedRecall(result.takeIf { before == after }, before)
}

internal data class SemanticNarrativeFinalRequest(
    val plan: SemanticNarrativeRequestPlan,
    val messages: List<UIMessage>,
    val requiresRebuild: Boolean,
)

/**
 * 只有状态正文被转换器删改，或状态前缀不再匹配原分支时才要求从基底重组撤下状态；
 * 若只是存在未做梦/被裁剪的尾部缺口，因简报头已明确标注截止轮次与“较新剧情优先”，不再整块撤下。
 */
internal fun finalizeSemanticNarrativeRequest(
    plan: SemanticNarrativeRequestPlan,
    view: SemanticStateView?,
    messages: List<UIMessage>,
    historyIds: Set<String>,
): SemanticNarrativeFinalRequest {
    val state = plan.state
    if (state != null && (view == null ||
        !semanticStateMatches(view.checkpoint, view.messages) ||
        !semanticStatePromptConfirmed(state.prompt, messages.flatMap { it.parts.filterIsInstance<UIMessagePart.Text>() }
            .map { it.text }))) {
        return SemanticNarrativeFinalRequest(plan, messages, requiresRebuild = true)
    }
    val stripped = if (state == null) messages else replaceNarrativeText(messages, state.prompt, "")
    val finalSource = finalizeSemanticSourceRecall(plan.source, stripped, historyIds).plan
    val finalMessages = if (finalSource.prompt == plan.source.prompt) messages
        else replaceNarrativeText(messages, plan.source.prompt, finalSource.prompt)
    return SemanticNarrativeFinalRequest(plan.copy(source = finalSource), finalMessages, requiresRebuild = false)
}

/** 计数只证明实际发送文本完整存在，不证明Provider接受或模型遵守。 */
internal fun auditSemanticNarrativeState(
    plan: SemanticNarrativeRequestPlan,
    requestTexts: List<String>,
    escapeXml: Boolean = false,
): Map<String, Int> {
    val state = plan.state
    val prompt = state?.prompt.orEmpty().let {
        if (escapeXml) it.replace("<", "&lt;").replace(">", "&gt;") else it
    }
    val confirmed = state != null && semanticStatePromptConfirmed(prompt, requestTexts)
    return mapOf(
        "state_planned" to if (state == null) 0 else 1,
        "state_confirmed" to if (confirmed) 1 else 0,
        "state_entries_planned" to (state?.entryIds?.distinct()?.size ?: 0),
        "state_entries_confirmed" to if (confirmed) state?.entryIds?.distinct()?.size ?: 0 else 0,
        "state_estimated_tokens" to (state?.let { estimateTextTokens(it.prompt) } ?: 0),
        "state_covered_count" to (state?.coveredCount ?: 0),
        "state_budget_skipped" to (state?.skipped ?: 0),
    )
}

private fun semanticStatePromptConfirmed(prompt: String, texts: List<String>): Boolean {
    if (prompt.isBlank()) return false
    return texts.sumOf { text ->
        var count = 0
        var offset = 0
        while (true) {
            val next = text.indexOf(prompt, offset)
            if (next < 0) break
            count++
            offset = next + prompt.length
        }
        count
    } == 1
}

private fun replaceNarrativeText(messages: List<UIMessage>, before: String, after: String): List<UIMessage> =
    if (before.isEmpty()) messages else messages.map { message ->
        message.copy(parts = message.parts.map { part ->
            if (part is UIMessagePart.Text) part.copy(text = part.text.replace(before, after)) else part
        })
    }
