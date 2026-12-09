package me.rerere.rikkahub.data.memory.semantic

import androidx.room.withTransaction
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.generateTextComplete
import me.rerere.ai.ui.StreamCompletion
import me.rerere.rikkahub.data.ai.UsageRecorder
import me.rerere.rikkahub.data.ai.UsageSource
import me.rerere.rikkahub.data.ai.UsageTag
import me.rerere.rikkahub.data.ai.withoutMemoryOverrides
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.datastore.findModelById
import me.rerere.rikkahub.data.datastore.findProvider
import me.rerere.rikkahub.data.model.Conversation
import me.rerere.rikkahub.data.model.dialogueMessageNodes
import me.rerere.rikkahub.data.repository.ConversationRepository
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

data class SemanticDreamPending(val assistantId: String, val conversationId: String, val turns: Int)
/** changed 包括记忆条目与剧情状态格子的变化数；仅推进状态覆盖时可以为0。 */
data class SemanticDreamRun(val status: String, val processedSegments: Int = 0, val changed: Int = 0, val error: String? = null)

@Serializable
data class SemanticDreamRunState(
    val id: String, val conversationId: String, val status: String, val attempts: Int = 0,
    val nextRetryAt: Long = 0, val error: String? = null, val evidence: List<DreamSource> = emptyList(),
    val changed: Int = 0,
    val operation: String = "reflection", val selectedIds: List<String> = emptyList(),
    /** auto/periodic 由后台触发，manual/range 由用户点按触发。 */
    val trigger: String = "auto",
    val mode: String = "reflection", val baseStateRevision: String? = null,
)

@Serializable
private data class DreamEmbeddingTodo(val versions: Map<String, Int>, val hashes: Map<String, String>, val errors: Map<String, String> = emptyMap())

@Serializable
private data class DreamCursorManifest(val schemaVersion: Int = 1, val chunks: Int, val continuity: String, val successfulRuns: Int)

/** 手动和后台共用同一增量引擎、助手互斥、来源游标与持久失败记录。 */
class SemanticDreamManager(
    private val repository: SemanticMemoryRepository,
    private val conversationRepo: ConversationRepository,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder,
    private val jev: SemanticJevAssist,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val narrativeStore = SemanticNarrativeStateStore(repository)
    private val summaryStore = SemanticSummaryForestStore(repository)
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val running = ConcurrentHashMap<String, Pair<String?, Job>>()
    private data class RecallValidation(val key: String, val nextExpiry: Long)
    private val recallValidations = ConcurrentHashMap<String, RecallValidation>()
    private val recallValidationLocks = ConcurrentHashMap<String, Mutex>()
    private data class SourceSnapshot(val revision: Long, val conversation: Conversation, val messages: List<DreamMessage>)
    private class SnapshotCache : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<SnapshotCache>
        val snapshots = ConcurrentHashMap<String, SourceSnapshot>()
    }

    /** 一次运行内复用稳定原文快照；正常来源写入使缓存失效，正式提交仍持来源锁复查。 */
    private suspend fun sourceSnapshot(conversationId: String): SourceSnapshot? {
        val revision = conversationRepo.sourceRevision()
        val cache = currentCoroutineContext()[SnapshotCache]
        cache?.snapshots?.get(conversationId)?.takeIf { it.revision == revision }?.let { return it }
        val conversation = conversationRepo.getConversationById(Uuid.parse(conversationId)) ?: return null
        val snapshot = SourceSnapshot(revision, conversation, conversation.dreamMessages())
        if (revision == conversationRepo.sourceRevision()) cache?.snapshots?.set(conversationId, snapshot)
        return snapshot
    }

    init {
        repository.beforeRecall = { assistantId, conversationId -> prepareRecall(assistantId, conversationId) }
    }

    private suspend fun prepareRecall(assistantId: String, conversationId: String) =
        recallValidationLocks.getOrPut("$assistantId:$conversationId") { Mutex() }.withLock {
        val scopeKey = "$assistantId:$conversationId"
        val revisions = repository.dao.revisions(assistantId, conversationId)
        val key = dreamHash(conversationRepo.sourceRevision().toString() + revisions.joinToString {
            "${it.id}:${it.contentVersion}:${it.contentHash}:${it.status}:${it.isCore}:${it.expiresAt}"
        })
        val now = System.currentTimeMillis()
        val cached = recallValidations[scopeKey]
        if (cached?.key == key && now < cached.nextExpiry) return@withLock
        reconcileSources(assistantId, conversationId)
        maintainLifecycle(assistantId, conversationId)
        // 保存检查前的修订，期间发生的来源或原子改动会在下一次检查使其失效。
        recallValidations[scopeKey] = RecallValidation(key, revisions.filter { !it.isCore && it.status == "active" }
            .mapNotNull { it.expiresAt }.filter { it > now }.minOrNull() ?: Long.MAX_VALUE)
    }

    private suspend fun config(assistantId: String): SemanticMemorySettings =
        repository.assistantSettings(assistantId)?.takeIf { it.enabled } ?: error("助手语义记忆未启用")

    private suspend fun conversations(assistantId: String, conversationId: String? = null): List<Conversation> =
        if (conversationId == null) conversationRepo.getConversationsOfAssistant(Uuid.parse(assistantId)).first().sortedBy { it.createAt }
        else listOfNotNull(sourceSnapshot(conversationId)?.conversation?.takeIf { it.assistantId.toString() == assistantId })

    private suspend fun hasPending(conversation: Conversation): Boolean =
        sourceSnapshot(conversation.id.toString())?.let { pendingOf(it.conversation) } != null

    suspend fun pendingOf(conversation: Conversation): SemanticDreamPending? {
        val assistantId = conversation.assistantId.toString()
        val config = repository.assistantSettings(assistantId)?.takeIf { it.enabled } ?: return null
        val messages = conversation.dreamMessages()
        val conversationId = conversation.id.toString()
        val cursor = cursor(assistantId, conversationId)
        val memoryWindow = window(conversationId, messages, cursor)
        val stateWindow = if (config.narrativeStateEnabled) {
            val view = narrativeStore.read(assistantId, conversationId, messages)
            semanticStateWindow(conversationId, messages, view.checkpoint.coveredCount)
        } else null
        if (memoryWindow == null && stateWindow == null) return null
        val count = maxOf(if (memoryWindow != null) dreamHistory(messages, cursor).pendingTurns else 0,
            stateWindow?.completeTurns ?: 0)
        return SemanticDreamPending(assistantId, conversationId, count)
    }

    suspend fun history(assistantId: String, conversationId: String): SemanticDreamHistory? {
        val snapshot = sourceSnapshot(conversationId)?.takeIf { it.conversation.assistantId.toString() == assistantId } ?: return null
        return dreamHistory(snapshot.messages, cursor(assistantId, conversationId))
    }

    /** 只读当前助手和当前分支的有效检查点；未完成原文的覆盖缺口也保留给界面。 */
    suspend fun narrativeState(assistantId: String, conversationId: String): SemanticStateView =
        conversationRepo.withSourceLock {
            val conversation = conversationRepo.getConversationById(Uuid.parse(conversationId))
                ?.takeIf { it.assistantId.toString() == assistantId } ?: error("当前对话已删除或移出助手")
            narrativeStore.read(assistantId, conversationId, conversation.dreamMessages())
        }

    /** 只读当前分支上的可逆分级摘要森林视图（L0/L1/L2），不修改或删除任何旧分支节点。 */
    suspend fun summaryView(assistantId: String, conversationId: String): SemanticSummaryView =
        conversationRepo.withSourceLock {
            val conversation = conversationRepo.getConversationById(Uuid.parse(conversationId))
                ?.takeIf { it.assistantId.toString() == assistantId } ?: error("当前对话已删除或移出助手")
            summaryStore.readView(assistantId, conversationId, conversation.dreamMessages())
        }

    /** 手动触发一次分级摘要上层压缩（L0 -> L1 -> L2）；底层节点全部保留。 */
    suspend fun consolidateSummaries(assistantId: String, conversationId: String): Int =
        exclusive(assistantId, conversationId) {
            val settings = config(assistantId)
            if (!settings.tieredSummaryEnabled) return@exclusive 0
            consolidateSummaryForestLocked(assistantId, conversationId, settings)
        }

    suspend fun selectRange(assistantId: String, conversationId: String, startMessageId: String? = null,
        endMessageId: String? = null): SemanticDreamRange {
        val messages = sourceSnapshot(conversationId)?.takeIf { it.conversation.assistantId.toString() == assistantId }?.messages
            ?: error("当前对话已删除或移出助手")
        require(messages.isNotEmpty()) { "当前窗口还没有可总结的原文" }
        return SemanticDreamRange(Uuid.random().toString(), startMessageId ?: messages.first().messageId,
            endMessageId ?: messages.last().messageId).also { it.positions(messages) }
    }

    suspend fun pendingAssistants(): List<String> = settingsStore.awaitLoaded().assistants
        .filter { it.semanticMemory.enabled && it.semanticMemory.dream.automatic }.map { it.id.toString() }
        .filter { id -> conversations(id).any { hasPending(it) } || repository.dao.jobHeaders(id).any { it.kind == "dream_embedding" } }

    suspend fun runs(assistantId: String, conversationId: String? = null): List<SemanticDreamRunState> =
        repository.dao.jobsOfKind(assistantId, "dream_run", conversationId).map { job ->
            val state = json.decodeFromString<SemanticDreamRunState>(job.payloadJson)
            if (state.status == "running" && running[assistantId] == null) {
                state.copy(status = "interrupted", error = "上次进程中断，来源游标保留").also { putRun(assistantId, it) }
            } else state
        }

    suspend fun cancel(assistantId: String, conversationId: String? = null) {
        running[assistantId]?.takeIf { conversationId == null || it.first == conversationId }?.second?.cancel()
    }

    /** 只暴露修订号，供预算预览在挂起读取之后核验来源。 */
    fun sourceRevision(): Long = conversationRepo.sourceRevision()

    /** planner 专用类型化读取；来源锁下确认助手与当前分支，不进入原文快照缓存。 */
    suspend fun sourceMessages(assistantId: String, conversationId: String): List<DreamMessage> =
        conversationRepo.withSourceLock {
            conversationRepo.getConversationById(Uuid.parse(conversationId))
                ?.takeIf { it.assistantId.toString() == assistantId }?.dreamMessages().orEmpty()
        }

    suspend fun readSources(assistantId: String, conversationId: String, memoryId: String): String {
        val memory = repository.get(assistantId, conversationId, memoryId) ?: error("记忆已删除")
        val sources = dreamSources(memory)
        if (sources.isEmpty()) return "此条目没有可定位到原始消息的自动来源；手动内容及导入的未知来源保留在元数据中。"
        return sources.map { source ->
            val conversation = runCatching { Uuid.parse(source.conversationId) }.getOrNull()?.let { conversationRepo.getConversationById(it) }
                ?.takeIf { it.assistantId.toString() == assistantId }
            val node = conversation?.messageNodes?.find { it.id.toString() == source.nodeId }
            val message = node?.messages?.find { it.id.toString() == source.messageId }
            val selected = node?.currentMessage?.id == message?.id
            val verified = conversation?.let { validDreamSources(listOf(source), it.dreamMessages()) } == true
            val text = message?.toText()
            val excerpt = if (text == null) "原始消息已删除或对话已移出当前助手"
                else if (source.start >= 0 && source.end in source.start..text.length) text.substring(source.start, source.end) else "原文已修改，原偏移不再有效"
            "对话 ${source.conversationId}\n消息 ${source.messageId} · ${source.role} · ${source.createdAtText ?: java.time.Instant.ofEpochMilli(source.createdAt)}\n" +
                "偏移 ${source.start}—${source.end} · ${if (source.valid && selected && verified) "当前来源" else "已撤销或旧分支来源"}\n$excerpt"
        }.joinToString("\n\n")
    }

    /** 不指定窗口时依次处理助手的各个独立库，用于助手设置页和定期巡检。 */
    suspend fun runAssistant(assistantId: String, automatic: Boolean = false, conversationId: String? = null): SemanticDreamRun =
        exclusive(assistantId, conversationId) {
        var segments = 0
        var changed = 0
        val settings = config(assistantId)
        if (automatic && !settings.dream.automatic) return@exclusive SemanticDreamRun("cancelled")
        reconcileSources(assistantId, conversationId)
        maintainLifecycle(assistantId, conversationId)
        drainEmbedding(assistantId, conversationId)
        for (conversation in conversations(assistantId, conversationId)) {
            val before = if (automatic) cursor(assistantId, conversation.id.toString()).successfulRuns else 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val result = process(assistantId, conversation.id.toString(), automatic) ?: break
                segments += result.processedSegments
                changed += result.changed
                if (result.status != "completed") return@exclusive result.copy(processedSegments = segments, changed = changed)
            }
            if (automatic && cursor(assistantId, conversation.id.toString()).successfulRuns > before)
                autoOrganize(assistantId, conversation.id.toString(), settings)
        }
        val remaining = conversations(assistantId, conversationId).any { hasPending(it) }
        SemanticDreamRun(if (remaining) "pending" else "completed", segments, changed)
    }

    suspend fun runConversation(assistantId: String, conversationId: String): SemanticDreamRun = exclusive(assistantId, conversationId) {
        reconcileSources(assistantId, conversationId)
        process(assistantId, conversationId, false, trigger = "manual") ?: SemanticDreamRun("completed")
    }

    /** 固定点击时的起止消息；手动总结按设置里的轮数分块，0 表示整段一次请求。 */
    suspend fun runRange(assistantId: String, conversationId: String, range: SemanticDreamRange): SemanticDreamRun =
        exclusive(assistantId, conversationId) {
            val settings = config(assistantId)
            reconcileSources(assistantId, conversationId)
            maintainLifecycle(assistantId, conversationId)
            var segments = 0
            var changed = 0
            while (true) {
                currentCoroutineContext().ensureActive()
                val result = process(assistantId, conversationId, false, range, trigger = "range") ?: break
                segments += result.processedSegments
                changed += result.changed
                if (result.status != "completed") return@exclusive result.copy(processedSegments = segments, changed = changed)
            }
            val snapshot = sourceSnapshot(conversationId)?.takeIf { it.conversation.assistantId.toString() == assistantId }
                ?: error("当前对话已删除或移出助手")
            val positions = range.positions(snapshot.messages)
            val remaining = window(conversationId, snapshot.messages, cursor(assistantId, conversationId, range.id),
                positions, includeIncomplete = true, maxTurns = settings.dream.manualChunkTurns) != null
            SemanticDreamRun(if (remaining) "pending" else "completed", segments, changed)
        }

    private suspend fun <T> exclusive(assistantId: String, conversationId: String? = null, block: suspend () -> T): T =
        locks.getOrPut(assistantId) { Mutex() }.withLock {
            val run = conversationId to currentCoroutineContext().job
            running[assistantId] = run
            try { withContext(SnapshotCache()) { block() } } finally { running.remove(assistantId, run) }
        }

    private fun cursorId(assistantId: String, conversationId: String, rangeId: String? = null) =
        "dream_cursor:$assistantId:$conversationId" + (rangeId?.let { ":range:$it" } ?: "")

    private suspend fun cursor(assistantId: String, conversationId: String, rangeId: String? = null): DreamCursor {
        val id = cursorId(assistantId, conversationId, rangeId)
        val job = repository.dao.getJob(id) ?: return DreamCursor()
        val manifest = json.decodeFromString<DreamCursorManifest>(job.payloadJson)
        require(manifest.schemaVersion == 1 && manifest.chunks >= 0) { "做梦游标格式无效" }
        val sources = (0 until manifest.chunks).flatMap { index ->
            val chunk = repository.dao.getJob("$id:sources:$index") ?: error("做梦来源分片缺失")
            json.decodeFromString<List<DreamSource>>(chunk.payloadJson)
        }
        return DreamCursor(sources, manifest.continuity, manifest.successfulRuns)
    }

    /** 来源按最多50条存储分片，避免长历史游标变成超大 CursorWindow 单行。 */
    private suspend fun putCursor(assistantId: String, conversationId: String, cursor: DreamCursor, rangeId: String? = null) {
        val id = cursorId(assistantId, conversationId, rangeId)
        val chunks = cursor.processed.chunked(50)
        val old = repository.dao.getJob(id)?.let { json.decodeFromString<DreamCursorManifest>(it.payloadJson) }
        chunks.forEachIndexed { index, sources ->
            val key = "$id:sources:$index"
            val payload = json.encodeToString(sources)
            if (repository.dao.getJob(key)?.payloadJson != payload)
                repository.dao.putJob(SemanticJobEntity(key, assistantId, "dream_cursor_sources", payload, conversationId = conversationId))
        }
        for (index in chunks.size until (old?.chunks ?: 0)) repository.dao.deleteJob("$id:sources:$index")
        repository.dao.putJob(SemanticJobEntity(id, assistantId, "dream_cursor", json.encodeToString(
            DreamCursorManifest(chunks = chunks.size, continuity = cursor.continuity, successfulRuns = cursor.successfulRuns)),
            conversationId = conversationId))
    }

    /** 不按 token 截断：自动做梦取全部待处理轮次，手动总结按用户填的轮数分块（0 不分块）。 */
    private fun window(id: String, messages: List<DreamMessage>, cursor: DreamCursor,
        positions: IntRange = 0..messages.lastIndex, includeIncomplete: Boolean = false,
        maxTurns: Int = 0): DreamWindow? = dreamWindow(id, messages, cursor, maxTurns,
            firstPosition = positions.first, lastPosition = positions.last, includeIncomplete = includeIncomplete)

    private suspend fun process(assistantId: String, conversationId: String, automatic: Boolean,
        range: SemanticDreamRange? = null, trigger: String = if (automatic) "auto" else "manual"): SemanticDreamRun? {
        val config = config(assistantId)
        if (automatic && !config.dream.automatic) return SemanticDreamRun("cancelled")
        val snapshot = sourceSnapshot(conversationId)?.takeIf { it.conversation.assistantId.toString() == assistantId } ?: return null
        val conversation = snapshot.conversation
        val oldCursor = cursor(assistantId, conversationId)
        val progressCursor = if (range == null) oldCursor else cursor(assistantId, conversationId, range.id)
        val positions = range?.positions(snapshot.messages) ?: (0..snapshot.messages.lastIndex)
        // 自动做梦一次取全部待处理轮次；手动按设置里的分块轮数，0 表示整段一次请求。
        val checkpoint = if (config.narrativeStateEnabled && range == null)
            narrativeStore.read(assistantId, conversationId, snapshot.messages).checkpoint else null
        val plan = planSemanticDreamState(conversationId, snapshot.messages, progressCursor, checkpoint,
            maxTurns = if (automatic) 0 else config.dream.manualChunkTurns,
            positions = positions, includeIncomplete = range != null) ?: return null
        val window = plan.window
        val modelSettings = settingsStore.awaitLoaded()
        val assistantObj = modelSettings.assistants.find { it.id.toString() == assistantId }
            ?: error("助手已删除")
        val stream = assistantObj.compressionMemoryStream
        val rpIdentity = resolveSemanticRpIdentity(assistantObj, modelSettings)
        val modelId = config.dream.modelId ?: modelSettings.chatModelId
        val model = modelId?.let { modelSettings.findModelById(it) } ?: error("做梦模型已失效，请重新选择")
        val providerSetting = model.findProvider(modelSettings.providers)?.takeIf { it.enabled }
            ?.copyProvider() ?: error("做梦提供商已失效")
        val captureEpisodeSummary = config.tieredSummaryEnabled && !plan.stateOnly && range == null
        val signature = dreamHash(stream.toString() + json.encodeToString(config.dream) + json.encodeToString(providerSetting) +
            json.encodeToString(model) +
            (if (config.narrativeStateEnabled) ":narrative_state" else "") +
            (if (captureEpisodeSummary) ":tiered_summary" else ""))
        val cursorRevision = dreamHash(json.encodeToString(oldCursor))
        val modeRevision = if (checkpoint == null) "" else ":${plan.mode}:${checkpoint.revision}:${plan.updateState}"
        val runId = "dream_run:" + dreamHash("$assistantId:$conversationId:${range?.id ?: ""}:${window.evidence.joinToString { it.evidenceId }}:$signature:$cursorRevision$modeRevision")
        val previous = repository.dao.getJob(runId)?.let { json.decodeFromString<SemanticDreamRunState>(it.payloadJson) }
        if (previous?.status == "completed") return SemanticDreamRun("failed", error = "运行已经提交但来源游标不匹配，请检查恢复来源")
        val now = System.currentTimeMillis()
        // 同一片窗口的失败按指数退避一直重试，不做「达到上限就永久放弃」。
        if (automatic && previous?.status == "failed" && previous.nextRetryAt > now) return SemanticDreamRun("pending")
        val attempts = if (!automatic && previous?.status in setOf("failed", "cancelled")) 1 else (previous?.attempts ?: 0) + 1
        val state = SemanticDreamRunState(runId, conversationId, "running", attempts,
            evidence = window.evidence, trigger = trigger, mode = plan.mode, baseStateRevision = checkpoint?.revision)
        putRun(assistantId, state)
        var committed = false
        var committedChanges = 0
        try {
            val query = window.evidence.filter { it.role == "user" }.joinToString("\n") {
                snapshot.messages[it.position].text.substring(it.start, it.end)
            }.take(2000)
            val recalled = if (!plan.stateOnly && query.isNotBlank()) {
                val result = repository.recall(assistantId, conversationId, query, config)
                jev.rerankRecall(assistantId, conversationId, query, window.context, config, result,
                    identity = rpIdentity).hits.map { it.memory }
            } else emptyList()
            val core = if (plan.stateOnly) emptyList() else repository.list(assistantId, conversationId)
                .filter { it.isCore && it.status == "active" }.take(config.coreBudget)
            val candidates = (recalled + core).distinctBy { it.id }
            val references = SemanticDreamReferences(window.evidence, candidates.map { it.id }, checkpoint)
            val systemPrompt = config.dream.reflectionSystemPrompt(narrativeStateEnabled = checkpoint != null,
                stateOnly = plan.stateOnly, updateState = plan.updateState,
                tieredSummaryEnabled = captureEpisodeSummary)
            // 旧事实只用于比较，不做条数或长度截断；相关候选由召回与核心名额决定。
            val oldContext = candidates.joinToString("\n") {
                val evidence = dreamSources(it).filter { source -> source.valid }.maxByOrNull { source -> source.createdAt }
                "[旧事实 id=${references.memoryId(it.id)} version=${it.contentVersion} scope=${dreamMetadata(it)["scope"] ?: "unknown"} latestEvidence=${evidence?.createdAtText ?: evidence?.createdAt ?: "unknown"}] ${it.content}"
            }
            val stateContext = checkpoint?.let {
                "[剧情状态基础版本 baseRevision=${references.baseRevision}，截至前${it.coveredCount}条原文]\n" +
                    renderSemanticStateForExtraction(it, references::stateId, checkNotNull(references.baseRevision)) + "\n"
            }.orEmpty()
            val transcript = renderDreamTranscript(window.evidence, snapshot.messages, references::evidenceId)
            val identityHeader = rpIdentity.mappingBlock(includePersona = true, maxPersonaChars = 400)
                .takeIf { it.isNotBlank() }?.let { "$it\n" }.orEmpty()
            val input = if (plan.stateOnly) identityHeader + stateContext + transcript else
                identityHeader +
                    "[上一片衔接状态，仅用于理解]\n${window.nextCursor.continuity}\n[重叠原文，仅用于理解]\n${window.context}\n[相关旧记忆，仅用于比较]\n$oldContext\n" +
                    stateContext + transcript
            val params = TextGenerationParams(model = model, temperature = config.dream.temperature.toFloat(),
                reasoningLevel = ReasoningLevel.valueOf(config.dream.reasoningLevel.uppercase()),
                customHeaders = model.customHeaders,
                customBody = model.customBodies.withoutMemoryOverrides(), sessionId = runId)
            val response = usageRecorder.wrap(providerManager.getProviderByType(providerSetting),
                UsageTag(UsageSource.MEMORY, Uuid.parse(assistantId), conversation.id))
                .generateTextComplete(providerSetting, listOf(UIMessage.system(systemPrompt), UIMessage.user(input)), params, stream)
            val draft = references.parseDraft(response.message.toText(), plan.stateOnly,
                allowEpisodeSummary = captureEpisodeSummary)
            require(plan.updateState || draft.state?.changes.isNullOrEmpty()) { "非连续记忆窗口不能修改全局剧情状态" }
            var changed = 0
            conversationRepo.withSourceLock {
                require(config(assistantId) == config) { "做梦设置或模式已变化" }
                val liveSettings = settingsStore.awaitLoaded()
                require(liveSettings.assistants.find { it.id.toString() == assistantId }?.compressionMemoryStream == stream) { "压缩／记忆流式设置已变化" }
                val liveModel = liveSettings.findModelById(model.id)
                val liveProvider = liveModel?.findProvider(liveSettings.providers)
                require(liveModel != null && liveProvider != null && dreamHash(stream.toString() + json.encodeToString(config.dream) +
                    json.encodeToString(liveProvider.copyProvider()) + json.encodeToString(liveModel) +
                    (if (config.narrativeStateEnabled) ":narrative_state" else "") +
                    (if (captureEpisodeSummary) ":tiered_summary" else "")) == signature) { "做梦模型或端点已变化" }
                val latest = sourceSnapshot(conversationId)?.takeIf { it.conversation.assistantId.toString() == assistantId }
                    ?: error("来源对话已删除或换助手")
                range?.positions(latest.messages)
                require(validDreamSources(window.nextCursor.processed, latest.messages)) { "来源消息已编辑或切换分支" }
                repository.database.withTransaction {
                    currentCoroutineContext().ensureActive()
                    require(config(assistantId) == config) { "做梦设置或模式已变化" }
                    require(cursor(assistantId, conversationId) == oldCursor) { "做梦游标已变化" }
                    if (range != null) require(cursor(assistantId, conversationId, range.id) == progressCursor) { "手动范围进度已变化" }
                    if (checkpoint != null) require(
                        narrativeStore.read(assistantId, conversationId, latest.messages).checkpoint == checkpoint
                    ) { "剧情状态基础版本或覆盖已变化" }
                    val nextState = if (plan.updateState) planSemanticStateChanges(checkNotNull(checkpoint),
                        checkNotNull(draft.state), window, latest.messages) else null
                    val mutations = if (plan.stateOnly) emptyList() else planDreamChanges(assistantId, runId, draft,
                        window, repository.list(assistantId, conversationId), config.dream, now)
                    if (checkpoint != null) {
                        val commitSettings = settingsStore.awaitLoaded()
                        require(config(assistantId) == config &&
                            commitSettings.assistants.find { it.id.toString() == assistantId }?.compressionMemoryStream == stream
                        ) { "做梦设置或流式模式已变化" }
                        val commitModel = commitSettings.findModelById(model.id)
                        require(commitModel == model && commitModel?.findProvider(commitSettings.providers)?.copyProvider() == providerSetting
                        ) { "做梦模型或端点已变化" }
                        require(conversationRepo.sourceRevision() == latest.revision) { "来源修订已变化" }
                        currentCoroutineContext().ensureActive()
                    }
                    applyMutations(mutations)
                    changed = mutations.size + if (nextState != null) checkNotNull(draft.state).changes.size else 0
                    if (nextState != null) narrativeStore.put(nextState)
                    if (captureEpisodeSummary && draft.episodeSummary != null && draft.episodeSummary.summary.isNotBlank()) {
                        val l0Node = createL0SummaryNode(assistantId, conversationId, draft.episodeSummary, window.evidence, now)
                        summaryStore.put(l0Node)
                    }
                    if (!plan.stateOnly) {
                        val nextCursor = (if (range == null) window.nextCursor else
                            mergeDreamCoverage(latest.messages, oldCursor, window.evidence)).copy(
                            continuity = if (range == null) draft.continuity ?: window.nextCursor.continuity else "",
                            successfulRuns = oldCursor.successfulRuns + 1)
                        putCursor(assistantId, conversationId, nextCursor)
                        if (range != null) putCursor(assistantId, conversationId, window.nextCursor.copy(
                            continuity = draft.continuity ?: window.nextCursor.continuity,
                            successfulRuns = progressCursor.successfulRuns + 1), range.id)
                    }
                    val versions = mutations.filter { it.after.status == "active" && it.after.embedding == null }.associate { it.after.id to it.after.contentVersion }
                    if (versions.isNotEmpty()) repository.dao.putJob(SemanticJobEntity("dream_embedding:$runId", assistantId,
                        "dream_embedding", json.encodeToString(DreamEmbeddingTodo(versions,
                            mutations.filter { it.after.id in versions }.associate { it.after.id to it.after.contentHash })),
                        conversationId = conversationId))
                    putRun(assistantId, state.copy(status = "completed", changed = changed))
                }
                committed = true
                committedChanges = changed
            }
            if (!plan.stateOnly) drainEmbedding(assistantId, conversationId)
            if (captureEpisodeSummary) {
                runCatching { consolidateSummaryForestLocked(assistantId, conversationId, config) }
            }
            return SemanticDreamRun("completed", 1, changed)
        } catch (cancel: CancellationException) {
            if (!committed) preserveOrCancel(assistantId, state, "已取消，来源游标未推进")
            throw cancel
        } catch (error: Exception) {
            val durable = completedRun(runId)
            if (durable != null) return SemanticDreamRun("completed", 1, durable.changed, "内容已提交，后续向量状态可从待办查看")
            if (committed) return SemanticDreamRun("completed", 1, committedChanges, "内容已提交，向量待办保留")
            val safe = dreamFailureText(error)
            putRun(assistantId, state.copy(status = "failed", error = safe, nextRetryAt = now + retryDelay(attempts)))
            return SemanticDreamRun("failed", error = safe)
        }
    }

    private suspend fun putRun(assistantId: String, state: SemanticDreamRunState) = repository.dao.putJob(
        SemanticJobEntity(state.id, assistantId, "dream_run", json.encodeToString(state), conversationId = state.conversationId))

    private suspend fun completedRun(id: String): SemanticDreamRunState? = repository.dao.getJob(id)?.let {
        json.decodeFromString<SemanticDreamRunState>(it.payloadJson).takeIf { run -> run.status == "completed" }
    }

    /** Room 已提交后回到调用方仍可能收到取消，不能覆盖事务里的完成证据。 */
    private suspend fun preserveOrCancel(assistantId: String, state: SemanticDreamRunState, error: String) = withContext(NonCancellable) {
        try {
            if (completedRun(state.id) == null) putRun(assistantId, state.copy(status = "cancelled", error = error))
        } catch (_: Exception) {
            // 数据库不可读时保留原运行记录，重启诊断按未知中断处理。
        }
    }

    private suspend fun applyMutations(mutations: List<DreamMutation>) {
        mutations.forEach { mutation ->
            val current = repository.dao.get(mutation.after.assistantId, mutation.after.conversationId, mutation.after.id)
            require(current?.contentVersion == mutation.before?.contentVersion && current?.contentHash == mutation.before?.contentHash) { "记忆已被其他入口修改" }
            if (current == null) repository.dao.insert(mutation.after) else repository.dao.put(mutation.after)
        }
    }

    suspend fun retryEmbedding(assistantId: String, conversationId: String) =
        exclusive(assistantId, conversationId) { drainEmbedding(assistantId, conversationId) }

    /** 待办之外的活跃条目也补齐向量：不靠排队，每次做梦起手就把缺口补上。 */
    private suspend fun drainEmbedding(assistantId: String, conversationId: String? = null) {
        val settings = config(assistantId)
        if (settings.embeddingModelId == null) return
        val base = runCatching { repository.fingerprint(settings) }.getOrNull() ?: return
        repository.dao.jobsOfKind(assistantId, "dream_embedding", conversationId).forEach { job ->
            val targetConversation = checkNotNull(job.conversationId)
            val todo = json.decodeFromString<DreamEmbeddingTodo>(job.payloadJson)
            val versions = todo.versions.keys.mapNotNull { id -> repository.get(assistantId, targetConversation, id)?.takeIf {
                it.contentHash == todo.hashes[id] && it.status == "active" &&
                    (it.isCore || it.expiresAt == null || it.expiresAt > System.currentTimeMillis())
            }?.let { id to it.contentVersion } }.toMap()
            val errors = linkedMapOf<String, String>()
            versions.keys.chunked(50).forEach { ids -> repository.embed(assistantId, targetConversation, ids, settings, "dream", expectedVersions = versions)
                .forEach { (id, error) -> if (error != null) errors[id] = error } }
            val remaining = versions.filterKeys { it in errors }
            if (remaining.isEmpty()) repository.dao.deleteJob(job.id)
            else repository.dao.putJob(job.copy(payloadJson = json.encodeToString(DreamEmbeddingTodo(remaining,
                todo.hashes.filterKeys { it in remaining }, errors)), updatedAt = System.currentTimeMillis()))
        }
        // 兜底扫描：本次窗口里所有该有向量却没有的活跃条目，一并补上，避免长期留一小撮未向量化。
        val now = System.currentTimeMillis()
        val missing = scopedMemories(assistantId, conversationId).filter {
            it.status == "active" && (it.isCore || it.expiresAt == null || it.expiresAt > now) &&
                !repository.validVector(it, base, settings.dimensions)
        }
        if (missing.isEmpty()) return
        runCatching {
            missing.groupBy { it.conversationId }.forEach { (target, entries) ->
                entries.map { it.id }.chunked(50).forEach { ids ->
                    repository.embed(assistantId, target, ids, settings, "dream",
                        expectedVersions = entries.filter { it.id in ids }.associate { it.id to it.contentVersion })
                }
            }
        }
    }

    private suspend fun scopedMemories(assistantId: String, conversationId: String?) =
        if (conversationId == null) repository.dao.listOfAssistant(assistantId) else repository.list(assistantId, conversationId)

    /** 在持有助手互斥锁期间按阈值自动级联压缩 L0 -> L1 -> L2；任意批次失败不影响已提交的底层节点。 */
    private suspend fun consolidateSummaryForestLocked(
        assistantId: String,
        conversationId: String,
        settings: SemanticMemorySettings,
    ): Int {
        val normalized = settings.normalized()
        if (!normalized.tieredSummaryEnabled) return 0
        val modelSettings = settingsStore.awaitLoaded()
        val assistantObj = modelSettings.assistants.find { it.id.toString() == assistantId }
        val stream = assistantObj?.compressionMemoryStream ?: false
        val rpIdentity = assistantObj?.let { resolveSemanticRpIdentity(it, modelSettings) } ?: SemanticRpIdentity()
        val modelId = normalized.tieredSummaryModelId ?: normalized.dream.modelId ?: modelSettings.chatModelId
        val model = modelId?.let { modelSettings.findModelById(it) } ?: return 0
        val providerSetting = model.findProvider(modelSettings.providers)?.takeIf { it.enabled }?.copyProvider() ?: return 0

        var created = 0
        for (targetLevel in listOf(1, 2)) {
            val batchSize = if (targetLevel == 1) normalized.tieredSummaryL1BatchSize else normalized.tieredSummaryL2BatchSize
            repeat(6) {
                currentCoroutineContext().ensureActive()
                val view = summaryView(assistantId, conversationId)
                val batch = planSummaryConsolidationBatch(
                    view = view,
                    targetLevel = targetLevel,
                    batchSize = batchSize,
                    keepRecentL0 = normalized.tieredSummaryKeepRecentL0,
                )
                if (batch.isEmpty()) return@repeat
                val (systemPrompt, userBody) = buildTieredSummaryConsolidationMessages(targetLevel, batch, rpIdentity)
                val params = TextGenerationParams(
                    model = model,
                    temperature = 0.1f,
                    maxTokens = 900,
                    reasoningLevel = ReasoningLevel.OFF,
                    customHeaders = model.customHeaders,
                    customBody = model.customBodies.withoutMemoryOverrides(),
                )
                val response = usageRecorder.wrap(
                    providerManager.getProviderByType(providerSetting),
                    UsageTag(UsageSource.MEMORY, Uuid.parse(assistantId), Uuid.parse(conversationId)),
                ).generateTextComplete(
                    providerSetting,
                    listOf(UIMessage.system(systemPrompt), UIMessage.user(userBody)),
                    params,
                    stream,
                )
                val draft = parseTieredSummaryResponse(response.message.toText())
                val compressed = createCompressedSummaryNode(
                    assistantId = assistantId,
                    conversationId = conversationId,
                    level = targetLevel,
                    children = batch,
                    draft = draft,
                    createdAt = System.currentTimeMillis(),
                )
                var persisted = false
                conversationRepo.withSourceLock {
                    val latestConv = conversationRepo.getConversationById(Uuid.parse(conversationId))
                        ?.takeIf { it.assistantId.toString() == assistantId } ?: return@withSourceLock
                    val latestView = summaryStore.readView(assistantId, conversationId, latestConv.dreamMessages())
                    if (batch.all { latestView.intactById[it.id] == true }) {
                        summaryStore.put(compressed)
                        persisted = true
                    }
                }
                if (persisted) created++ else return@repeat
            }
        }
        return created
    }

    suspend fun reconcileSources(assistantId: String, conversationId: String? = null) = conversationRepo.withSourceLock {
        val memories = scopedMemories(assistantId, conversationId)
        val sources = memories.flatMap(::dreamSources)
        if (sources.isEmpty()) return@withSourceLock
        val snapshots = sources.map { it.conversationId }.distinct().associateWith { id ->
            runCatching { Uuid.parse(id) }.getOrNull()?.let { sourceSnapshot(id) }
                ?.takeIf { it.conversation.assistantId.toString() == assistantId }?.messages
        }
        val validIds = sources.filter { source -> snapshots[source.conversationId]?.let { validDreamSources(listOf(source), it) } == true }
            .map { it.evidenceId }.toSet()
        val invalid = sources.filter { it.valid && it.evidenceId !in validIds }.map { it.evidenceId }.toSet()
        val restored = sources.filter { !it.valid && it.evidenceId in validIds }.map { it.evidenceId }.toSet()
        if (invalid.isEmpty() && restored.isEmpty()) return@withSourceLock
        repository.database.withTransaction {
            scopedMemories(assistantId, conversationId).forEach { memory ->
                val after = restoreDreamSources(withdrawDreamSources(memory, invalid, System.currentTimeMillis()), restored, System.currentTimeMillis())
                if (after != memory) repository.dao.put(after)
            }
            planDreamReplacementRecovery(scopedMemories(assistantId, conversationId), System.currentTimeMillis())
                .forEach { repository.dao.put(it.after) }
        }
    }

    suspend fun maintainLifecycle(assistantId: String, conversationId: String? = null) {
        val now = System.currentTimeMillis()
        repository.database.withTransaction {
            scopedMemories(assistantId, conversationId).filter { !it.isCore && it.status == "active" && it.expiresAt?.let { time -> time <= now } == true }
                .forEach { repository.dao.put(it.copy(status = "expired", updatedAt = now, contentVersion = it.contentVersion + 1,
                    embeddedVersion = if (it.embeddedVersion == it.contentVersion) it.contentVersion + 1 else it.embeddedVersion)) }
        }
    }

    suspend fun setStatus(assistantId: String, conversationId: String, ids: List<String>, status: String) = exclusive(assistantId, conversationId) {
        require(status in setOf("active", "dormant", "archived")) { "无效生命周期状态" }
        val settings = config(assistantId)
        repository.database.withTransaction {
            val vectorVersions = linkedMapOf<String, Int>()
            val vectorHashes = linkedMapOf<String, String>()
            ids.distinct().forEach { id ->
                val old = repository.get(assistantId, conversationId, id) ?: return@forEach
                val restored = status == "active"
                val expiry = if (restored) dreamExpiry(old.type, old.isCore, System.currentTimeMillis(), SEMANTIC_MEMORY_TYPES.associateWith(settings.dream::ttlDays)) else old.expiresAt
                repository.dao.put(old.copy(status = status, expiresAt = expiry, contentVersion = old.contentVersion + 1,
                    embeddedVersion = if (old.embeddedVersion == old.contentVersion) old.contentVersion + 1 else old.embeddedVersion,
                    updatedAt = System.currentTimeMillis(), metadataJson = JsonObject(dreamMetadata(old) +
                        mapOf("manualLifecycle" to JsonPrimitive(true)) +
                        if (restored) mapOf("manualRestored" to JsonPrimitive(true)) else emptyMap()).toString()))
                if (restored && (old.embedding == null || old.embeddedVersion != old.contentVersion)) {
                    vectorVersions[id] = old.contentVersion + 1
                    vectorHashes[id] = old.contentHash
                }
            }
            if (vectorVersions.isNotEmpty()) repository.dao.putJob(SemanticJobEntity("dream_embedding:restore:${Uuid.random()}", assistantId,
                "dream_embedding", json.encodeToString(DreamEmbeddingTodo(vectorVersions, vectorHashes)), conversationId = conversationId))
        }
    }

    suspend fun organize(assistantId: String, conversationId: String, ids: List<String>): SemanticDreamRun = exclusive(assistantId, conversationId) {
        reconcileSources(assistantId, conversationId)
        organizeSelected(assistantId, conversationId, ids, automatic = false)
    }

    private suspend fun autoOrganize(assistantId: String, conversationId: String, config: SemanticMemorySettings) {
        val successful = runs(assistantId, conversationId).count {
            it.status == "completed" && it.operation == "reflection" && it.mode != "state_only"
        }
        if (successful == 0 || successful % config.dream.consolidationEveryRuns != 0) return
        val checkpoint = "dream_organize_checkpoint:$assistantId:$conversationId"
        if (repository.dao.getJob(checkpoint)?.payloadJson == successful.toString()) return
        val candidates = repository.list(assistantId, conversationId).filter { it.status == "active" && !it.isCore &&
            (it.expiresAt == null || it.expiresAt > System.currentTimeMillis()) && dreamMetadata(it)["origin"]?.jsonPrimitive?.contentOrNull == "dream" }
        val group = candidates.groupBy { it.type to (dreamMetadata(it)["scope"]?.jsonPrimitive?.contentOrNull ?: "user") }
            .values.firstOrNull { it.size >= config.dream.consolidationMinCandidates } ?: return
        try {
            val result = organizeSelected(assistantId, conversationId, group.map { it.id }, automatic = true)
            if (result.status == "completed") repository.dao.putJob(SemanticJobEntity(checkpoint, assistantId,
                "dream_organize_checkpoint", successful.toString(), conversationId = conversationId))
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            repository.dao.putEvent(SemanticDiagnosticEvent(assistantId = assistantId, conversationId = conversationId,
                operation = "dream", purpose = "organize",
                status = "failure", error = "自动归纳失败，原集合保留"))
        }
    }

    private suspend fun organizeSelected(assistantId: String, conversationId: String, ids: List<String>,
        automatic: Boolean): SemanticDreamRun {
        val config = config(assistantId)
        val selected = ids.distinct().map { repository.get(assistantId, conversationId, it) ?: error("所选条目不在当前窗口或已删除") }
        require(selected.size >= 2) { "请至少选择两条同主题记忆" }
        require(selected.all { it.status == "active" && (it.isCore || it.expiresAt == null || it.expiresAt > System.currentTimeMillis()) }) { "请仅选择当前活跃的条目；过期、归档或替代条目请先手动核对" }
        require(selected.none { it.isCore && config.dream.protectCore }) { "核心条目受保护，请取消勾选" }
        val scopes = selected.map { dreamMetadata(it)["scope"]?.jsonPrimitive?.contentOrNull ?: "user" }.distinct()
        require(scopes.size == 1) { "不同适用范围的记忆不能合并" }
        val references = SemanticDreamReferences(emptyList(), selected.map { it.id })
        val input = selected.joinToString("\n") { "id=${references.memoryId(it.id)} version=${it.contentVersion} type=${it.type}: ${it.content}" }
        val systemPrompt = config.dream.consolidationSystemPrompt()
        val settings = settingsStore.awaitLoaded()
        val stream = settings.assistants.find { it.id.toString() == assistantId }?.compressionMemoryStream
            ?: error("助手已删除")
        val model = (config.dream.modelId ?: settings.chatModelId)?.let(settings::findModelById) ?: error("做梦模型失效")
        val provider = model.findProvider(settings.providers)?.takeIf { it.enabled }?.copyProvider() ?: error("做梦提供商失效")
        val runId = "dream_organize:" + Uuid.random().toString()
        val state = SemanticDreamRunState(runId, conversationId, "running", attempts = 1, operation = "organize",
            selectedIds = selected.map { it.id }, trigger = if (automatic) "auto" else "manual")
        putRun(assistantId, state)
        var committed = false
        var changed = 0
        try {
        val response = usageRecorder.wrap(providerManager.getProviderByType(provider),
            UsageTag(UsageSource.MEMORY, Uuid.parse(assistantId), Uuid.parse(conversationId)))
            .generateTextComplete(provider, listOf(UIMessage.system(systemPrompt), UIMessage.user(input)),
                TextGenerationParams(model, temperature = config.dream.temperature.toFloat(),
                    reasoningLevel = ReasoningLevel.valueOf(config.dream.reasoningLevel.uppercase()),
                    customHeaders = model.customHeaders, customBody = model.customBodies.withoutMemoryOverrides(), sessionId = runId), stream)
        val groups = Json.decodeFromString<DreamOrganizeDraft>(cleanDreamJson(response.message.toText())).let { draft ->
            draft.copy(groups = draft.groups.map { it.copy(ids = references.expandMemoryIds(it.ids)) })
        }
        val touched = mutableSetOf<String>()
        conversationRepo.withSourceLock {
        selected.flatMap(::dreamSources).filter { it.valid }.groupBy { it.conversationId }.forEach { (id, sources) ->
            val latest = runCatching { Uuid.parse(id) }.getOrNull()?.let { conversationRepo.getConversationById(it) }
                ?.takeIf { it.assistantId.toString() == assistantId } ?: error("整理来源已失效")
            require(validDreamSources(sources.sortedBy { it.position }, latest.dreamMessages())) { "整理来源已修改" }
        }
        repository.database.withTransaction {
            require(config(assistantId) == config) { "做梦设置已变化" }
            val latest = settingsStore.awaitLoaded()
            require(latest.assistants.find { it.id.toString() == assistantId }?.compressionMemoryStream == stream) { "压缩／记忆流式设置已变化" }
            require(latest.findModelById(model.id) == model && latest.findModelById(model.id)?.findProvider(latest.providers)?.copyProvider() == provider) { "做梦模型或端点已变化" }
            selected.forEach { old -> require(repository.get(assistantId, conversationId, old.id)?.contentVersion == old.contentVersion) { "所选条目已修改" } }
            val newVersions = linkedMapOf<String, Int>()
            groups.groups.forEachIndexed { index, group ->
                require(group.ids.size >= 2 && group.ids.distinct().size == group.ids.size && group.ids.all { id -> id in ids && touched.add(id) }) { "归纳集合无效" }
                require(group.content.isNotBlank() && group.content.length < 12000 && group.type in SEMANTIC_MEMORY_TYPES) { "归纳内容无效" }
                val originals = group.ids.map { id -> selected.first { it.id == id } }
                val sources = originals.flatMap { json.parseToJsonElement(it.sourceJson).jsonArray }.distinct()
                val id = "dream:" + dreamHash("$runId:$index")
                val merged = SemanticMemoryEntity(id = id, assistantId = assistantId, conversationId = conversationId,
                    content = group.content.trim(), type = group.type,
                    importance = originals.maxOf { it.importance }, isCore = originals.any { it.isCore },
                    expiresAt = if (originals.any { it.isCore }) null else originals.mapNotNull { it.expiresAt }.maxOrNull(),
                    sourceJson = JsonArray(sources).toString(), metadataJson = buildJsonObject {
                        put("origin", "consolidation"); put("scope", scopes.single()); put("consolidatedFrom", JsonArray(group.ids.map(::JsonPrimitive)))
                        put("manualSupported", originals.any { old -> dreamMetadata(old)["origin"]?.jsonPrimitive?.contentOrNull !in setOf("dream", "consolidation") ||
                            listOf("manualSupported", "manualEdited", "manualRestored").any { dreamMetadata(old)[it]?.jsonPrimitive?.booleanOrNull == true } })
                    }.toString())
                repository.dao.insert(merged)
                newVersions[id] = 1
                originals.forEach { old -> repository.dao.put(old.copy(status = "archived", contentVersion = old.contentVersion + 1,
                    embeddedVersion = if (old.embeddedVersion == old.contentVersion) old.contentVersion + 1 else old.embeddedVersion,
                    updatedAt = System.currentTimeMillis(), metadataJson = JsonObject(dreamMetadata(old) + ("consolidatedInto" to JsonPrimitive(id))).toString())) }
            }
            if (newVersions.isNotEmpty()) repository.dao.putJob(SemanticJobEntity("dream_embedding:$runId", assistantId, "dream_embedding",
                json.encodeToString(DreamEmbeddingTodo(newVersions, groups.groups.mapIndexed { index, group ->
                    "dream:" + dreamHash("$runId:$index") to semanticContentHash(group.content.trim()) }.toMap())),
                conversationId = conversationId))
            changed = groups.groups.size
            putRun(assistantId, state.copy(status = "completed", changed = changed))
        }
        }
        committed = true
        drainEmbedding(assistantId, conversationId)
        return SemanticDreamRun("completed", 1, changed)
        } catch (cancel: CancellationException) {
            if (!committed) preserveOrCancel(assistantId, state, "整理取消，原集合保留")
            throw cancel
        } catch (error: Exception) {
            val durable = completedRun(runId)
            if (durable != null) return SemanticDreamRun("completed", 1, durable.changed, "整理已提交，后续向量状态可从待办查看")
            if (committed) return SemanticDreamRun("completed", 1, changed, "整理已提交，向量待办保留")
            val safe = dreamFailureText(error)
            putRun(assistantId, state.copy(status = "failed", error = safe))
            return SemanticDreamRun("failed", error = safe)
        }
    }
}

@Serializable private data class DreamOrganizeDraft(val groups: List<DreamOrganizeGroup>)
@Serializable private data class DreamOrganizeGroup(val ids: List<String>, val content: String, val type: String)

internal fun Conversation.dreamMessages(): List<DreamMessage> = messageNodes.dialogueMessageNodes().map { node ->
    val message = node.currentMessage
    // 推理、工具提示和注入从不成为事实证据；附件只标识存在，不猜测内容。
    val text = message.toText()
    DreamMessage(node.id.toString(), message.id.toString(), message.role.name.lowercase(),
        text.ifBlank { "（非文本消息，没有可用事实正文）" },
        message.createdAt.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds(),
        message.role == MessageRole.USER || (message.getTools().all { it.isExecuted } &&
            (message.generationCompletion == null || (message.finishedAt != null && message.generationCompletion == StreamCompletion.NORMAL))),
        createdAtText = message.createdAt.toString())
}

/** 失败的自动重试退避：30 秒起指数增长，封顶 30 分钟；不设「永久放弃」。 */
private fun retryDelay(attempts: Int): Long =
    (30_000L shl (attempts - 1).coerceIn(0, 6)).coerceAtMost(30 * 60_000L)

private val httpStatus = Regex("""Failed to get [a-z ]*:? ?(\d{3})""")
private val bareStatus = Regex("""\b(?:HTTP|status)[ =:]*([1-5]\d{2})\b""", RegexOption.IGNORE_CASE)

/** 界面和诊断只见可读原因：HTTP 失败带状态码，其它保留自身校验说明。 */
internal fun dreamFailureText(error: Throwable): String {
    val raw = error.message.orEmpty().trim()
    val statusMatch = httpStatus.find(raw) ?: bareStatus.find(raw)
    val status = statusMatch?.groupValues?.get(1)
    val reason = httpReason(raw, statusMatch?.groups?.get(1)?.range)
    if (status != null) return "请求失败 HTTP " + status + (if (reason.isBlank()) "" else "：" + reason)
    return when (error) {
        is me.rerere.ai.ui.IncompleteStreamException -> raw.ifBlank { "流未完整完成，已放弃本次草稿" }
        is kotlinx.serialization.SerializationException ->
            "模型输出不是有效的结构化结果，将自动重试" + (if (reason.isBlank()) "" else "：" + reason)
        is IllegalArgumentException, is IllegalStateException ->
            raw.takeIf { it.isNotBlank() && it.length <= 120 && !it.contains("http", true) } ?: "来源、配置或版本校验失败"
        else -> "请求失败（" + error.javaClass.simpleName + "）"
    }
}

/** 从错误响应里取一句可读原因；带状态码时只保留状态码之后的那段。 */
private fun httpReason(raw: String, statusAt: IntRange?): String {
    val body = (statusAt?.let { raw.substring(it.last + 1) } ?: raw).trim().trimStart(':', '-', ' ')
    val message = runCatching {
        val obj = kotlinx.serialization.json.Json.parseToJsonElement(body) as? kotlinx.serialization.json.JsonObject
        val inner = obj?.get("error") as? kotlinx.serialization.json.JsonObject
        (inner?.get("message") ?: obj?.get("message") ?: obj?.get("detail"))?.let {
            (it as? kotlinx.serialization.json.JsonPrimitive)?.content
        }
    }.getOrNull()
    return (message ?: body).lineSequence().joinToString(" ")
        .replace(Regex("""(sk-|Bearer )[A-Za-z0-9._-]+"""), "***")
        .take(90).trim()
}
