package me.rerere.rikkahub.ui.pages.assistant.detail

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import me.rerere.rikkahub.data.datastore.SettingsStore
import me.rerere.rikkahub.data.memory.semantic.*
import me.rerere.rikkahub.data.service.SemanticMaintenanceWorker
import java.io.ByteArrayOutputStream

class SemanticMemoryVM(
    val assistantId: String,
    val conversationId: String,
    private val repository: SemanticMemoryRepository,
    private val settingsStore: SettingsStore,
    private val context: Context,
    private val dreamManager: SemanticDreamManager,
    private val dreamScheduler: SemanticDreamScheduler,
    private val jevAssist: SemanticJevAssist,
    private val queryPlanner: SemanticQueryPlanner,
) : ViewModel() {
    private val maintenance = SemanticMaintenanceManager(repository)
    private val transfers = SemanticTransferManager(repository)
    val settings = settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly,
        me.rerere.rikkahub.data.datastore.Settings.dummy())
    val memories = repository.observe(assistantId, conversationId).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val query = MutableStateFlow("")
    val typeFilter = MutableStateFlow("all")
    val statusFilter = MutableStateFlow("all")
    val selected = MutableStateFlow<Set<String>>(emptySet())
    val filtered = combine(memories, query, typeFilter, statusFilter) { items, query, type, status ->
        items.filter { it.matches(query, type, status) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val message = MutableStateFlow<String?>(null)
    val busy = MutableStateFlow(false)
    val jobs = MutableStateFlow<List<SemanticMaintenanceJob>>(emptyList())
    val imports = MutableStateFlow<List<SemanticImportProgress>>(emptyList())
    val events = MutableStateFlow<List<SemanticDiagnosticEvent>>(emptyList())
    val allEvents = MutableStateFlow<List<SemanticDiagnosticEvent>>(emptyList())
    val diskSizes = MutableStateFlow<Map<String, Long>>(emptyMap())
    val activeCount = MutableStateFlow(0)
    val validCount = MutableStateFlow(0)
    val dimensions = MutableStateFlow<Set<Int>>(emptySet())
    val indexedAt = MutableStateFlow<Long?>(null)
    val wholeLibraryCount = MutableStateFlow(0L)
    val wholeActiveCount = MutableStateFlow(0)
    val wholeValidCount = MutableStateFlow(0)
    val wholeDimensions = MutableStateFlow<Set<Int>>(emptySet())
    val recallQuery = MutableStateFlow("")
    val recallPreviousAssistant = MutableStateFlow("")
    val recallResult = MutableStateFlow<SemanticRecallResult?>(null)
    val recallPlan = MutableStateFlow<SemanticSourceRecallPlan?>(null)
    val recallQueryPlan = MutableStateFlow<SemanticQueryPlan?>(null)
    val recallPlannedCandidates = MutableStateFlow(0)
    val recallStatePreview = MutableStateFlow<SemanticStateInjection?>(null)
    val recallPreviewEstimatedTokens = MutableStateFlow(0)
    val recallStateNotice = MutableStateFlow<String?>(null)
    val dreamRuns = MutableStateFlow<List<SemanticDreamRunState>>(emptyList())
    val dreamSchedule = MutableStateFlow<SemanticDreamScheduleState?>(null)
    val dreamHistory = MutableStateFlow<SemanticDreamHistory?>(null)
    val narrativeState = MutableStateFlow<SemanticStateView?>(null)
    val narrativeStateError = MutableStateFlow<String?>(null)
    val summaryView = MutableStateFlow<SemanticSummaryView?>(null)
    val summaryError = MutableStateFlow<String?>(null)
    val sourcePreview = MutableStateFlow<String?>(null)
    private var importRunner: Job? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    refreshDiagnostics()
                    jobs.value.filter { it.status == "pending" || it.status == "running" }
                        .forEach { SemanticMaintenanceWorker.schedule(context, it.id) }
                } catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { message.value = "语义库读取失败，请重试" }
                delay(2000)
            }
        }
        viewModelScope.launch {
            memories.collect { items -> selected.value = selected.value intersect items.map { it.id }.toSet() }
        }
    }

    fun configure(transform: (SemanticMemorySettings) -> SemanticMemorySettings) = action {
        settingsStore.update { state -> state.copy(assistants = state.assistants.map { assistant ->
            if (assistant.id.toString() == assistantId) assistant.copy(semanticMemory = transform(assistant.semanticMemory).normalized())
            else assistant
        }) }
    }

    fun selectAll() {
        val current = memories.value.filter { it.matches(query.value, typeFilter.value, statusFilter.value) }
        selected.value = semanticSelectAll(current.map { it.id })
    }
    /** 只对当前筛选结果逐条反转，其他筛选条件下的选择保持不变。 */
    fun invertSelection() {
        val visible = memories.value
            .filter { it.matches(query.value, typeFilter.value, statusFilter.value) }
            .map { it.id }
        val next = selected.value.toMutableSet()
        visible.forEach { id -> if (!next.add(id)) next.remove(id) }
        selected.value = next
    }
    fun clearSelection() { selected.value = emptySet() }
    fun toggle(id: String) { selected.value = semanticToggleSelection(selected.value, id) }

    fun save(entity: SemanticMemoryEntity, expectedVersion: Int?, onSaved: () -> Unit) = action {
        require(entity.assistantId == assistantId && entity.conversationId == conversationId) { "记忆不属于当前窗口" }
        val metadata = kotlinx.serialization.json.Json.parseToJsonElement(entity.metadataJson) as kotlinx.serialization.json.JsonObject
        val edited = if (expectedVersion != null) entity.copy(metadataJson = kotlinx.serialization.json.JsonObject(metadata +
            ("manualEdited" to kotlinx.serialization.json.JsonPrimitive(true))).toString()) else entity
        val saved = repository.save(edited, expectedVersion)
        onSaved()
        val config = repository.assistantSettings(assistantId) ?: return@action
        if (config.embeddingModelId != null) {
            val errors = repository.embed(assistantId, conversationId, listOf(saved.id), config,
                expectedVersions = mapOf(saved.id to saved.contentVersion))
            message.value = if (errors[saved.id] == null) "记忆已保存并生成向量" else "记忆已保存；${errors[saved.id]}"
        } else message.value = "记忆已保存，选择 Embedding 模型后可生成向量"
    }

    fun delete(ids: Set<String>) = action {
        val count = repository.delete(assistantId, conversationId, ids.toList())
        selected.value = selected.value - ids
        message.value = "已删除 $count 条语义记忆"
    }

    fun testConnection() = action {
        val config = repository.assistantSettings(assistantId) ?: error("助手不存在")
        message.value = "连接成功，向量维度 ${repository.testConnection(config, assistantId)}"
        refreshDiagnostics()
    }

    /** 查询规划、重排和预算共用聊天实现；没有真实请求正文，不进行可见性去重。 */
    fun testRecall() = action {
        val text = recallQuery.value.trim()
        val previous = recallPreviousAssistant.value.trim()
        require(text.isNotBlank()) { "请输入召回查询" }
        recallPlan.value = null
        recallResult.value = null
        recallQueryPlan.value = null
        recallPlannedCandidates.value = 0
        recallStatePreview.value = null
        recallPreviewEstimatedTokens.value = 0
        recallStateNotice.value = null
        val config = repository.assistantSettings(assistantId) ?: error("助手不存在")
        val plannerRevision = queryPlanner.configurationRevision(config)
        val revision = repository.recallRevision(assistantId, conversationId, config)
        val sourceRevision = if (config.sourceExpansionEnabled || config.narrativeStateEnabled)
            dreamManager.sourceRevision() else null
        val recentContext = previous.takeIf { it.isNotBlank() }
            ?.let { "assistant: $it" }.orEmpty()
        val state = if (config.narrativeStateEnabled) dreamManager.narrativeState(assistantId, conversationId) else null
        val safeState = semanticNarrativePreviewSafe(state, config.narrativeStateEnabled, assistantId, conversationId)
        val normalizedConfig = config.normalized()
        val statePreview = if (safeState) planSemanticStateInjection(
            view = checkNotNull(state),
            query = text,
            totalTokenBudget = normalizedConfig.dream.injectionTokenBudget,
            dedicatedStateBudget = normalizedConfig.narrativeStateTokenBudget,
            hasCoverageGap = state.pendingMessages > 0,
        ) else null
        val stateNotice = when {
            !config.narrativeStateEnabled -> "状态预览已关闭。"
            !safeState -> "尚无已覆盖的状态检查点或来源前缀已变化；暂不提供状态预览与重写快照。"
            state != null && state.pendingMessages > 0 ->
                "状态已覆盖前 ${state.checkpoint.coveredCount} 条原文（另有 ${state.pendingMessages} 条较新原文未更新），简报已标注边界提示。"
            else -> "状态已覆盖当前原文；这里只预览预算，不代表已发送或事实无误。"
        }
        val rewriteTurns = buildList {
            if (previous.isNotBlank()) add(SemanticRewriteTurn("assistant", previous))
            add(SemanticRewriteTurn("user", text))
        }
        val queryPlan = queryPlanner.plan(
            assistantId = assistantId,
            conversationId = conversationId,
            turns = rewriteTurns,
            history = "",
            stateText = if (safeState) renderSemanticStateForRewrite(state) else "",
            settings = config,
            currentUserMessage = text,
        )
        val base = repository.recall(assistantId, conversationId, text, config, sideEffects = false,
            previousAssistantMessage = previous, plannedQueries = queryPlan.queries)
        val reranked = jevAssist.rerankRecall(
            assistantId = assistantId,
            conversationId = conversationId,
            query = text,
            recentContext = recentContext,
            settings = config,
            result = base,
            rewrittenIntent = queryPlan.intent.ifBlank { queryPlan.queries.firstOrNull().orEmpty() },
            stateBrief = if (safeState) renderSemanticStateBriefForRerank(state) else "",
        )
        val sources = if (config.sourceExpansionEnabled) dreamManager.sourceMessages(assistantId, conversationId) else emptyList()
        // 读取来源后才检查 live 配置；网络等待或来源维护造成版本变化时不展示旧预览。
        val validity = inspectSemanticSourceRequest(config, revision, sourceRevision,
            recallRevision = { repository.recallRevision(assistantId, conversationId, config) },
            currentSettings = { repository.assistantSettings(assistantId) },
            currentSourceRevision = dreamManager::sourceRevision)
        require(validity.summaryCurrent && validity.sourceCurrent) { "配置、记忆或来源已变化，请重新测试" }
        if (state != null) {
            val current = dreamManager.narrativeState(assistantId, conversationId)
            require(current.checkpoint.revision == state.checkpoint.revision &&
                current.messages.map { it.snapshotHash } == state.messages.map { it.snapshotHash } &&
                current.pendingMessages == state.pendingMessages) { "状态或来源已变化，请重新测试" }
        }
        require(queryPlanner.configurationRevision(config) == plannerRevision) { "规划模型或供应商配置已变化，请重新测试" }
        require(sourceRevision == null || dreamManager.sourceRevision() == sourceRevision) { "来源已变化，请重新测试" }
        val narrative = planSemanticNarrativeRequest(statePreview, reranked, config, assistantId, conversationId,
            messages = sources, query = text)
        recallQueryPlan.value = queryPlan
        recallPlannedCandidates.value = semanticPlannedCandidateCount(base.baselineCandidateIds, base.plannedCandidateIds)
        recallStatePreview.value = narrative.state
        recallPreviewEstimatedTokens.value = narrative.estimatedTokens
        recallStateNotice.value = stateNotice
        recallPlan.value = narrative.source
        recallResult.value = narrative.source.result
        message.value = "这是预算预览，不是真实聊天请求；未执行实际可见正文去重"
        refreshDiagnostics()
    }

    /** 直接重建，不排后台队列：结果当场写入，完成后提示成功条数。 */
    fun rebuild(ids: List<String>) = action {
        val config = repository.assistantSettings(assistantId) ?: error("助手不存在")
        require(ids.isNotEmpty()) { "没有需要重建的条目" }
        require(config.embeddingModelId != null) { "请先选择 Embedding 模型" }
        val errors = repository.embed(assistantId, conversationId, ids, config, "rebuild", force = true)
        val failed = errors.count { it.value != null }
        message.value = if (failed == 0) "已重建 ${ids.size} 条向量"
        else "已重建 ${ids.size - failed} 条；$failed 条失败：${errors.entries.first { it.value != null }.value}"
        refreshDiagnostics()
    }

    fun dream() = action {
        me.rerere.rikkahub.data.service.SemanticDreamWorker.scheduleManual(context, assistantId, conversationId)
        message.value = "本窗口已排入后台做梦队列，离开页面后仍可继续；实际执行时间由 Android 调度"
        refreshDiagnostics()
    }

    fun dreamAll() = dreamRange()

    fun dreamRange(startMessageId: String? = null, endMessageId: String? = null) = action {
        val range = dreamManager.selectRange(assistantId, conversationId, startMessageId, endMessageId)
        dreamScheduler.manual(assistantId, conversationId, range)
        message.value = "所选原文已排入后台做梦队列，将按顺序分片处理到固定终点"
        refreshDiagnostics()
    }

    fun cancelDream() = viewModelScope.launch { dreamScheduler.cancel(assistantId, conversationId = conversationId) }

    fun retryDreamEmbedding() = action { dreamManager.retryEmbedding(assistantId, conversationId); refreshDiagnostics() }

    fun consolidateSummaries() = action {
        val created = dreamManager.consolidateSummaries(assistantId, conversationId)
        message.value = if (created > 0) "已生成 $created 条上层压缩摘要（L1／L2），底层 L0 完整保留"
        else "当前未达到 L1／L2 压缩条件（或尚未开启分级摘要）"
        refreshDiagnostics()
    }

    fun organizeSelected() = action {
        val result = dreamManager.organize(assistantId, conversationId, selected.value.toList())
        message.value = if (result.status == "failed") result.error else "整理已完成，生成 ${result.changed} 条；原条目保留在归档"
        if (result.status != "failed") selected.value = emptySet()
        refreshDiagnostics()
    }

    fun lifecycle(status: String) = action { dreamManager.setStatus(assistantId, conversationId, selected.value.toList(), status); refreshDiagnostics() }

    fun inspectSources(memoryId: String) = action { sourcePreview.value = dreamManager.readSources(assistantId, conversationId, memoryId) }

    fun inspectStateSources(entryId: String) = action {
        val view = dreamManager.narrativeState(assistantId, conversationId)
        val entry = view.checkpoint.entries.singleOrNull { it.id == entryId } ?: error("状态已变化，请重新选择")
        sourcePreview.value = semanticNarrativeSourcePreview(view, entry)
    }

    fun cancelRebuild(id: String) = action {
        maintenance.cancel(assistantId, conversationId, id)
        SemanticMaintenanceWorker.cancel(context, id)
        refreshDiagnostics()
    }

    fun resumeRebuild(id: String, failuresOnly: Boolean) = action {
        maintenance.resume(assistantId, conversationId, id, failuresOnly)
        SemanticMaintenanceWorker.schedule(context, id)
        refreshDiagnostics()
    }

    fun exportTo(uri: Uri, ids: Set<String>?) = action {
        val text = transfers.export(assistantId, conversationId, ids)
        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            ?: error("无法写入所选文件")
        message.value = "语义记忆 JSON 已导出，不含向量缓存和状态检查点；状态随完整数据库备份保留"
    }

    fun importFrom(uri: Uri) {
        importRunner = action {
            val text = context.contentResolver.openInputStream(uri)?.use { input ->
                val bytes = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    require(bytes.size() + read <= 64 * 1024 * 1024) { "导入文件超过 64 MiB" }
                    bytes.write(buffer, 0, read)
                }
                SemanticTransferCodec.decodeUtf8(bytes.toByteArray())
            } ?: error("无法读取所选文件")
            val id = transfers.prepare(assistantId, conversationId, text)
            runImport(id)
            refreshDiagnostics()
        }
    }

    fun cancelImport(id: String) = viewModelScope.launch(Dispatchers.IO) {
        transfers.cancel(assistantId, conversationId, id)
        importRunner?.cancel()
        refreshDiagnostics()
    }

    fun resumeImport(id: String) {
        importRunner = action {
            transfers.resume(assistantId, conversationId, id)
            runImport(id)
            refreshDiagnostics()
        }
    }

    private suspend fun runImport(id: String) {
        transfers.run(id) { progress -> message.value = "导入 ${progress.processed}/${progress.total}，新增 ${progress.imported}" }
    }

    private fun action(block: suspend () -> Unit): Job = viewModelScope.launch(Dispatchers.IO) {
        busy.value = true
        try { block() }
        catch (cancel: CancellationException) { throw cancel }
        catch (error: Exception) {
            // JSON/HTTP 解码错误可能包含原文；不把完整异常正文写入界面或持久日志。
            message.value = if (error is java.nio.charset.CharacterCodingException) "文件不是有效的 UTF-8 文本，请修复编码后导入"
                else if (error is kotlinx.serialization.SerializationException) "JSON 格式损坏或字段不兼容"
                else error.message?.takeIf { it.length < 180 && !it.contains("http", true) } ?: "操作失败（${error.javaClass.simpleName}）"
        } finally { busy.value = false }
    }

    private suspend fun refreshDiagnostics() {
        repository.recoverInterruptedDiagnostics()
        events.value = repository.dao.events(assistantId, conversationId)
        allEvents.value = repository.dao.events()
        diskSizes.value = repository.diskSizes()
        jobs.value = maintenance.jobs(assistantId, conversationId)
        imports.value = transfers.jobs(assistantId, conversationId)
        dreamRuns.value = dreamManager.runs(assistantId, conversationId)
        dreamSchedule.value = dreamScheduler.load(assistantId, conversationId)
        dreamHistory.value = dreamManager.history(assistantId, conversationId)
        try {
            narrativeState.value = dreamManager.narrativeState(assistantId, conversationId)
            narrativeStateError.value = null
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            narrativeState.value = null
            narrativeStateError.value = "状态读取失败，请重试；当前未展示旧状态。"
        }
        try {
            summaryView.value = dreamManager.summaryView(assistantId, conversationId)
            summaryError.value = null
        } catch (cancel: CancellationException) { throw cancel }
        catch (_: Exception) {
            summaryView.value = null
            summaryError.value = "分级摘要读取失败，请重试。"
        }
        val items = repository.list(assistantId, conversationId)
        val config = repository.assistantSettings(assistantId)
        val base = config?.let { fingerprintOrNull(it) }
        // 待向量化只统计当前活跃条目：归档、过期、已替代的条目不参与日常召回，也不算缺口。
        val active = items.filter { it.status == "active" }
        val valid = active.filter { base != null && repository.validVector(it, base, config?.dimensions) }
        activeCount.value = active.size
        validCount.value = valid.size
        dimensions.value = valid.mapNotNull { it.embeddingDimension }.toSet()
        indexedAt.value = valid.mapNotNull { it.indexedAt }.maxOrNull()
        repository.database.openHelper.readableDatabase.query("SELECT count(*) FROM semantic_memory").use {
            wholeLibraryCount.value = if (it.moveToFirst()) it.getLong(0) else 0L
        }
        val wholeActive = settingsStore.awaitLoaded().assistants.flatMap { assistant ->
            val config = assistant.semanticMemory
            val base = fingerprintOrNull(config)
            repository.dao.listOfAssistant(assistant.id.toString())
                .filter { it.status == "active" }
                .map { it to base }
        }
        wholeActiveCount.value = wholeActive.size
        val wholeValidRows = wholeActive.filter { (row, base) ->
            base != null && repository.validVector(row, base, null)
        }.map { it.first }
        wholeValidCount.value = wholeValidRows.size
        wholeDimensions.value = wholeValidRows.mapNotNull { it.embeddingDimension }.toSet()
    }

    private suspend fun fingerprintOrNull(config: SemanticMemorySettings): String? = try { repository.fingerprint(config) }
    catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { null }
}

private fun SemanticMemoryEntity.matches(query: String, type: String, status: String) =
    (query.isBlank() || content.contains(query.trim(), ignoreCase = true)) &&
        (type == "all" || this.type == type) && (status == "all" || this.status == status)
