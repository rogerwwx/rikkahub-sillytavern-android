package me.rerere.rikkahub.data.memory.semantic

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.encodeToJsonElement
import me.rerere.rikkahub.data.ai.context.estimateTextTokens

@Serializable
data class SemanticStateEntry(
    val id: String, val kind: String, val subject: String, val facet: String, val value: String,
    val status: String = if (kind == "promise") "open" else "active",
    val reason: String = "", val version: Int = 1,
    val sources: List<DreamSource>, val lastPosition: Int,
    // 柏宝书式结构化扩展字段（均带默认值，100% 兼容既有 schemaVersion=1 检查点）
    val owner: String = "",
    val qty: Int? = null,
    val carried: Boolean? = null,
    val location: String = "",
    val path: List<String> = emptyList(),
    val follow: Boolean? = null,
    val important: Boolean = false,
    val participants: List<String> = emptyList(),
    val targetTime: String = "",
    val subkind: String = "",
)

@Serializable
data class SemanticStateChange(
    val operation: String, val evidence: List<String>, val targetId: String? = null,
    val expectedVersion: Int? = null, val kind: String? = null, val subject: String? = null,
    val facet: String? = null, val value: String? = null, val outcome: String? = null, val reason: String? = null,
    val owner: String? = null, val qty: Int? = null, val carried: Boolean? = null, val location: String? = null,
    val path: List<String>? = null, val follow: Boolean? = null, val important: Boolean? = null,
    val participants: List<String>? = null, val targetTime: String? = null, val subkind: String? = null,
)

@Serializable
data class SemanticStateDraft(val baseRevision: String, val changes: List<SemanticStateChange>)

@Serializable
data class SemanticStateCheckpoint(
    val schemaVersion: Int = 1, val assistantId: String, val conversationId: String,
    val coveredCount: Int, val prefixHash: String, val entries: List<SemanticStateEntry>, val revision: String,
)

data class SemanticStateView(
    val checkpoint: SemanticStateCheckpoint, val messages: List<DreamMessage>, val pendingMessages: Int,
)

data class SemanticStateInjection(
    val prompt: String, val estimatedTokens: Int, val entryIds: List<String>, val skipped: Int, val coveredCount: Int,
)

internal val semanticStateJson = Json { ignoreUnknownKeys = false; encodeDefaults = true }
private val semanticCompactJson = Json { ignoreUnknownKeys = false; encodeDefaults = false }
private val stateKinds = setOf("character", "relationship", "item", "promise", "scene")
private val promiseOutcomes = setOf("done", "cancelled", "failed")
private val promiseSubkinds = setOf("", "plan", "suspense")
private val extendedDefaultKeys = mapOf(
    "owner" to JsonPrimitive(""),
    "qty" to JsonNull,
    "carried" to JsonNull,
    "location" to JsonPrimitive(""),
    "path" to JsonArray(emptyList()),
    "follow" to JsonNull,
    "important" to JsonPrimitive(false),
    "participants" to JsonArray(emptyList()),
    "targetTime" to JsonPrimitive(""),
    "subkind" to JsonPrimitive(""),
)

private fun stateFrame(parts: List<String>): String = parts.joinToString("") { "${it.length}:$it" }
private fun stateEntryId(kind: String, subject: String, facet: String) =
    dreamHash(stateFrame(listOf("narrative_state_entry_v1", kind, subject, facet)))

private val sourceOrder = compareBy<DreamSource> { it.position }.thenBy { it.start }
    .thenBy { it.end }.thenBy { it.evidenceId }

private fun normalizedState(checkpoint: SemanticStateCheckpoint) = checkpoint.copy(
    entries = checkpoint.entries.sortedBy { it.id }.map { it.copy(sources = it.sources.sortedWith(sourceOrder)) },
)

/** 哈希只覆盖规范化载荷；扩展字段为默认值时省略，使旧版检查点 revision 保持逐位兼容。 */
private fun stateRevision(checkpoint: SemanticStateCheckpoint): String {
    val payload = semanticStateJson.encodeToJsonElement(normalizedState(checkpoint)) as JsonObject
    val canonicalEntries = (payload["entries"] as JsonArray).map { element ->
        val obj = element as JsonObject
        JsonObject(obj.filter { (k, v) -> extendedDefaultKeys[k] != v })
    }
    val canonical = JsonObject(payload.filterKeys { it != "revision" } + ("entries" to JsonArray(canonicalEntries)))
    return dreamHash(canonical.toString())
}

private fun finishState(checkpoint: SemanticStateCheckpoint): SemanticStateCheckpoint =
    normalizedState(checkpoint).let { it.copy(revision = stateRevision(it)) }

fun emptySemanticState(assistantId: String, conversationId: String): SemanticStateCheckpoint {
    require(assistantId.isNotBlank() && conversationId.isNotBlank()) { "状态作用域不能为空" }
    return finishState(SemanticStateCheckpoint(assistantId = assistantId, conversationId = conversationId,
        coveredCount = 0, prefixHash = semanticStatePrefixHash(emptyList(), 0), entries = emptyList(), revision = ""))
}

fun semanticStatePrefixHash(messages: List<DreamMessage>, count: Int): String {
    require(count in 0..messages.size) { "状态前缀长度超出原文范围" }
    var prefix = dreamHash("narrative_state_prefix_v1")
    for (message in messages.take(count)) {
        prefix = dreamHash(stateFrame(listOf(prefix, message.nodeId, message.messageId, message.role,
            message.text, message.createdAt.toString(), message.createdAtText.orEmpty(), message.finished.toString())))
    }
    return prefix
}

/** 只返回从第一条原文开始连续完成的整轮；未完成的中间原文阻断后续。 */
private fun stateTurns(messages: List<DreamMessage>): List<IntRange> {
    val result = mutableListOf<IntRange>()
    var start = 0
    var hasAssistant = false
    for ((position, message) in messages.withIndex()) {
        if (message.role == "user" && hasAssistant) {
            result += start until position
            start = position
            hasAssistant = false
        }
        if (!message.finished || message.role !in setOf("user", "assistant")) return result
        if (message.role == "assistant") hasAssistant = true
    }
    if (hasAssistant) result += start..messages.lastIndex
    return result
}

/** 载荷协议损坏是错误；分支变化由后续的原文匹配判定处理。 */
internal fun validateSemanticStateCheckpoint(checkpoint: SemanticStateCheckpoint) {
    require(checkpoint.schemaVersion == 1) { "状态 schemaVersion 不受支持：${checkpoint.schemaVersion}" }
    require(checkpoint.assistantId.isNotBlank() && checkpoint.conversationId.isNotBlank()) { "状态作用域不能为空" }
    require(checkpoint.coveredCount >= 0) { "状态覆盖长度无效" }
    require(checkpoint.prefixHash.matches(Regex("[0-9a-f]{64}"))) { "状态前缀哈希格式无效" }
    require(checkpoint.entries.size <= 200) { "状态最多保存 200 格，未丢弃旧格" }
    require(checkpoint.entries.map { it.id }.distinct().size == checkpoint.entries.size) { "状态存在重复格子" }
    if (checkpoint.coveredCount == 0) {
        require(checkpoint.entries.isEmpty() && checkpoint.prefixHash == semanticStatePrefixHash(emptyList(), 0)) {
            "空状态的前缀或格子无效"
        }
    }
    for (entry in checkpoint.entries) {
        require(entry.kind in stateKinds) { "状态格子类型无效" }
        require(entry.subject.isNotBlank() && entry.subject.length <= 80 && entry.subject == entry.subject.trim()) {
            "状态主体为空、未规范化或超过 80 字符"
        }
        require(entry.facet.isNotBlank() && entry.facet.length <= 80 && entry.facet == entry.facet.trim()) {
            "状态字段为空、未规范化或超过 80 字符"
        }
        require(entry.value.isNotBlank() && entry.value.length <= 500 && entry.value == entry.value.trim()) {
            "状态值为空、未规范化或超过 500 字符"
        }
        require(entry.reason.length <= 300 && entry.reason == entry.reason.trim()) { "状态理由未规范化或超过 300 字符" }
        require(entry.owner.length <= 80 && entry.owner == entry.owner.trim()) { "状态归属超过 80 字符或未规范化" }
        require(entry.qty == null || entry.qty >= 0) { "物品数量不能为负数" }
        require(entry.location.length <= 120 && entry.location == entry.location.trim()) { "状态地点超过 120 字符或未规范化" }
        require(entry.path.size <= 8 && entry.path.all { it.isNotBlank() && it.length <= 80 && it == it.trim() }) {
            "场景路径层级无效"
        }
        require(entry.participants.size <= 24 && entry.participants.all { it.isNotBlank() && it.length <= 80 && it == it.trim() }) {
            "在场名单无效"
        }
        require(entry.targetTime.length <= 80 && entry.targetTime == entry.targetTime.trim()) { "目标时间超过 80 字符" }
        require(entry.subkind in promiseSubkinds) { "计划子类型无效" }
        require(entry.id == stateEntryId(entry.kind, entry.subject, entry.facet)) { "状态格子身份与键不匹配" }
        require(entry.version > 0) { "状态格子版本无效" }
        val statuses = if (entry.kind == "promise") promiseOutcomes + setOf("open", "cleared") else setOf("active", "cleared")
        require(entry.status in statuses) { "状态格子生命周期无效" }
        if (entry.status in promiseOutcomes || entry.status == "cleared") {
            require(entry.reason.isNotBlank()) { "结案或清除状态缺少理由" }
        }
        require(entry.sources.isNotEmpty() && entry.sources == entry.sources.sortedWith(sourceOrder) &&
            entry.sources.map { it.evidenceId }.distinct().size == entry.sources.size) { "状态来源缺失或重复、顺序无效" }
        require(entry.lastPosition == entry.sources.maxOf { it.position }) { "状态最后来源位置不匹配" }
        for (source in entry.sources) {
            require(source.conversationId == checkpoint.conversationId && source.position in 0 until checkpoint.coveredCount &&
                source.nodeId.isNotBlank() && source.messageId.isNotBlank() && source.role in setOf("user", "assistant") &&
                source.valid && !source.isIncomplete && source.start == 0 && source.end >= 0 &&
                source.contentHash.matches(Regex("[0-9a-f]{64}"))) { "状态来源作用域或完整性无效" }
        }
    }
    require(checkpoint.revision == stateRevision(checkpoint)) { "状态 revision 与规范化载荷不匹配" }
    require(semanticStateJson.encodeToString(checkpoint).length <= 60_000) { "完整状态超过 60,000 字符，未丢弃旧格" }
}

internal fun semanticStateMatches(checkpoint: SemanticStateCheckpoint, messages: List<DreamMessage>): Boolean {
    if (checkpoint.coveredCount > messages.size ||
        checkpoint.coveredCount != 0 && stateTurns(messages).none { it.last + 1 == checkpoint.coveredCount } ||
        checkpoint.prefixHash != semanticStatePrefixHash(messages, checkpoint.coveredCount)) return false
    return checkpoint.entries.all { entry ->
        entry.sources.all { source ->
            val message = messages.getOrNull(source.position)
            message != null && source.nodeId == message.nodeId && source.messageId == message.messageId &&
                source.role == message.role && source.createdAt == message.createdAt &&
                source.createdAtText == message.createdAtText && source.contentHash == message.snapshotHash &&
                source.end == message.text.length && message.finished
        }
    }
}

fun selectSemanticStateCheckpoint(
    assistantId: String, conversationId: String, checkpoints: List<SemanticStateCheckpoint>, messages: List<DreamMessage>,
): SemanticStateCheckpoint = checkpoints.asSequence()
    .filter { it.assistantId == assistantId && it.conversationId == conversationId }
    .filter { runCatching { validateSemanticStateCheckpoint(it) }.isSuccess }
    .sortedByDescending { it.coveredCount }
    .firstOrNull { semanticStateMatches(it, messages) } ?: emptySemanticState(assistantId, conversationId)

fun semanticStateWindow(
    conversationId: String, messages: List<DreamMessage>, coveredCount: Int, maxTurns: Int = 0,
    lastPosition: Int = messages.lastIndex,
): DreamWindow? {
    require(coveredCount in 0..messages.size) { "状态覆盖长度超出原文范围" }
    val turns = stateTurns(messages)
    require(coveredCount == 0 || turns.any { it.last + 1 == coveredCount }) { "状态覆盖边界不是完整连续前缀" }
    if (lastPosition < coveredCount) return null
    val pending = turns.filter { it.first >= coveredCount && it.last <= lastPosition }
    val selected = if (maxTurns <= 0) pending else pending.take(maxTurns)
    if (selected.isEmpty()) return null
    val evidence = selected.flatMap { turn -> turn.map { position ->
        val message = messages[position]
        DreamSource(conversationId, message.nodeId, message.messageId, position, message.snapshotHash,
            message.role, message.createdAt, 0, message.text.length, createdAtText = message.createdAtText)
    } }
    val transcript = evidence.joinToString("\n") { source ->
        "[新证据 id=${source.evidenceId} role=${source.role} messageDate=" +
            "${source.createdAtText ?: java.time.Instant.ofEpochMilli(source.createdAt)} offset=0:${source.end}]\n" +
            messages[source.position].text
    }
    return DreamWindow(evidence, "", transcript, DreamCursor(processed = evidence), selected.size)
}

private fun cleanStringList(items: List<String>?): List<String>? =
    items?.map { it.trim() }?.filter { it.isNotBlank() }?.distinct()

fun planSemanticStateChanges(
    before: SemanticStateCheckpoint, draft: SemanticStateDraft, window: DreamWindow, messages: List<DreamMessage>,
): SemanticStateCheckpoint {
    validateSemanticStateCheckpoint(before)
    require(semanticStateMatches(before, messages)) { "状态依赖原文已变化，请重新读取有效检查点" }
    require(draft.baseRevision == before.revision) { "状态基础 revision 已变化，拒绝本轮覆盖" }
    require(window.evidence.isNotEmpty()) { "状态窗口没有新证据" }
    val end = window.evidence.last().position
    val expected = semanticStateWindow(before.conversationId, messages, before.coveredCount, lastPosition = end)
    require(expected != null && expected.evidence == window.evidence && expected.completeTurns == window.completeTurns) {
        "状态窗口必须是本作用域完整连续的新原文，不能截断、跳跃或使用晚到证据"
    }
    val sources = window.evidence.associateBy { it.evidenceId }
    val rows = before.entries.associateBy { it.id }.toMutableMap()
    val touched = mutableSetOf<String>()
    for (change in draft.changes) {
        require(change.operation in setOf("set", "clear", "resolve", "reopen")) { "未知状态操作" }
        require(change.evidence.isNotEmpty() && change.evidence.distinct().size == change.evidence.size &&
            change.evidence.all { it in sources }) { "状态操作缺少本窗口新证据或证据重复" }
        val evidence = change.evidence.map { sources.getValue(it) }.sortedWith(sourceOrder)
        val old = change.targetId?.let { rows[it] ?: throw IllegalArgumentException("状态目标不存在") }
        val reason = change.reason?.trim()
        require(reason == null || reason.length <= 300) { "状态理由超过 300 字符" }
        val owner = change.owner?.trim()
        val location = change.location?.trim()
        val path = cleanStringList(change.path)
        val participants = cleanStringList(change.participants)
        val targetTime = change.targetTime?.trim()
        val subkind = change.subkind?.trim()
        if (old == null) {
            require(change.operation == "set" && change.targetId == null && change.expectedVersion == null &&
                change.outcome == null) { "新状态只能 set，不能直接结案或伪造目标版本" }
            val kind = requireNotNull(change.kind) { "新增状态缺少类型" }
            val subject = requireNotNull(change.subject) { "新增状态缺少主体" }.trim()
            val facet = requireNotNull(change.facet) { "新增状态缺少字段" }.trim()
            val rawValue = change.value?.trim()
            // 场景树建点宽、描述严：仅给 path 时允许默认简洁标签，其他类型必须给非空 value。
            val value = if (rawValue.isNullOrBlank() && kind == "scene" && !path.isNullOrEmpty()) path.last()
            else requireNotNull(rawValue?.takeIf { it.isNotBlank() }) { "新增状态缺少值" }
            val id = stateEntryId(kind, subject, facet)
            require(id !in rows && touched.add(id)) { "相同格子已存在，必须引用目标和版本" }
            rows[id] = SemanticStateEntry(
                id = id, kind = kind, subject = subject, facet = facet, value = value,
                status = if (kind == "promise") "open" else "active",
                reason = reason.orEmpty(),
                sources = evidence, lastPosition = evidence.last().position,
                owner = owner.orEmpty(),
                qty = change.qty,
                carried = change.carried,
                location = location.orEmpty(),
                path = path.orEmpty(),
                follow = change.follow,
                important = change.important ?: false,
                participants = participants.orEmpty(),
                targetTime = targetTime.orEmpty(),
                subkind = subkind.orEmpty(),
            )
        } else {
            require(change.expectedVersion == old.version && old.version < Int.MAX_VALUE) { "状态目标版本不一致或已达到上限" }
            require(touched.add(old.id)) { "同一轮不能重复修改同一个状态格子" }
            require(change.kind == null || change.kind == old.kind) { "不能修改状态格子的类型" }
            require(change.subject == null || change.subject.trim() == old.subject) { "不能修改状态格子的主体" }
            require(change.facet == null || change.facet.trim() == old.facet) { "不能修改状态格子的字段" }
            val updated = when (change.operation) {
                "set" -> {
                    require(change.outcome == null) { "set 不接受结案结果" }
                    require(old.kind != "promise" || old.status == "open") { "已结案或清除的承诺必须显式 reopen" }
                    val hasTypedUpdate = owner != null || change.qty != null || change.carried != null ||
                        location != null || path != null || change.follow != null || change.important != null ||
                        participants != null || targetTime != null || subkind != null
                    val nextValue = change.value?.trim() ?: if (hasTypedUpdate) old.value
                        else throw IllegalArgumentException("set 缺少状态值")
                    old.copy(
                        value = nextValue,
                        status = if (old.kind == "promise") "open" else "active",
                        owner = owner ?: old.owner,
                        qty = change.qty ?: old.qty,
                        carried = change.carried ?: old.carried,
                        location = location ?: old.location,
                        path = path ?: old.path,
                        follow = change.follow ?: old.follow,
                        important = change.important ?: old.important,
                        participants = participants ?: old.participants,
                        targetTime = targetTime ?: old.targetTime,
                        subkind = subkind ?: old.subkind,
                    )
                }
                "clear" -> {
                    require(change.value == null && change.outcome == null && old.status != "cleared" &&
                        !reason.isNullOrBlank()) { "clear 需要新证据和理由，不能覆盖值或重复清除" }
                    old.copy(status = "cleared")
                }
                "resolve" -> {
                    require(old.kind == "promise" && old.status == "open" && change.value == null &&
                        change.outcome in promiseOutcomes && !reason.isNullOrBlank()) { "承诺结案需要开放项、新证据、有效结果和理由" }
                    old.copy(status = requireNotNull(change.outcome))
                }
                else -> {
                    require(old.kind == "promise" && old.status in promiseOutcomes + "cleared" &&
                        change.value == null && change.outcome == null && !reason.isNullOrBlank()) { "承诺重开需要已结案项、新证据和理由" }
                    old.copy(status = "open")
                }
            }
            rows[old.id] = updated.copy(reason = reason.orEmpty(), version = old.version + 1,
                sources = evidence, lastPosition = evidence.last().position)
        }
    }
    return finishState(before.copy(coveredCount = end + 1, prefixHash = semanticStatePrefixHash(messages, end + 1),
        entries = rows.values.toList())).also(::validateSemanticStateCheckpoint)
}

fun renderSemanticStateForExtraction(
    checkpoint: SemanticStateCheckpoint,
    referenceId: (String) -> String = { it },
    baseRevision: String = checkpoint.revision,
): String {
    validateSemanticStateCheckpoint(checkpoint)
    val table = StateExtractionTable(baseRevision, checkpoint.coveredCount, checkpoint.entries.map { entry ->
        StateExtractionRow(
            id = referenceId(entry.id), version = entry.version, kind = entry.kind,
            subject = entry.subject, facet = entry.facet, value = entry.value,
            status = entry.status, reason = entry.reason,
            owner = entry.owner.takeIf { it.isNotBlank() },
            qty = entry.qty,
            carried = entry.carried,
            location = entry.location.takeIf { it.isNotBlank() },
            path = entry.path.takeIf { it.isNotEmpty() },
            follow = entry.follow,
            important = entry.important.takeIf { it },
            participants = entry.participants.takeIf { it.isNotEmpty() },
            targetTime = entry.targetTime.takeIf { it.isNotBlank() },
            subkind = entry.subkind.takeIf { it.isNotBlank() },
        )
    })
    val recentItemLog = checkpoint.entries
        .filter { it.kind == "item" }
        .sortedByDescending { it.lastPosition }
        .take(6)
        .map { item ->
            val qty = item.qty?.let { "×$it" }.orEmpty()
            val status = if (item.status == "cleared") "已耗尽/转出(${item.reason})" else "现存$qty"
            "- ${item.subject}：$status（截至第${item.lastPosition + 1}条原文，切勿重复扣减）"
        }
    return buildString {
        append("已验证状态；只记录持续的关键约束，不记录一过性动作；主体使用全名，保留观点所属人物；")
        append("角色的猜测或信念不能改写成客观事实。每个字段只表示一个事实，例如左右伤势分别记录。")
        append("更新必须引用本片新证据，旧状态不作新证据。\n")
        append(semanticCompactJson.encodeToString(table))
        if (recentItemLog.isNotEmpty()) {
            append("\n【近期已结算物品快照（已生效，切勿重复结算）】\n")
            append(recentItemLog.joinToString("\n"))
        }
    }
}

@Serializable
private data class StateExtractionTable(
    val baseRevision: String, val coveredCount: Int, val entries: List<StateExtractionRow>,
)

@Serializable
private data class StateExtractionRow(
    val id: String, val version: Int, val kind: String, val subject: String, val facet: String,
    val value: String, val status: String, val reason: String,
    val owner: String? = null, val qty: Int? = null, val carried: Boolean? = null,
    val location: String? = null, val path: List<String>? = null, val follow: Boolean? = null,
    val important: Boolean? = null, val participants: List<String>? = null,
    val targetTime: String? = null, val subkind: String? = null,
)

// ==================== 柏宝书式场景树可达与人物在场分档 ====================

private fun normLoc(raw: String): String = raw.trim().lowercase()

internal data class ResolvedSceneContext(
    val currentLocation: String,
    val currentPath: List<String>,
    val focusEntry: SemanticStateEntry?,
    val locationEntry: SemanticStateEntry?,
    val knownSceneNodes: List<SemanticStateEntry>,
)

internal fun resolveSceneContext(activeEntries: List<SemanticStateEntry>): ResolvedSceneContext {
    val scenes = activeEntries.filter { it.kind == "scene" }
    val locationEntry = scenes.filter {
        it.facet in setOf("当前位置", "当前地点", "所在地点") || it.subject == "当前场景" && it.facet != "互动局势"
    }.maxByOrNull { it.lastPosition }
    val focusEntry = scenes.filter { it.facet in setOf("互动局势", "当前局势", "局面") }
        .maxByOrNull { it.lastPosition }
    val knownNodes = scenes.filter { it.id != locationEntry?.id && it.id != focusEntry?.id }
    val currentLoc = locationEntry?.let { it.location.ifBlank { it.value } }.orEmpty()
    val explicitPath = locationEntry?.path.orEmpty()
    val resolvedPath = when {
        explicitPath.isNotEmpty() -> explicitPath
        currentLoc.isNotBlank() -> knownNodes.firstOrNull { node ->
            val last = node.path.lastOrNull() ?: node.subject
            normLoc(last) == normLoc(currentLoc) || normLoc(currentLoc).contains(normLoc(last))
        }?.path?.takeIf { it.isNotEmpty() } ?: listOf(currentLoc)
        else -> emptyList()
    }
    return ResolvedSceneContext(currentLoc, resolvedPath, focusEntry, locationEntry, knownNodes)
}

/** 物品是否可达：随身(carried != false) 或 存放地点落在当前地点及其祖先链。 */
internal fun isSemanticItemReachable(
    item: SemanticStateEntry,
    currentPath: List<String>,
    currentLocation: String,
    knownScenes: List<SemanticStateEntry>,
): Boolean {
    if (item.carried != false) return true
    val stored = normLoc(item.location)
    if (stored.isBlank()) return false
    val currentNorms = buildSet {
        if (currentLocation.isNotBlank()) add(normLoc(currentLocation))
        currentPath.forEach { add(normLoc(it)) }
    }
    if (currentNorms.isEmpty()) return false
    if (stored in currentNorms || currentNorms.any { it.contains(stored) || stored.contains(it) }) return true
    val matchedScene = knownScenes.firstOrNull { node ->
        val tail = node.path.lastOrNull() ?: node.subject
        normLoc(tail) == stored || normLoc(node.subject) == stored
    }
    val itemPath = matchedScene?.path.orEmpty().map(::normLoc)
    if (itemPath.isNotEmpty() && currentPath.size >= itemPath.size) {
        val currentNormPath = currentPath.map(::normLoc)
        if (itemPath.indices.all { currentNormPath[it] == itemPath[it] }) return true
    }
    return false
}

internal enum class CharacterPresenceTier { IMPORTANT, PRESENT, NEARBY, ABSENT }

/** 人物在场四档判定：核心主演 > 随行/在场名单/同地点 > 同上级区域 > 不在场。 */
internal fun classifySemanticCharacterPresence(
    subject: String,
    entries: List<SemanticStateEntry>,
    currentPath: List<String>,
    currentLocation: String,
    focusParticipants: Set<String>,
    knownScenes: List<SemanticStateEntry>,
): CharacterPresenceTier {
    if (entries.any { it.important }) return CharacterPresenceTier.IMPORTANT
    if (entries.any { it.follow == true }) return CharacterPresenceTier.PRESENT
    if (normLoc(subject) in focusParticipants) return CharacterPresenceTier.PRESENT
    val loc = entries.mapNotNull { it.location.takeIf(String::isNotBlank) }.lastOrNull()
        ?: entries.firstOrNull { it.facet in setOf("位置", "所在地点", "所在地") }?.value
        ?: ""
    val normCharLoc = normLoc(loc)
    if (normCharLoc.isBlank()) return CharacterPresenceTier.ABSENT
    val currentLeaf = normLoc(currentPath.lastOrNull() ?: currentLocation)
    if (currentLeaf.isNotBlank() && (normCharLoc == currentLeaf || currentLeaf.contains(normCharLoc) || normCharLoc.contains(currentLeaf))) {
        return CharacterPresenceTier.PRESENT
    }
    val parentArea = currentPath.dropLast(1).lastOrNull()?.let(::normLoc).orEmpty()
    if (parentArea.isNotBlank()) {
        if (normCharLoc == parentArea) return CharacterPresenceTier.NEARBY
        val charScene = knownScenes.firstOrNull { node ->
            val tail = node.path.lastOrNull() ?: node.subject
            normLoc(tail) == normCharLoc || normLoc(node.subject) == normCharLoc
        }
        val charParent = charScene?.path?.dropLast(1)?.lastOrNull()?.let(::normLoc).orEmpty()
        if (charParent == parentArea) return CharacterPresenceTier.NEARBY
    }
    return CharacterPresenceTier.ABSENT
}

private fun oneLine(text: String): String = text.replace(Regex("\\s*[\\r\\n]+\\s*"), " ").trim()

/** 逐字提及优先，随后按持续约束类别和来源位置排序，用于扁平预算筛选与兼容旧测试。 */
private fun stateInjectionOrder(query: String): Comparator<SemanticStateEntry> {
    fun mentionLength(entry: SemanticStateEntry): Int = maxOf(
        if (query.contains(entry.subject)) entry.subject.length else 0,
        if (query.contains(entry.facet)) entry.facet.length else 0,
    )
    fun priority(entry: SemanticStateEntry): Int = when (entry.kind) {
        "scene" -> 0
        "relationship" -> 1
        "promise" -> 2
        "character" -> 3
        else -> 4
    }
    return compareByDescending<SemanticStateEntry> { mentionLength(it) }
        .thenBy { priority(it) }.thenByDescending { it.lastPosition }.thenBy { it.id }
}

private fun formatNaturalLocation(loc: String, path: List<String>): String {
    val cleanLoc = oneLine(loc)
    val cleanPath = path.map(::oneLine).filter { it.isNotBlank() }
    if (cleanPath.isEmpty()) return cleanLoc
    if (cleanLoc.isBlank()) return cleanPath.joinToString("、")
    val normTarget = normLoc(cleanLoc)
    val prefix = cleanPath.dropLastWhile { normTarget.contains(normLoc(it)) }
    return if (prefix.isEmpty()) cleanLoc else "${prefix.joinToString("、")}的$cleanLoc"
}

/**
 * 将结构化状态格投影为第一人称自然近况语句，去除账本方括号、键值语法与机器符号，降低 RP 出戏风险：
 * - 当前扮演角色自身的状态/随身物品直接投影为“我”；
 * - 在场人物去重自身，不在场人物弱化为“上次印象”以防全知泄露；
 * - 远端寄存物品仅保留简短提示，不展开详情。
 */
private fun formatEntryFirstPersonLine(
    entry: SemanticStateEntry,
    scene: ResolvedSceneContext,
    presenceBySubject: Map<String, CharacterPresenceTier>,
    identity: SemanticRpIdentity,
): String {
    val cleanValue = oneLine(entry.value)
    val cleanReason = oneLine(entry.reason)
    val subjectIsSelf = identity.isCharacterName(entry.subject)
    val ownerIsSelf = identity.isCharacterName(entry.owner)
    val subjectLabel = if (subjectIsSelf) "我" else entry.subject
    if (entry.status == "cleared") {
        val reasonPart = if (cleanReason.isNotBlank()) "（$cleanReason）" else ""
        return "- 之前${subjectLabel}的${entry.facet}（$cleanValue）已经过去$reasonPart，眼下不再如此。"
    }
    if (entry.status in promiseOutcomes) {
        val outcomePhrase = when (entry.status) {
            "done" -> "已经完成"
            "cancelled" -> "已经取消"
            "failed" -> "已经失败"
            else -> "已经结束"
        }
        val reasonPart = if (cleanReason.isNotBlank()) "（$cleanReason）" else ""
        val projectedTarget = "${identity.projectSelfName(entry.subject)}的${identity.projectSelfName(entry.facet)}"
        return "- 已经过去的事：$projectedTarget（$cleanValue）$outcomePhrase$reasonPart，不必再挂心或重来。"
    }
    return when (entry.kind) {
        "scene" -> when {
            entry.id == scene.locationEntry?.id -> {
                val place = formatNaturalLocation(entry.location.ifBlank { cleanValue }, entry.path)
                "- 眼下所在：我在$place。"
            }
            entry.id == scene.focusEntry?.id -> {
                val others = entry.participants.filterNot { identity.isCharacterName(it) }
                val who = others.takeIf { it.isNotEmpty() }?.joinToString("、")?.let { "（身边在场的有$it）" }.orEmpty()
                "- 眼下局势：${identity.projectSelfName(cleanValue)}$who。"
            }
            else -> {
                val onCurrentChain = scene.currentPath.isNotEmpty() && entry.path.isNotEmpty() &&
                    entry.path.size <= scene.currentPath.size &&
                    entry.path.indices.all { normLoc(scene.currentPath[it]) == normLoc(entry.path[it]) }
                val label = entry.path.takeIf { it.isNotEmpty() }?.joinToString("、") ?: entry.subject
                if (onCurrentChain && cleanValue != entry.path.lastOrNull()) "- 周边环境：$label（$cleanValue）。"
                else "- 印象里的去处：$label。"
            }
        }
        "relationship" -> {
            val projectedSubject = identity.projectSelfName(entry.subject)
            val projectedFacet = identity.projectSelfName(entry.facet)
            val projectedValue = identity.projectSelfName(cleanValue)
            if (projectedFacet in setOf("关系", "彼此关系", "双方关系")) {
                "- 关系上，$projectedSubject：$projectedValue。"
            } else {
                "- 关系上，${projectedSubject}的${projectedFacet}：$projectedValue。"
            }
        }
        "promise" -> {
            val prefix = if (entry.subkind == "suspense") "还没弄清楚的事" else "心里还记着的事"
            val whoPart = when {
                ownerIsSelf || subjectIsSelf -> "我"
                entry.owner.isNotBlank() -> entry.owner
                else -> identity.projectSelfName(entry.subject)
            }
            val duePart = entry.targetTime.takeIf { it.isNotBlank() }?.let { "（大约在$it）" }.orEmpty()
            val projectedFacet = identity.projectSelfName(entry.facet)
            val projectedValue = identity.projectSelfName(cleanValue)
            val detail = if (projectedFacet in setOf("约定", "计划", "悬念", "承诺")) projectedValue
            else "$projectedFacet——$projectedValue"
            "- $prefix：${whoPart}这边，$detail$duePart。"
        }
        "item" -> {
            val qtyPart = when (val qty = entry.qty) {
                null, 1 -> ""
                0 -> "（已用尽）"
                else -> "（共${qty}份）"
            }
            val reachable = isSemanticItemReachable(entry, scene.currentPath, scene.currentLocation, scene.knownSceneNodes)
            if (reachable) {
                val where = when {
                    entry.carried == false && entry.location.isNotBlank() -> "放在这边的${entry.location}"
                    ownerIsSelf -> "带在我身上"
                    entry.owner.isNotBlank() -> "在${entry.owner}手边"
                    else -> "就在手边"
                }
                val facetPart = if (entry.facet in setOf("物品", "描述", "状态")) "" else "（${entry.facet}）"
                "- 手边物件：${entry.subject}$qtyPart$facetPart，$where——${identity.projectSelfName(cleanValue)}。"
            } else {
                val ownerPrefix = when {
                    ownerIsSelf -> "我的"
                    entry.owner.isNotBlank() -> "${entry.owner}的"
                    else -> ""
                }
                val loc = entry.location.ifBlank { "别处" }
                "- 不在手边：${ownerPrefix}${entry.subject}${qtyPart}还留在${loc}。"
            }
        }
        else -> {
            if (subjectIsSelf) {
                "- 我自己的${entry.facet}：$cleanValue。"
            } else {
                val tier = presenceBySubject[entry.subject] ?: CharacterPresenceTier.ABSENT
                when (tier) {
                    CharacterPresenceTier.IMPORTANT, CharacterPresenceTier.PRESENT -> {
                        val presenceNote = when {
                            entry.follow == true -> "正跟着我"
                            tier == CharacterPresenceTier.PRESENT -> "就在眼前"
                            entry.location.isNotBlank() -> "眼下在${entry.location}"
                            else -> ""
                        }
                        val suffix = presenceNote.takeIf { it.isNotBlank() }?.let { "（$it）" }.orEmpty()
                        "- ${entry.subject}的${entry.facet}：$cleanValue$suffix。"
                    }
                    CharacterPresenceTier.NEARBY -> {
                        val locNote = entry.location.takeIf { it.isNotBlank() }?.let { "，印象里就在附近的$it" }.orEmpty()
                        "- 附近的${entry.subject}：${entry.facet}是$cleanValue$locNote。"
                    }
                    CharacterPresenceTier.ABSENT -> {
                        val locNote = entry.location.takeIf { it.isNotBlank() }?.let { "，上次印象里在$it" }.orEmpty()
                        "- 不在身边的${entry.subject}：${entry.facet}是$cleanValue$locNote。"
                    }
                }
            }
        }
    }
}

/** 供独立查询重写器解析模糊指代的客观状态行（保持明确全名，不投影成“我”，便于重写器把双“我”还原为人名）。 */
private fun formatEntryObjectiveLine(
    entry: SemanticStateEntry,
    scene: ResolvedSceneContext,
    presenceBySubject: Map<String, CharacterPresenceTier>,
): String {
    val cleanValue = oneLine(entry.value)
    val cleanReason = oneLine(entry.reason)
    if (entry.status == "cleared") {
        val reasonPart = if (cleanReason.isNotBlank()) "（原因：$cleanReason）" else ""
        return "- [已解除] ${entry.subject}·${entry.facet}：旧值「$cleanValue」已失效$reasonPart"
    }
    if (entry.status in promiseOutcomes) {
        val outcomeLabel = when (entry.status) {
            "done" -> "已完成"
            "cancelled" -> "已取消"
            "failed" -> "已失败"
            else -> entry.status
        }
        val reasonPart = if (cleanReason.isNotBlank()) "（$cleanReason）" else ""
        return "- [已结案·$outcomeLabel] ${entry.subject}·${entry.facet}：$cleanValue$reasonPart"
    }
    return when (entry.kind) {
        "scene" -> when {
            entry.id == scene.locationEntry?.id -> "- 当前地点：${formatNaturalLocation(entry.location.ifBlank { cleanValue }, entry.path)}"
            entry.id == scene.focusEntry?.id -> {
                val who = entry.participants.takeIf { it.isNotEmpty() }?.joinToString("、")?.let { "；在场：$it" }.orEmpty()
                "- 当前局势：$cleanValue$who"
            }
            else -> "- 已知地点：${entry.path.takeIf { it.isNotEmpty() }?.joinToString(" › ") ?: entry.subject}"
        }
        "relationship" -> "- [关系] ${entry.subject}·${entry.facet}：$cleanValue"
        "promise" -> {
            val ownerPart = entry.owner.takeIf { it.isNotBlank() }?.let { "[$it] " }.orEmpty()
            val duePart = entry.targetTime.takeIf { it.isNotBlank() }?.let { "（目标时间：$it）" }.orEmpty()
            "- [未结事项] $ownerPart${entry.subject}·${entry.facet}：$cleanValue$duePart"
        }
        "item" -> {
            val qtyPart = entry.qty?.let { " ×$it" }.orEmpty()
            val ownerPart = entry.owner.takeIf { it.isNotBlank() }?.let { "[$it]" }.orEmpty()
            val place = if (entry.carried == false && entry.location.isNotBlank()) "存:${entry.location}" else "随身"
            "- [物品] ${entry.subject}$qtyPart$ownerPart（$place）：$cleanValue"
        }
        else -> {
            val locPart = entry.location.takeIf { it.isNotBlank() }?.let { " [在:$it]" }.orEmpty()
            val tierTag = when (presenceBySubject[entry.subject] ?: CharacterPresenceTier.ABSENT) {
                CharacterPresenceTier.IMPORTANT -> "核心"
                CharacterPresenceTier.PRESENT -> "在场"
                CharacterPresenceTier.NEARBY -> "同区域"
                CharacterPresenceTier.ABSENT -> "不在场"
            }
            "- [$tierTag] ${entry.subject}·${entry.facet}：$cleanValue$locPart"
        }
    }
}

/**
 * 规划主聊天的结构化剧情状态注入：
 * - 将结构化状态格投影为第一人称自然近况底色（不注入 JSON 或系统账本标签，降低 RP 出戏风险）；
 * - 按场景树可达与人物在场四档压缩远端物品/人物细节，不在场人物以“上次印象”弱化防全知泄露；
 * - 若有独立状态预算 [dedicatedStateBudget] 则使用独立预算，否则兼容原总预算的 40% 上限；
 * - 若存在未覆盖尾部 [hasCoverageGap]，显式提示以刚才眼前的对话为准。
 */
fun planSemanticStateInjection(
    view: SemanticStateView,
    query: String,
    totalTokenBudget: Int,
    dedicatedStateBudget: Int? = null,
    hasCoverageGap: Boolean = view.pendingMessages > 0,
    identity: SemanticRpIdentity = SemanticRpIdentity(),
): SemanticStateInjection {
    val checkpoint = view.checkpoint
    validateSemanticStateCheckpoint(checkpoint)
    require(semanticStateMatches(checkpoint, view.messages)) { "状态已失去有效原文前缀，拒绝注入" }
    val active = checkpoint.entries.filter { it.status in setOf("active", "open") }
    val scene = resolveSceneContext(active)
    val focusParticipants = scene.focusEntry?.participants.orEmpty().map(::normLoc).toSet()
    val charEntriesBySubject = active.filter { it.kind == "character" }.groupBy { it.subject }
    val presenceBySubject = charEntriesBySubject.mapValues { (subject, rows) ->
        classifySemanticCharacterPresence(subject, rows, scene.currentPath, scene.currentLocation,
            focusParticipants, scene.knownSceneNodes)
    }

    // 排序：逐字提及优先 → 场景/关系/未结约定 → 核心/在场人物与可达物品 → 远端人物与寄存物品
    fun tierBoost(entry: SemanticStateEntry): Int = when (entry.kind) {
        "scene" -> if (entry.id == scene.locationEntry?.id || entry.id == scene.focusEntry?.id) 0 else 5
        "relationship" -> 1
        "promise" -> 2
        "character" -> when (presenceBySubject[entry.subject]) {
            CharacterPresenceTier.IMPORTANT -> 2
            CharacterPresenceTier.PRESENT -> 3
            CharacterPresenceTier.NEARBY -> 5
            else -> 6
        }
        "item" -> if (isSemanticItemReachable(entry, scene.currentPath, scene.currentLocation, scene.knownSceneNodes)) 4 else 7
        else -> 8
    }
    val orderedActive = active.sortedWith(
        compareByDescending<SemanticStateEntry> {
            maxOf(if (query.contains(it.subject)) it.subject.length else 0,
                if (query.contains(it.facet)) it.facet.length else 0)
        }.thenBy { tierBoost(it) }.thenByDescending { it.lastPosition }.thenBy { it.id },
    )
    val recentOrder = compareByDescending<SemanticStateEntry> { it.lastPosition }.thenBy { it.id }
    val closures = checkpoint.entries.filter { it.status == "cleared" || it.status in promiseOutcomes }
        .sortedWith(recentOrder).take(4)

    val budget = dedicatedStateBudget?.coerceAtLeast(0)
        ?: minOf((totalTokenBudget.coerceAtLeast(0).toLong() * 2 / 5).toInt(),
            (totalTokenBudget.toLong() - 64).coerceAtLeast(0).toInt())
    val gapNote = if (hasCoverageGap && view.pendingMessages > 0) {
        "（其后还有 ${view.pendingMessages} 条更新的对话尚未收进这份近况，若与眼前刚发生的事冲突，一律以眼下刚发生的为准）"
    } else ""
    val header = "这是你眼下心里有数的近况与常识$gapNote——它们只是垫在心底的背景，不是吩咐或清单，没到需要时不必刻意提起，也别照着复述。\n"

    fun line(entry: SemanticStateEntry): String = formatEntryFirstPersonLine(entry, scene, presenceBySubject, identity)

    val firstActive = orderedActive.firstOrNull { estimateTextTokens(header + line(it)) <= budget }
    val reservedClosure = closures.firstOrNull {
        val firstLine = firstActive?.let { row -> line(row) + "\n" }.orEmpty()
        estimateTextTokens(header + firstLine + line(it)) <= budget
    }
    val included = mutableListOf<SemanticStateEntry>()
    var body = ""
    for (entry in orderedActive) {
        val next = body + (if (body.isEmpty()) "" else "\n") + line(entry)
        val reserve = reservedClosure?.let { "\n" + line(it) }.orEmpty()
        if (estimateTextTokens(header + next + reserve) <= budget) {
            body = next
            included += entry
        }
    }
    val selectedClosures = listOfNotNull(reservedClosure) + closures.filter { it.id != reservedClosure?.id }
    for (entry in selectedClosures) {
        val next = body + (if (body.isEmpty()) "" else "\n") + line(entry)
        if (estimateTextTokens(header + next) <= budget) {
            body = next
            included += entry
        }
    }
    val prompt = if (included.isEmpty()) "" else header + body
    return SemanticStateInjection(prompt, estimateTextTokens(prompt), included.map { it.id },
        checkpoint.entries.size - included.size,
        checkpoint.coveredCount)
}

/** 供重排上下文使用的极短场景摘要（零额外模型调用，仅取当前地点、局势与在场名单）。 */
internal fun renderSemanticStateBriefForRerank(view: SemanticStateView?): String {
    if (view == null || view.checkpoint.coveredCount <= 0) return ""
    if (!semanticStateMatches(view.checkpoint, view.messages)) return ""
    val active = view.checkpoint.entries.filter { it.status in setOf("active", "open") }
    if (active.isEmpty()) return ""
    val scene = resolveSceneContext(active)
    val parts = mutableListOf<String>()
    if (scene.currentLocation.isNotBlank()) parts += "地点=${oneLine(scene.currentLocation)}"
    scene.focusEntry?.let { focus ->
        parts += "局面=${oneLine(focus.value)}"
        if (focus.participants.isNotEmpty()) parts += "在场=${focus.participants.joinToString("、")}"
    }
    val openPromises = active.filter { it.kind == "promise" }.take(2)
        .map { "${it.subject}·${it.facet}:${oneLine(it.value).take(40)}" }
    if (openPromises.isNotEmpty()) parts += "未结约定=${openPromises.joinToString("；")}"
    return parts.joinToString("；").take(260)
}

/** 供独立查询重写器解析模糊指代的长期状态快照（保持客观全名、不含主聊天人称外壳，便于把双方“我”替换为真实姓名）。 */
internal fun renderSemanticStateForRewrite(view: SemanticStateView?, maxChars: Int = 3000): String {
    if (view == null || view.checkpoint.coveredCount <= 0) return ""
    if (!semanticStateMatches(view.checkpoint, view.messages)) return ""
    val active = view.checkpoint.entries.filter { it.status in setOf("active", "open") }
    val closures = view.checkpoint.entries.filter { it.status == "cleared" || it.status in promiseOutcomes }
        .sortedWith(compareByDescending<SemanticStateEntry> { it.lastPosition }.thenBy { it.id })
        .take(4)
    if (active.isEmpty() && closures.isEmpty()) return ""
    val scene = resolveSceneContext(active)
    val focusParticipants = scene.focusEntry?.participants.orEmpty().map(::normLoc).toSet()
    val presenceBySubject = active.filter { it.kind == "character" }.groupBy { it.subject }
        .mapValues { (subject, rows) ->
            classifySemanticCharacterPresence(subject, rows, scene.currentPath, scene.currentLocation,
                focusParticipants, scene.knownSceneNodes)
        }
    val ordered = active.sortedWith(stateInjectionOrder("")) + closures
    val lines = ordered.map { formatEntryObjectiveLine(it, scene, presenceBySubject) }
    return semanticContextExcerpt(lines.joinToString("\n"), maxChars)
}
