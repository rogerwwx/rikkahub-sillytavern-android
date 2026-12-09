package me.rerere.rikkahub.data.memory.semantic

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkahub.data.ai.context.estimateTextTokens

/**
 * 可逆分级摘要森林（L0 → L1 → L2）：
 * - L0 为每次做梦窗口产出的段落摘要叶子，直接锚定本窗口原文 [DreamSource]；
 * - L1/L2 为更高层阶段压缩节点，通过 [childIds] 指向下层节点，底层永不删除；
 * - 发生原文编辑、删楼或分支切换时，失效叶子仅从当前视图隐去，含失效子节点的上层节点自动判定为不完好，
 *   由最小拆解算法降级到仍完好的子节点；切回原分支后自动恢复。
 */
@Serializable
data class SemanticSummaryNode(
    val schemaVersion: Int = 1,
    val id: String,
    val assistantId: String,
    val conversationId: String,
    val level: Int,
    val text: String,
    val timeLabel: String = "",
    val childIds: List<String> = emptyList(),
    val sources: List<DreamSource> = emptyList(),
    val createdAt: Long = 0L,
)

/** 供做梦 JSON（episodeSummary）及 L1/L2 压缩模型复用的摘要草稿。 */
@Serializable
data class SemanticSummaryDraft(
    val summary: String,
    val timeLabel: String = "",
)

data class SemanticSummaryView(
    val allNodes: List<SemanticSummaryNode>,
    val validLeaves: List<SemanticSummaryNode>,
    val intactById: Map<String, Boolean>,
    val invalidLeafCount: Int,
    val activeNodes: List<SemanticSummaryNode>,
    val messages: List<DreamMessage>,
) {
    val l0Count: Int get() = validLeaves.size
    val l1Count: Int get() = allNodes.count { it.level == 1 && intactById[it.id] == true }
    val l2Count: Int get() = allNodes.count { it.level == 2 && intactById[it.id] == true }
}

data class SemanticSummaryInjection(
    val prompt: String,
    val estimatedTokens: Int,
    val nodeIds: List<String>,
    val l0Count: Int,
    val l1Count: Int,
    val l2Count: Int,
    val droppedCount: Int,
)

internal val summaryForestJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

private fun summaryFrame(parts: List<String>): String = parts.joinToString("") { "${it.length}:$it" }

fun summaryLeafId(assistantId: String, conversationId: String, sources: List<DreamSource>): String {
    val ordered = sources.sortedWith(compareBy<DreamSource> { it.position }.thenBy { it.start }.thenBy { it.end })
    val evidenceKey = ordered.joinToString("|") { it.evidenceId }
    return "l0:" + dreamHash(summaryFrame(listOf("summary_leaf_v1", assistantId, conversationId, evidenceKey)))
}

fun summaryCompId(assistantId: String, conversationId: String, level: Int, childIds: List<String>): String {
    require(level in 1..2) { "压缩摘要层级仅支持 1 或 2" }
    return "l$level:" + dreamHash(summaryFrame(listOf("summary_comp_v1", assistantId, conversationId, level.toString()) + childIds))
}

fun validateSummaryNode(node: SemanticSummaryNode) {
    require(node.schemaVersion == 1) { "摘要节点 schemaVersion 不受支持：${node.schemaVersion}" }
    require(node.id.isNotBlank() && node.assistantId.isNotBlank() && node.conversationId.isNotBlank()) { "摘要节点作用域或身份为空" }
    require(node.level in 0..2) { "摘要节点层级超出范围：${node.level}" }
    require(node.text.isNotBlank() && node.text.length <= 6000) { "摘要正文为空或超过 6000 字符" }
    require(node.timeLabel.length <= 120) { "摘要时间标签超过 120 字符" }
    if (node.level == 0) {
        require(node.sources.isNotEmpty() && node.childIds.isEmpty()) { "L0 叶子摘要必须有原文来源且无子节点" }
    } else {
        require(node.childIds.size >= 2 && node.childIds.distinct().size == node.childIds.size && node.sources.isEmpty()) {
            "L${node.level} 压缩摘要必须引用至少 2 个不重复子节点且不直接持有原文来源"
        }
    }
}

fun createL0SummaryNode(
    assistantId: String,
    conversationId: String,
    draft: SemanticSummaryDraft,
    sources: List<DreamSource>,
    createdAt: Long,
): SemanticSummaryNode {
    val cleanText = normalizeSummaryParagraph(draft.summary)
    val cleanTime = draft.timeLabel.trim().take(120)
    val ordered = sources.sortedWith(compareBy<DreamSource> { it.position }.thenBy { it.start }.thenBy { it.end })
    return SemanticSummaryNode(
        id = summaryLeafId(assistantId, conversationId, ordered),
        assistantId = assistantId,
        conversationId = conversationId,
        level = 0,
        text = cleanText,
        timeLabel = cleanTime,
        sources = ordered,
        createdAt = createdAt,
    ).also(::validateSummaryNode)
}

fun createCompressedSummaryNode(
    assistantId: String,
    conversationId: String,
    level: Int,
    children: List<SemanticSummaryNode>,
    draft: SemanticSummaryDraft,
    createdAt: Long,
): SemanticSummaryNode {
    require(level in 1..2 && children.size >= 2 && children.all { it.level == level - 1 }) {
        "L$level 压缩必须由至少 2 个 L${level - 1} 子节点组成"
    }
    val childIds = children.map { it.id }
    val cleanText = normalizeSummaryParagraph(draft.summary)
    val cleanTime = draft.timeLabel.trim().ifBlank { deriveMergedTimeLabel(children) }.take(120)
    return SemanticSummaryNode(
        id = summaryCompId(assistantId, conversationId, level, childIds),
        assistantId = assistantId,
        conversationId = conversationId,
        level = level,
        text = cleanText,
        timeLabel = cleanTime,
        childIds = childIds,
        createdAt = createdAt,
    ).also(::validateSummaryNode)
}

internal fun deriveMergedTimeLabel(children: List<SemanticSummaryNode>): String {
    val labels = children.map { it.timeLabel.trim() }.filter { it.isNotBlank() }
    if (labels.isEmpty()) return ""
    val first = labels.first()
    val last = labels.last()
    return if (first == last) first else "$first — $last"
}

private fun normalizeSummaryParagraph(raw: String): String =
    raw.replace(Regex("\\s*[\\r\\n]+\\s*"), " ").replace(Regex("\\s{2,}"), " ").trim()

/** 构建当前分支上的摘要森林视图，不删除任何失效或他分支节点。 */
fun buildSummaryForestView(
    nodes: List<SemanticSummaryNode>,
    messages: List<DreamMessage>,
): SemanticSummaryView {
    val validNodes = nodes.filter { runCatching { validateSummaryNode(it) }.isSuccess }
    val allLeaves = validNodes.filter { it.level == 0 }
    val validLeaves = allLeaves.filter { validDreamSources(it.sources, messages) }
        .sortedWith(compareBy<SemanticSummaryNode> { leafStartPosition(it, messages) }.thenBy { it.createdAt }.thenBy { it.id })
    val comps = validNodes.filter { it.level > 0 }
    val byId = linkedMapOf<String, SemanticSummaryNode>()
    validLeaves.forEach { byId[it.id] = it }
    comps.forEach { byId[it.id] = it }

    val intactMemo = mutableMapOf<String, Boolean>()
    fun isIntact(node: SemanticSummaryNode): Boolean {
        if (node.level == 0) return node.id in byId
        intactMemo[node.id]?.let { return it }
        intactMemo[node.id] = false // 防环占位
        val ok = node.childIds.isNotEmpty() && node.childIds.all { cid ->
            val child = byId[cid]
            child != null && isIntact(child)
        }
        intactMemo[node.id] = ok
        return ok
    }
    byId.values.forEach { isIntact(it) }

    val active = selectTieredSummaryNodes(validNodes, messages) { true }
    return SemanticSummaryView(
        allNodes = validNodes,
        validLeaves = validLeaves,
        intactById = intactMemo.toMap(),
        invalidLeafCount = allLeaves.size - validLeaves.size,
        activeNodes = active,
        messages = messages,
    )
}

private fun resolveSourcePosition(source: DreamSource, messages: List<DreamMessage>): Int {
    val direct = messages.getOrNull(source.position)
    if (direct != null && direct.nodeId == source.nodeId && direct.messageId == source.messageId) return source.position
    val located = messages.indexOfFirst { it.nodeId == source.nodeId && it.messageId == source.messageId }
    return if (located >= 0) located else source.position
}

private fun leafStartPosition(leaf: SemanticSummaryNode, messages: List<DreamMessage>): Int =
    leaf.sources.minOfOrNull { resolveSourcePosition(it, messages) } ?: Int.MAX_VALUE

private fun leafEndPosition(leaf: SemanticSummaryNode, messages: List<DreamMessage>): Int =
    leaf.sources.maxOfOrNull { resolveSourcePosition(it, messages) } ?: -1

/**
 * 森林节点「最小拆解」算法（移植自柏宝书 selectViewNodes）：
 * - 对每个满足 [leafEligible] 的有效 L0 叶子，优先选其最高的、自身完好且全部后代叶子都合格的祖先节点；
 * - 若上层节点的任一后代叶子失效（编辑/切分支）或不合格（仍在当前对话窗口内），则自动降级递归到子节点；
 * - 输出按最早后代叶子的楼层序排列（旧 → 新）。
 */
fun selectTieredSummaryNodes(
    nodes: List<SemanticSummaryNode>,
    messages: List<DreamMessage>,
    leafEligible: (SemanticSummaryNode) -> Boolean,
): List<SemanticSummaryNode> {
    val validNodes = nodes.filter { runCatching { validateSummaryNode(it) }.isSuccess }
    val byId = linkedMapOf<String, SemanticSummaryNode>()
    validNodes.forEach { node ->
        if (node.level == 0) {
            if (validDreamSources(node.sources, messages)) byId[node.id] = node
        } else {
            byId[node.id] = node
        }
    }
    if (byId.isEmpty()) return emptyList()

    val referenced = mutableSetOf<String>()
    byId.values.forEach { node -> if (node.level > 0) referenced += node.childIds }
    val roots = byId.values.filter { it.id !in referenced }

    val intactMemo = mutableMapOf<String, Boolean>()
    fun isIntact(node: SemanticSummaryNode): Boolean {
        if (node.level == 0) return true
        intactMemo[node.id]?.let { return it }
        intactMemo[node.id] = false
        val ok = node.childIds.isNotEmpty() && node.childIds.all { cid ->
            val child = byId[cid]
            child != null && isIntact(child)
        }
        intactMemo[node.id] = ok
        return ok
    }

    fun collectLeaves(node: SemanticSummaryNode, acc: MutableList<SemanticSummaryNode>, guard: MutableSet<String>) {
        if (!guard.add(node.id)) return
        if (node.level == 0) {
            acc += node
            return
        }
        node.childIds.forEach { cid -> byId[cid]?.let { collectLeaves(it, acc, guard) } }
    }

    fun canRepresent(node: SemanticSummaryNode): Boolean {
        if (!isIntact(node)) return false
        val leaves = mutableListOf<SemanticSummaryNode>()
        collectLeaves(node, leaves, mutableSetOf())
        return leaves.isNotEmpty() && leaves.all(leafEligible)
    }

    val chosen = mutableListOf<SemanticSummaryNode>()
    val visited = mutableSetOf<String>()
    fun visit(node: SemanticSummaryNode) {
        if (!visited.add(node.id)) return
        if (node.level == 0) {
            if (leafEligible(node)) chosen += node
            return
        }
        if (canRepresent(node)) {
            chosen += node
            return
        }
        node.childIds.forEach { cid -> byId[cid]?.let(::visit) }
    }
    roots.forEach(::visit)

    fun sortKey(node: SemanticSummaryNode): Int {
        if (node.level == 0) return leafStartPosition(node, messages)
        val leaves = mutableListOf<SemanticSummaryNode>()
        collectLeaves(node, leaves, mutableSetOf())
        return leaves.minOfOrNull { leafStartPosition(it, messages) } ?: Int.MAX_VALUE
    }
    return chosen.sortedWith(compareBy<SemanticSummaryNode> { sortKey(it) }.thenBy { it.createdAt }.thenBy { it.id })
}

/**
 * 规划下一批可压缩节点（只取未被任何完好上层节点覆盖的完好节点）：
 * - targetLevel == 1：保留最新 [keepRecentL0] 条 L0 不压缩，其余达到 [batchSize] 时取最早一批；
 * - targetLevel == 2：未覆盖完好 L1 达到 [batchSize] 时取最早一批。
 */
fun planSummaryConsolidationBatch(
    view: SemanticSummaryView,
    targetLevel: Int,
    batchSize: Int,
    keepRecentL0: Int = 2,
): List<SemanticSummaryNode> {
    require(targetLevel in 1..2) { "仅支持规划 L1 或 L2 压缩批次" }
    val size = batchSize.coerceAtLeast(2)
    val coveredChildIds = view.allNodes
        .filter { it.level == targetLevel && view.intactById[it.id] == true }
        .flatMapTo(mutableSetOf()) { it.childIds }

    val byId = view.allNodes.associateBy { it.id }
    fun earliestLeafPos(node: SemanticSummaryNode, guard: MutableSet<String> = mutableSetOf()): Int {
        if (!guard.add(node.id)) return Int.MAX_VALUE
        if (node.level == 0) return leafStartPosition(node, view.messages)
        return node.childIds.mapNotNull { byId[it] }.minOfOrNull { earliestLeafPos(it, guard) } ?: Int.MAX_VALUE
    }

    return if (targetLevel == 1) {
        val uncoveredL0 = view.validLeaves
            .filter { it.id !in coveredChildIds }
            .sortedWith(compareBy<SemanticSummaryNode> { leafStartPosition(it, view.messages) }.thenBy { it.createdAt })
        val keep = keepRecentL0.coerceAtLeast(0)
        if (uncoveredL0.size < keep + size) emptyList() else uncoveredL0.take(size)
    } else {
        val uncoveredL1 = view.allNodes
            .filter { it.level == 1 && view.intactById[it.id] == true && it.id !in coveredChildIds }
            .sortedWith(compareBy<SemanticSummaryNode> { earliestLeafPos(it) }.thenBy { it.createdAt })
        if (uncoveredL1.size < size) emptyList() else uncoveredL1.take(size)
    }
}

internal const val TIERED_SUMMARY_HEADER =
    "以下是你更早之前经历过的往事脉络，按时间从早到晚排开；这些都是已经过去的前情，眼下的近况、物品和约定仍以刚才发生的为准，别把早先的事当成眼下刚发生："

internal fun tieredSummaryHeader(identity: SemanticRpIdentity = SemanticRpIdentity()): String {
    val selfRef = identity.characterName.takeIf { it.isNotBlank() }?.let { "其中提到的「$it」就是你自己（“我”）" }
    val userRef = identity.userName.takeIf { it.isNotBlank() }?.let { "「$it」是眼前与你对话的人" }
    val whoNote = listOfNotNull(selfRef, userRef).joinToString("，").takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
    return if (whoNote.isEmpty()) TIERED_SUMMARY_HEADER
    else "以下是你更早之前经历过的往事脉络$whoNote，按时间从早到晚排开；这些都是已经过去的前情，眼下的近况、物品和约定仍以刚才发生的为准，别把早先的事当成眼下刚发生："
}

private fun formatTieredSummaryLine(node: SemanticSummaryNode): String {
    val time = node.timeLabel.trim()
    val body = normalizeSummaryParagraph(node.text)
    return if (time.isNotBlank()) "- $time：$body" else "- $body"
}

/**
 * 规划注入到聊天历史顶部的分级摘要：
 * - 仅选择完全早于当前可见对话窗口（[activeWindowMessageIds]）且在手动压缩检查点（[minEligiblePosition]）之后的 L0；
 * - 经 [selectTieredSummaryNodes] 自动取最高完好代表节点（L2 > L1 > L0）；
 * - 超出 [tokenBudget] 时优先保留更靠近当前窗口的较新摘要，输出仍保持旧 → 新时间顺序。
 */
fun planTieredSummaryInjection(
    nodes: List<SemanticSummaryNode>,
    messages: List<DreamMessage>,
    activeWindowMessageIds: Set<String>,
    tokenBudget: Int,
    minEligiblePosition: Int = 0,
    identity: SemanticRpIdentity = SemanticRpIdentity(),
): SemanticSummaryInjection {
    if (nodes.isEmpty() || messages.isEmpty() || tokenBudget <= 0) {
        return SemanticSummaryInjection("", 0, emptyList(), 0, 0, 0, 0)
    }
    val firstActivePos = messages.indexOfFirst { it.messageId in activeWindowMessageIds }
        .let { if (it < 0) messages.size else it }
    val selected = selectTieredSummaryNodes(nodes, messages) { leaf ->
        if (leaf.sources.isEmpty()) return@selectTieredSummaryNodes false
        if (leaf.sources.any { it.messageId in activeWindowMessageIds }) return@selectTieredSummaryNodes false
        val startPos = leafStartPosition(leaf, messages)
        val endPos = leafEndPosition(leaf, messages)
        startPos >= minEligiblePosition && endPos < firstActivePos
    }
    if (selected.isEmpty()) {
        return SemanticSummaryInjection("", 0, emptyList(), 0, 0, 0, 0)
    }
    val header = tieredSummaryHeader(identity)
    val headerTokens = estimateTextTokens(header)
    if (headerTokens >= tokenBudget) {
        return SemanticSummaryInjection("", 0, emptyList(), 0, 0, 0, selected.size)
    }
    // 预算不足时优先保留靠近当前对话窗口的较新节点，最后恢复旧 → 新顺序。
    val keptReversed = mutableListOf<SemanticSummaryNode>()
    var used = headerTokens
    for (node in selected.asReversed()) {
        val cost = estimateTextTokens(formatTieredSummaryLine(node))
        if (used + cost <= tokenBudget) {
            keptReversed += node
            used += cost
        }
    }
    if (keptReversed.isEmpty()) {
        return SemanticSummaryInjection("", 0, emptyList(), 0, 0, 0, selected.size)
    }
    val kept = keptReversed.asReversed()
    val prompt = buildString {
        appendLine(header)
        kept.forEach { appendLine(formatTieredSummaryLine(it)) }
    }.trimEnd()
    return SemanticSummaryInjection(
        prompt = prompt,
        estimatedTokens = estimateTextTokens(prompt),
        nodeIds = kept.map { it.id },
        l0Count = kept.count { it.level == 0 },
        l1Count = kept.count { it.level == 1 },
        l2Count = kept.count { it.level == 2 },
        droppedCount = selected.size - kept.size,
    )
}

/** 将分级摘要作为系统消息插在当前可见聊天历史最前面，贴合时间顺序且保持前缀稳定。 */
fun injectTieredSummaryPrompt(
    messages: List<UIMessage>,
    summaryPrompt: String,
    chatMessageCount: Int,
): List<UIMessage> {
    if (summaryPrompt.isBlank()) return messages
    val insertAt = (messages.size - chatMessageCount.coerceIn(0, messages.size)).coerceIn(0, messages.size)
    return messages.take(insertAt) + UIMessage.system(summaryPrompt) + messages.drop(insertAt)
}

private val summaryThinkRegex = Regex("<(think|thinking)>[\\s\\S]*?</\\1>", RegexOption.IGNORE_CASE)
private val summaryOpenThinkRegex = Regex("<(think|thinking)>[\\s\\S]*$", RegexOption.IGNORE_CASE)

/** 宽容解析 L1/L2 压缩模型输出：剥离思考块与围栏，优先解析 JSON，否则回退单段纯文本。 */
fun parseTieredSummaryResponse(rawText: String): SemanticSummaryDraft {
    val withoutThink = rawText.replace("\r\n", "\n")
        .replace(summaryThinkRegex, "")
        .replace(summaryOpenThinkRegex, "")
        .trim()
    val unfenced = when {
        withoutThink.startsWith("```json") && withoutThink.endsWith("```") ->
            withoutThink.removePrefix("```json").removeSuffix("```").trim()
        withoutThink.startsWith("```") && withoutThink.endsWith("```") ->
            withoutThink.removePrefix("```").removeSuffix("```").trim()
        else -> withoutThink
    }
    require(unfenced.isNotBlank()) { "压缩摘要模型返回为空" }
    val jsonStart = unfenced.indexOf('{')
    val jsonEnd = unfenced.lastIndexOf('}')
    if (jsonStart >= 0 && jsonEnd > jsonStart) {
        val candidate = unfenced.substring(jsonStart, jsonEnd + 1)
        val parsed = runCatching { summaryForestJson.parseToJsonElement(candidate) as? JsonObject }.getOrNull()
        val summary = (parsed?.get("summary") as? JsonPrimitive)?.contentOrNull?.let(::normalizeSummaryParagraph)
        if (!summary.isNullOrBlank()) {
            val timeLabel = (parsed["timeLabel"] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            return SemanticSummaryDraft(summary = summary.take(6000), timeLabel = timeLabel.take(120))
        }
    }
    // 兼容免费小模型省略 JSON 外壳直接输出单段摘要的情况
    val fallback = normalizeSummaryParagraph(unfenced)
    require(fallback.isNotBlank() && !fallback.startsWith("{")) { "压缩摘要输出无法解析" }
    return SemanticSummaryDraft(summary = fallback.take(6000), timeLabel = "")
}

/** 构造 L1（中层阶段压缩）与 L2（高层总览压缩）的系统提示词与用户材料（适配第一人称 RP）。 */
fun buildTieredSummaryConsolidationMessages(
    targetLevel: Int,
    children: List<SemanticSummaryNode>,
    identity: SemanticRpIdentity = SemanticRpIdentity(),
): Pair<String, String> {
    val systemPrompt = if (targetLevel == 1) L1_CONSOLIDATION_SYSTEM else L2_CONSOLIDATION_SYSTEM
    val mapping = identity.mappingBlock(includePersona = false)
    val body = buildString {
        if (mapping.isNotBlank()) {
            appendLine(mapping)
            appendLine()
        }
        appendLine("以下为按时间先后排列的 ${children.size} 段 L${targetLevel - 1} 剧情摘要，请融合压缩为 1 段 L$targetLevel 摘要：")
        children.forEachIndexed { idx, node ->
            val timeTag = node.timeLabel.trim().takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            appendLine("${idx + 1}.$timeTag ${node.text}")
        }
    }.trimEnd()
    return systemPrompt to body
}

private val L1_CONSOLIDATION_SYSTEM = """
你是第一人称角色扮演的剧情压缩助手。将按时间先后排列的多段 L0 剧情摘要融合成一段便于续写的 L1 阶段前情（参考 220—420 字，信息少可更短，不为凑字保留过程）。

核心规则：
1. 事实来源唯一：只使用输入摘要里的内容，不补写未出现的事件、日期、地点或心理结论。
2. 视角与主语清晰：沿用输入中的角色视角与明确姓名/称呼，严禁出现“用户/助手/玩家”。
3. 按事项重组，不逐段缩句拼接：
   - 保留仍影响后续走向的关键决定、转折、后果、有效限制、秘密及知情范围。
   - 设立与了结对称：若跨段提出后又兑现、取消、拒绝或失败，写清结局；未执行方案不能写成经历。
   - 不与结构化状态表重复：不逐件罗列物品清单或建筑布局，只写改变剧情的关键得失与移动。
4. 关系线保护（不可当作重复日常删除）：
   - 保留可观察的互动推进、照顾、靠近、回避、争执、和好、称呼变化与带条件承诺；必要时可保留 1—2 句关键转折短原话。
   - 只记可见事实，不把普通互动擅自升格为“深爱/关系破裂/彻底信任”等心理结论。
5. 时间与空间保真：
   - 沿用输入时间锚点与精度，不编造日期；无法换算时保留绑定事件的相对关系，不用漂移的“今天/明天”。
   - 目的地≠已到达，离开房间≠离开城市；区分亲见、转述与猜测，保留否定和触发条件。
6. 输出格式：
   - summary 为单段自然短句，不换行，无 Markdown 列表或小标题，不写空泛抒情收尾。
   - 仅输出一个 JSON 对象：{"summary":"融合后的L1摘要正文","timeLabel":"本阶段时间范围（无明确时间则留空）"}
""".trimIndent()

private val L2_CONSOLIDATION_SYSTEM = """
你是第一人称长期角色扮演的阶段总览压缩器。将多段按时间先后排列的 L1 阶段摘要压缩为一段 L2 高层事实记录（不超过 500 字，信息已完整宁短勿凑）。

核心规则：
1. 事实证据边界（最高优先级）：
   - 只记录输入明确出现的事实，不作文学评论、主题升华或人物心理推断。
   - 关系确立、决裂、和解等结论只有在明确说出、约定或发生无歧义客观变化时才能记录；其余只写可观察事实。
   - 保留原口径（“某人声称/怀疑/尚未证实”），不把相邻事件强加因果。
2. 阶段与持续后果优先：
   - 以事件阶段与持续后果为单位重组：保留改变行动方向的决定、不可逆事件、身份/立场变化、仍有效的约定/限制/未解除伤势与关键秘密知情范围。
   - 终止或已结案事项只留必要起因与实际结果，删去已失效过程与重复日常。
3. 关系线趋势保留：
   - 跨时段同类互动构成可观察趋势时概括保留，并带 1 处代表性动作、回应或关键短原话，不删成“两人日常相处”或“关系变化”。
4. 时间与空间保真：
   - 跨多日同类事件用明确范围概括，保留仍有效的期限与关键时点，不自行推算或补造日期。
   - 保留否定、条件阈值与适用范围，不扩大或合并不同条款的责任。
5. 输出格式：
   - summary 为单段连续自然短句，不换行，无标题或列表。
   - 仅输出一个 JSON 对象：{"summary":"融合后的L2高层总览正文","timeLabel":"本阶段总时间范围（无明确时间则留空）"}
""".trimIndent()
