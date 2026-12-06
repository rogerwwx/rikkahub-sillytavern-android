package me.rerere.rikkahub.ui.pages.assistant.detail

import me.rerere.rikkahub.data.memory.semantic.*

internal data class SemanticNarrativeGroup(
    val kind: String, val label: String, val entries: List<SemanticStateEntry>,
)

internal data class SemanticCharacterCard(
    val subject: String,
    val tier: CharacterPresenceTier,
    val location: String,
    val important: Boolean,
    val following: Boolean,
    val entries: List<SemanticStateEntry>,
)

internal data class SemanticCharacterTierGroup(
    val tier: CharacterPresenceTier,
    val label: String,
    val characters: List<SemanticCharacterCard>,
)

/** 状态页专用结构化视图：与主聊天简报注入共用同一套场景树、人物在场四档与物品可达判定。 */
internal data class SemanticNarrativeDashboard(
    val currentLocation: String,
    val currentPath: List<String>,
    val locationEntry: SemanticStateEntry?,
    val focusEntry: SemanticStateEntry?,
    val knownScenes: List<SemanticStateEntry>,
    val characterTiers: List<SemanticCharacterTierGroup>,
    val activeRelationships: List<SemanticStateEntry>,
    val clearedRelationships: List<SemanticStateEntry>,
    val reachableItems: List<SemanticStateEntry>,
    val storedItems: List<SemanticStateEntry>,
    val clearedItems: List<SemanticStateEntry>,
    val openPlans: List<SemanticStateEntry>,
    val resolvedPlans: List<SemanticStateEntry>,
    val clearedScenes: List<SemanticStateEntry>,
)

internal fun buildSemanticNarrativeDashboard(view: SemanticStateView): SemanticNarrativeDashboard {
    val entries = view.checkpoint.entries
    val activeEntries = entries.filter { it.status == "active" || it.status == "open" }
    val scene = resolveSceneContext(activeEntries)
    val focusParticipants = scene.focusEntry?.participants.orEmpty().map { it.trim().lowercase() }.toSet()

    val charactersBySubject = entries.filter { it.kind == "character" }
        .groupBy { it.subject }
        .entries
        .sortedBy { it.key }
        .map { (subject, rows) ->
            val sortedRows = rows.sortedWith(
                compareBy<SemanticStateEntry> { it.status == "cleared" }.thenBy { it.facet }
            )
            val activeRows = sortedRows.filter { it.status == "active" }
            val tier = if (activeRows.isEmpty()) CharacterPresenceTier.ABSENT
            else classifySemanticCharacterPresence(
                subject = subject,
                entries = activeRows,
                currentPath = scene.currentPath,
                currentLocation = scene.currentLocation,
                focusParticipants = focusParticipants,
                knownScenes = scene.knownSceneNodes,
            )
            val loc = activeRows.mapNotNull { it.location.takeIf(String::isNotBlank) }.lastOrNull()
                ?: activeRows.firstOrNull { it.facet in setOf("位置", "所在地点", "所在地") }?.value.orEmpty()
            SemanticCharacterCard(
                subject = subject,
                tier = tier,
                location = loc,
                important = activeRows.any { it.important },
                following = activeRows.any { it.follow == true },
                entries = sortedRows,
            )
        }
    val tierLabels = listOf(
        CharacterPresenceTier.IMPORTANT to "核心主演",
        CharacterPresenceTier.PRESENT to "当前在场／随行",
        CharacterPresenceTier.NEARBY to "同区域附近",
        CharacterPresenceTier.ABSENT to "不在场／他处",
    )
    val characterTiers = tierLabels.mapNotNull { (tier, label) ->
        val cards = charactersBySubject.filter { it.tier == tier }
        if (cards.isEmpty()) null else SemanticCharacterTierGroup(tier, label, cards)
    }

    val relationships = entries.filter { it.kind == "relationship" }
        .sortedWith(compareBy<SemanticStateEntry> { it.subject }.thenBy { it.facet })
    val activeItems = entries.filter { it.kind == "item" && it.status == "active" }
        .sortedWith(compareBy<SemanticStateEntry> { it.subject }.thenBy { it.facet })
    val reachableItems = activeItems.filter {
        isSemanticItemReachable(it, scene.currentPath, scene.currentLocation, scene.knownSceneNodes)
    }
    val storedItems = activeItems.filterNot {
        isSemanticItemReachable(it, scene.currentPath, scene.currentLocation, scene.knownSceneNodes)
    }
    val clearedItems = entries.filter { it.kind == "item" && it.status == "cleared" }
        .sortedByDescending { it.lastPosition }

    val promises = entries.filter { it.kind == "promise" }
    val openPlans = promises.filter { it.status == "open" }
        .sortedWith(compareBy<SemanticStateEntry> { it.subkind == "suspense" }.thenByDescending { it.lastPosition })
    val resolvedPlans = promises.filter { it.status != "open" }
        .sortedByDescending { it.lastPosition }

    val knownScenes = scene.knownSceneNodes
        .sortedWith(compareBy<SemanticStateEntry> { it.path.joinToString(" › ").ifBlank { it.subject } }.thenBy { it.facet })
    val clearedScenes = entries.filter { it.kind == "scene" && it.status == "cleared" }
        .sortedByDescending { it.lastPosition }

    return SemanticNarrativeDashboard(
        currentLocation = scene.currentLocation,
        currentPath = scene.currentPath,
        locationEntry = scene.locationEntry,
        focusEntry = scene.focusEntry,
        knownScenes = knownScenes,
        characterTiers = characterTiers,
        activeRelationships = relationships.filter { it.status == "active" },
        clearedRelationships = relationships.filter { it.status == "cleared" },
        reachableItems = reachableItems,
        storedItems = storedItems,
        clearedItems = clearedItems,
        openPlans = openPlans,
        resolvedPlans = resolvedPlans,
        clearedScenes = clearedScenes,
    )
}

/** 预览当前将注入主聊天的结构化剧情状态简报；来源前缀失效时返回 null。 */
internal fun semanticNarrativeLiveBrief(
    view: SemanticStateView?,
    config: SemanticMemorySettings,
    assistantId: String,
    conversationId: String,
): SemanticStateInjection? {
    if (!semanticNarrativePreviewSafe(view, config.narrativeStateEnabled, assistantId, conversationId)) return null
    val current = checkNotNull(view)
    val normalized = config.normalized()
    return planSemanticStateInjection(
        view = current,
        query = "",
        totalTokenBudget = normalized.dream.injectionTokenBudget,
        dedicatedStateBudget = normalized.narrativeStateTokenBudget,
        hasCoverageGap = current.pendingMessages > 0,
    ).takeIf { it.prompt.isNotBlank() }
}

internal fun semanticNarrativeGroups(entries: List<SemanticStateEntry>): List<SemanticNarrativeGroup> =
    listOf("character" to "人物", "relationship" to "关系", "item" to "物品",
        "promise" to "约定", "scene" to "场景").map { (kind, label) ->
        SemanticNarrativeGroup(kind, label, entries.filter { it.kind == kind }
            .sortedWith(compareBy<SemanticStateEntry> { it.subject }.thenBy { it.facet }))
    }

internal fun semanticNarrativeStatusLabel(status: String): String = when (status) {
    "active", "open" -> "在进行"
    "done" -> "已结案 · 已完成"
    "cancelled" -> "已结案 · 已取消"
    "failed" -> "已结案 · 失败"
    "cleared" -> "已清除"
    else -> "未知状态"
}

internal fun semanticNarrativeCoverageLine(view: SemanticStateView): String =
    "已覆盖 ${view.checkpoint.coveredCount} 条原文 · 缺口 ${view.pendingMessages} 条 · ${view.checkpoint.entries.size} 格状态"

/** 只要状态前缀哈希与所有已记录来源仍有效，就允许用于简报预览与查询重写（存在未覆盖尾部时由简报显式标注边界）。 */
internal fun semanticNarrativePreviewSafe(
    view: SemanticStateView?, enabled: Boolean, assistantId: String, conversationId: String,
): Boolean {
    if (!enabled || view == null) return false
    val checkpoint = view.checkpoint
    if (checkpoint.assistantId != assistantId || checkpoint.conversationId != conversationId ||
        checkpoint.coveredCount <= 0 || checkpoint.coveredCount > view.messages.size) return false
    if (view.messages.take(checkpoint.coveredCount).any { !it.finished }) return false
    return checkpoint.prefixHash == semanticStatePrefixHash(view.messages, checkpoint.coveredCount) &&
        checkpoint.entries.all { entry ->
            entry.sources.isNotEmpty() && entry.sources.all { semanticNarrativeSourceCurrent(view, it) }
        }
}

/** 将结构化扩展字段格式化成一行紧凑标签，便于 UI 展示场景路径、物品随身/数量、计划期限与人物在场。 */
internal fun semanticNarrativeMetaSummary(entry: SemanticStateEntry): String {
    val parts = mutableListOf<String>()
    if (entry.subkind == "plan") parts += "计划"
    else if (entry.subkind == "suspense") parts += "悬念"
    if (entry.owner.isNotBlank()) parts += "归属：${entry.owner}"
    if (entry.qty != null) parts += "数量：×${entry.qty}"
    if (entry.kind == "item") {
        parts += when (entry.carried) {
            false -> "寄存：${entry.location.ifBlank { "他处" }}"
            else -> "随身"
        }
    } else if (entry.location.isNotBlank()) {
        parts += "地点：${entry.location}"
    }
    if (entry.path.isNotEmpty()) parts += "路径：${entry.path.joinToString(" › ")}"
    if (entry.participants.isNotEmpty()) parts += "在场：${entry.participants.joinToString("、")}"
    if (entry.important) parts += "核心主演"
    if (entry.follow == true) parts += "随行"
    if (entry.targetTime.isNotBlank()) parts += "目标时间：${entry.targetTime}"
    return parts.joinToString(" · ")
}

internal fun semanticNarrativeSourceCurrent(view: SemanticStateView, source: DreamSource): Boolean {
    val message = view.messages.getOrNull(source.position) ?: return false
    return source.conversationId == view.checkpoint.conversationId && source.valid && !source.isIncomplete &&
        source.nodeId == message.nodeId && source.messageId == message.messageId &&
        source.role == message.role && message.finished && source.start < source.end &&
        validDreamSources(listOf(source), view.messages)
}

internal fun semanticNarrativeSourcePreview(view: SemanticStateView, entry: SemanticStateEntry): String = buildString {
    appendLine("${entry.subject}／${entry.facet} · ${semanticNarrativeStatusLabel(entry.status)} · 版本 ${entry.version}")
    appendLine(entry.value)
    if (entry.reason.isNotBlank()) appendLine("理由：${entry.reason}")
    if (entry.sources.isEmpty()) appendLine("没有可定位的来源。")
    entry.sources.forEach { source ->
        appendLine()
        appendLine("第 ${source.position + 1} 条原文 · ${if (source.role == "user") "用户" else "助手"}")
        appendLine("消息 ${source.messageId} · 偏移 ${source.start}—${source.end}")
        if (semanticNarrativeSourceCurrent(view, source)) {
            appendLine(view.messages[source.position].text.substring(source.start, source.end))
        } else {
            appendLine("来源已变化，不能把当前正文当作这格状态的证据。")
        }
    }
}.trim()

internal fun semanticPlannedCandidateCount(baselineIds: List<String>, plannedIds: List<String>): Int =
    (plannedIds.toSet() - baselineIds.toSet()).size

internal fun semanticQueryPlanningStatusLabel(status: String): String = when (status) {
    "disabled" -> "已关闭"
    "success", "planned", "expanded" -> "已生成辅助查询"
    "empty", "no_queries", "no_expansion" -> "没有有效扩展，沿用普通召回"
    "timeout" -> "辅助调用超时，沿用普通召回"
    "failed", "failure", "invalid", "error" -> "辅助调用失败，沿用普通召回"
    "no_model", "unavailable", "skipped" -> "辅助调用不可用，沿用普通召回"
    else -> "未扩展，沿用普通召回"
}
