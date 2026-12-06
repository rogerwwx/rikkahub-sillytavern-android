package me.rerere.rikkahub.ui.pages.assistant.detail

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.data.memory.semantic.SemanticMemorySettings
import me.rerere.rikkahub.data.memory.semantic.SemanticStateEntry
import me.rerere.rikkahub.data.memory.semantic.SemanticStateInjection
import me.rerere.rikkahub.data.memory.semantic.SemanticStateView
import me.rerere.rikkahub.data.memory.semantic.SemanticSummaryNode
import me.rerere.rikkahub.data.memory.semantic.SemanticSummaryView
import me.rerere.rikkahub.ui.components.ui.CardGroup

/** 做梦页使用的轻量状态入口卡片，避免与独立「状态」标签页重复堆叠长列表。 */
@Composable
internal fun SemanticNarrativeStateOverviewCard(
    view: SemanticStateView?,
    error: String?,
    enabled: Boolean,
    automatic: Boolean,
    onOpenStateTab: () -> Unit,
) {
    CardGroup(modifier = Modifier.fillMaxWidth(), title = { Text("剧情状态") }) {
        formItem {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    when {
                        !enabled -> "剧情状态默认关闭，可在「设置」中开启并随做梦同步维护。"
                        error != null -> error
                        view == null -> "正在读取当前窗口的剧情状态…"
                        else -> semanticNarrativeCoverageLine(view)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (error != null) MaterialTheme.colorScheme.error
                    else MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    if (automatic) "自动做梦已开启，状态随做梦更新；可到「状态」页按场景、人物、物品与约定分栏查看。"
                    else "状态随做梦更新；点上方手动做梦或在「状态」页点击「更新状态」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(onClick = onOpenStateTab) { Text("前往「状态」页查看") }
            }
        }
    }
}

/** 独立的「状态」标签页：柏宝书式分区视图 + 实际注入简报预览 + 来源定位。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SemanticNarrativeStatePanel(
    view: SemanticStateView?,
    error: String?,
    config: SemanticMemorySettings?,
    assistantId: String,
    conversationId: String,
    canUpdate: Boolean,
    onUpdate: () -> Unit,
    onSources: (String) -> Unit,
    onLocate: (String) -> Unit,
    onOpenSettings: () -> Unit,
    summarySection: (@Composable () -> Unit)? = null,
) {
    val enabled = config?.narrativeStateEnabled == true
    val automatic = config?.dream?.automatic == true
    var subView by rememberSaveable(assistantId, conversationId) { mutableIntStateOf(0) }
    var categoryFilter by rememberSaveable(assistantId, conversationId) { mutableStateOf("all") }
    var showBriefPreview by rememberSaveable(assistantId, conversationId) { mutableStateOf(false) }
    var showResolvedAndCleared by rememberSaveable(assistantId, conversationId) { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (summarySection != null) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = subView == 0, onClick = { subView = 0 }, label = { Text("结构化状态") })
                FilterChip(selected = subView == 1, onClick = { subView = 1 }, label = { Text("分级摘要") })
            }
        }
        if (summarySection != null && subView == 1) {
            summarySection()
            return@Column
        }

        val dashboard = remember(view) { view?.let(::buildSemanticNarrativeDashboard) }
        val liveBrief: SemanticStateInjection? = remember(view, config, assistantId, conversationId) {
            config?.let { semanticNarrativeLiveBrief(view, it, assistantId, conversationId) }
        }

        // 顶部总览与当前场景卡
        CardGroup(modifier = Modifier.fillMaxWidth(), title = { Text("当前场景与覆盖") }) {
            formItem {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!enabled) {
                        Text("剧情状态默认关闭。开启后将随「做梦」同步维护当前场景、人物、关系、物品与计划/悬念。",
                            style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = onOpenSettings) { Text("去「设置」开启") }
                    }
                    error?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                    if (view != null && dashboard != null) {
                        if (dashboard.currentLocation.isNotBlank() || dashboard.currentPath.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(
                                        if (dashboard.currentPath.isNotEmpty())
                                            "位置：${dashboard.currentPath.joinToString(" › ")}"
                                        else "位置：${dashboard.currentLocation}",
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    dashboard.focusEntry?.let { focus ->
                                        Text("局势：${focus.value}", style = MaterialTheme.typography.bodySmall)
                                        if (focus.participants.isNotEmpty()) {
                                            Text("在场：${focus.participants.joinToString("、")}",
                                                style = MaterialTheme.typography.labelSmall)
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        dashboard.locationEntry?.let { loc ->
                                            TextButton(onClick = { onSources(loc.id) }) { Text("位置来源") }
                                        }
                                        dashboard.focusEntry?.let { focus ->
                                            TextButton(onClick = { onSources(focus.id) }) { Text("局势来源") }
                                        }
                                    }
                                }
                            }
                        } else if (enabled) {
                            Text("暂未记录当前位置与场景局势，做梦提取后会自动填入。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(semanticNarrativeCoverageLine(view), style = MaterialTheme.typography.labelMedium)
                        if (view.pendingMessages > 0) {
                            Text("有 ${view.pendingMessages} 条较新原文尚未纳入状态；注入简报会明确标注截止边界。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else if (error == null) {
                        Text("正在读取剧情状态…", style = MaterialTheme.typography.bodySmall)
                    }
                    Text(
                        if (automatic) "自动做梦已开启，状态跟随做梦自动更新，也可随时手动刷新。"
                        else "自动做梦未开启，点「更新状态」将把本窗口未处理原文排入做梦。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        OutlinedButton(enabled = canUpdate && enabled, onClick = onUpdate) { Text("更新状态") }
                        TextButton(onClick = { showResolvedAndCleared = !showResolvedAndCleared }) {
                            Text(if (showResolvedAndCleared) "隐藏已结案／清除" else "显示已结案／清除")
                        }
                    }
                }
            }
        }

        // 实际注入简报预览卡
        if (liveBrief != null && config != null) {
            CardGroup(modifier = Modifier.fillMaxWidth(), title = { Text("实际注入简报预览") }) {
                formItem {
                    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "约 ${liveBrief.estimatedTokens} / ${config.normalized().narrativeStateTokenBudget} tokens · 入选 ${liveBrief.entryIds.size} 格" +
                                    if (liveBrief.skipped > 0) " · 省略 ${liveBrief.skipped} 格" else "",
                                style = MaterialTheme.typography.labelMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { showBriefPreview = !showBriefPreview }) {
                                Text(if (showBriefPreview) "收起" else "展开")
                            }
                        }
                        if (showBriefPreview) {
                            Surface(
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text(
                                    liveBrief.prompt,
                                    modifier = Modifier.padding(10.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                }
            }
        }

        if (view != null && dashboard != null) {
            val categories = listOf(
                "all" to "全部",
                "character" to "人物",
                "item" to "物品",
                "promise" to "计划与悬念",
                "relationship" to "关系",
                "scene" to "场景树",
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                categories.forEach { (key, label) ->
                    FilterChip(
                        selected = categoryFilter == key,
                        onClick = { categoryFilter = key },
                        label = { Text(label) },
                    )
                }
            }

            // 1. 人物（按在场四档分组）
            if (categoryFilter == "all" || categoryFilter == "character") {
                CardGroup(modifier = Modifier.fillMaxWidth(), title = { Text("人物档案与即时状态") }) {
                    if (dashboard.characterTiers.isEmpty()) {
                        formItem {
                            Text("暂无人物状态", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        dashboard.characterTiers.forEach { tierGroup ->
                            formItem {
                                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text("${tierGroup.label} · ${tierGroup.characters.size} 人",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.primary)
                                    tierGroup.characters.forEach { card ->
                                        val visibleRows = if (showResolvedAndCleared) card.entries
                                        else card.entries.filter { it.status == "active" }
                                        if (visibleRows.isNotEmpty()) {
                                            HorizontalDivider()
                                            val tags = buildList {
                                                if (card.important) add("核心主演")
                                                if (card.following) add("随行")
                                                if (card.location.isNotBlank()) add("在:${card.location}")
                                            }.joinToString(" · ")
                                            Text(
                                                if (tags.isNotBlank()) "${card.subject}（$tags）" else card.subject,
                                                style = MaterialTheme.typography.labelLarge,
                                            )
                                            visibleRows.forEach { entry ->
                                                NarrativeStateEntryBlock(view, entry, showSubject = false,
                                                    onSources = onSources, onLocate = onLocate)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // 2. 物品（随身可达 vs 他处寄存）
            if (categoryFilter == "all" || categoryFilter == "item") {
                CardGroup(modifier = Modifier.fillMaxWidth(), title = { Text("关键物品") }) {
                    val emptyItems = dashboard.reachableItems.isEmpty() && dashboard.storedItems.isEmpty() &&
                        (!showResolvedAndCleared || dashboard.clearedItems.isEmpty())
                    if (emptyItems) {
                        formItem {
                            Text("暂无物品记录", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (dashboard.reachableItems.isNotEmpty()) {
                        formItem {
                            NarrativeEntrySection("随身与当前可达 · ${dashboard.reachableItems.size}",
                                view, dashboard.reachableItems, onSources, onLocate)
                        }
                    }
                    if (dashboard.storedItems.isNotEmpty()) {
                        formItem {
                            NarrativeEntrySection("他处寄存（远端折叠注入） · ${dashboard.storedItems.size}",
                                view, dashboard.storedItems, onSources, onLocate)
                        }
                    }
                    if (showResolvedAndCleared && dashboard.clearedItems.isNotEmpty()) {
                        formItem {
                            NarrativeEntrySection("已耗尽／转出 · ${dashboard.clearedItems.size}",
                                view, dashboard.clearedItems, onSources, onLocate)
                        }
                    }
                }
            }

            // 3. 计划与悬念
            if (categoryFilter == "all" || categoryFilter == "promise") {
                CardGroup(modifier = Modifier.fillMaxWidth(), title = { Text("计划、约定与悬念") }) {
                    val emptyPlans = dashboard.openPlans.isEmpty() &&
                        (!showResolvedAndCleared || dashboard.resolvedPlans.isEmpty())
                    if (emptyPlans) {
                        formItem {
                            Text("暂无未了结的计划或悬念", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (dashboard.openPlans.isNotEmpty()) {
                        formItem {
                            NarrativeEntrySection("未了结 · ${dashboard.openPlans.size}",
                                view, dashboard.openPlans, onSources, onLocate)
                        }
                    }
                    if (showResolvedAndCleared && dashboard.resolvedPlans.isNotEmpty()) {
                        formItem {
                            NarrativeEntrySection("已结案／撤销 · ${dashboard.resolvedPlans.size}",
                                view, dashboard.resolvedPlans, onSources, onLocate)
                        }
                    }
                }
            }

            // 4. 人物关系
            if (categoryFilter == "all" || categoryFilter == "relationship") {
                CardGroup(modifier = Modifier.fillMaxWidth(), title = { Text("人物关系") }) {
                    val emptyRel = dashboard.activeRelationships.isEmpty() &&
                        (!showResolvedAndCleared || dashboard.clearedRelationships.isEmpty())
                    if (emptyRel) {
                        formItem {
                            Text("暂无关系状态", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (dashboard.activeRelationships.isNotEmpty()) {
                        formItem {
                            NarrativeEntrySection("当前关系 · ${dashboard.activeRelationships.size}",
                                view, dashboard.activeRelationships, onSources, onLocate)
                        }
                    }
                    if (showResolvedAndCleared && dashboard.clearedRelationships.isNotEmpty()) {
                        formItem {
                            NarrativeEntrySection("已解除关系 · ${dashboard.clearedRelationships.size}",
                                view, dashboard.clearedRelationships, onSources, onLocate)
                        }
                    }
                }
            }

            // 5. 已知场景树
            if (categoryFilter == "all" || categoryFilter == "scene") {
                CardGroup(modifier = Modifier.fillMaxWidth(), title = { Text("已知场景树") }) {
                    val emptyScene = dashboard.knownScenes.isEmpty() &&
                        (!showResolvedAndCleared || dashboard.clearedScenes.isEmpty())
                    if (emptyScene) {
                        formItem {
                            Text("暂无其他已登记场景节点", style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (dashboard.knownScenes.isNotEmpty()) {
                        formItem {
                            NarrativeEntrySection("已登记地点 · ${dashboard.knownScenes.size}",
                                view, dashboard.knownScenes, onSources, onLocate)
                        }
                    }
                    if (showResolvedAndCleared && dashboard.clearedScenes.isNotEmpty()) {
                        formItem {
                            NarrativeEntrySection("已清除场景 · ${dashboard.clearedScenes.size}",
                                view, dashboard.clearedScenes, onSources, onLocate)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NarrativeEntrySection(
    title: String,
    view: SemanticStateView,
    entries: List<SemanticStateEntry>,
    onSources: (String) -> Unit,
    onLocate: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
        entries.forEach { entry ->
            HorizontalDivider()
            NarrativeStateEntryBlock(view, entry, showSubject = true, onSources = onSources, onLocate = onLocate)
        }
    }
}

@Composable
private fun NarrativeStateEntryBlock(
    view: SemanticStateView,
    entry: SemanticStateEntry,
    showSubject: Boolean,
    onSources: (String) -> Unit,
    onLocate: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                if (showSubject) "${entry.subject}\n${entry.facet}" else entry.facet,
                Modifier.weight(0.38f),
                style = MaterialTheme.typography.bodySmall,
            )
            Text(
                entry.value.ifEmpty { "（空值）" },
                Modifier.weight(0.62f),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Text(
            "${semanticNarrativeStatusLabel(entry.status)} · 版本 ${entry.version}",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val meta = semanticNarrativeMetaSummary(entry)
        if (meta.isNotBlank()) {
            Text(meta, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary)
        }
        if (entry.reason.isNotBlank()) {
            Text("理由：${entry.reason}", style = MaterialTheme.typography.bodySmall)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { onSources(entry.id) }) { Text("查看来源") }
            entry.sources.firstOrNull { semanticNarrativeSourceCurrent(view, it) }?.let { source ->
                TextButton(onClick = { onLocate(source.nodeId) }) {
                    Text("定位原文 ${source.position + 1}")
                }
            }
        }
    }
}

/** 状态页内的「分级摘要（L0 → L1 → L2）」子视图：展示当前分支有效森林与可逆底层叶子。 */
@Composable
internal fun SemanticSummaryForestSection(
    view: SemanticSummaryView?,
    error: String?,
    config: SemanticMemorySettings?,
    assistantId: String,
    conversationId: String,
    canConsolidate: Boolean,
    onConsolidate: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    val enabled = config?.tieredSummaryEnabled == true
    var showAllLeaves by rememberSaveable(assistantId, conversationId) { mutableStateOf(false) }

    CardGroup(modifier = Modifier.fillMaxWidth(), title = { Text("分级摘要森林（L0 → L1 → L2）") }) {
        formItem {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "L0 随每次做梦零额外调用生成；达到阈值后自动将旧 L0 合并为 L1、L1 合并为 L2。" +
                        "底层摘要永不删除，原文修改或切换分支时受影响的上层节点自动降级为完好子节点。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!enabled) {
                    Text("分级摘要默认关闭，可在「设置」中开启并配置独立预算与压缩模型。",
                        style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = onOpenSettings) { Text("去「设置」开启") }
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
                if (view != null) {
                    Text(
                        "当前分支有效：L0 ${view.l0Count} 条 · L1 ${view.l1Count} 条 · L2 ${view.l2Count} 条 · 最小拆解视图 ${view.activeNodes.size} 段",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    if (view.invalidLeafCount > 0) {
                        Text(
                            "另有 ${view.invalidLeafCount} 条其他分支或已编辑原文的旧 L0 叶子已自动隐去（数据未删除，切回原分支可恢复）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                } else if (error == null) {
                    Text("正在读取分级摘要森林…", style = MaterialTheme.typography.bodySmall)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(enabled = canConsolidate && enabled, onClick = onConsolidate) {
                        Text("立即整理 L1／L2")
                    }
                    if (view != null && view.validLeaves.isNotEmpty()) {
                        TextButton(onClick = { showAllLeaves = !showAllLeaves }) {
                            Text(if (showAllLeaves) "隐藏底层 L0" else "查看全部底层 L0")
                        }
                    }
                }
            }
        }
    }

    if (view != null) {
        CardGroup(modifier = Modifier.fillMaxWidth(), title = { Text("当前主线视图（旧 → 新）") }) {
            if (view.activeNodes.isEmpty()) {
                formItem {
                    Text("暂无分级摘要；开启后在「做梦」页运行做梦会自动产出 L0 叶子摘要。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                view.activeNodes.forEach { node ->
                    formItem { SummaryNodeBlock(node) }
                }
            }
        }
        if (showAllLeaves && view.validLeaves.isNotEmpty()) {
            CardGroup(modifier = Modifier.fillMaxWidth(), title = { Text("底层 L0 原始叶子（永久保留）") }) {
                view.validLeaves.forEach { leaf ->
                    formItem { SummaryNodeBlock(leaf) }
                }
            }
        }
    }
}

@Composable
private fun SummaryNodeBlock(node: SemanticSummaryNode) {
    val tierLabel = when (node.level) {
        2 -> "L2 阶段总览"
        1 -> "L1 前情阶段"
        else -> "L0 窗口叶子"
    }
    val meta = buildList {
        add(tierLabel)
        if (node.timeLabel.isNotBlank()) add(node.timeLabel)
        if (node.level > 0) add("合并 ${node.childIds.size} 段")
        else if (node.sources.isNotEmpty()) {
            val firstFloor = node.sources.minOf { it.position } + 1
            val lastFloor = node.sources.maxOf { it.position } + 1
            add("覆盖第 $firstFloor—$lastFloor 条原文")
        }
    }.joinToString(" · ")
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(meta, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Text(node.text, style = MaterialTheme.typography.bodySmall)
    }
}
