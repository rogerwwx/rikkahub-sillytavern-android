package me.rerere.rikkahub.data.memory.semantic

import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Test

class SemanticSummaryForestTest {
    private val assistantId = "assistant-1"
    private val conversationId = "conv-1"

    private fun makeMessages(turns: Int): List<DreamMessage> = buildList {
        for (t in 0 until turns) {
            val basePos = t * 2
            add(DreamMessage("n-$basePos", "m-$basePos", "user", "第${t + 1}轮用户台词", (basePos + 1) * 1000L, true))
            add(DreamMessage("n-${basePos + 1}", "m-${basePos + 1}", "assistant", "第${t + 1}轮助手回复", (basePos + 2) * 1000L, true))
        }
    }

    private fun sourcesForTurn(messages: List<DreamMessage>, turnIndex: Int): List<DreamSource> {
        val uIdx = turnIndex * 2
        val aIdx = turnIndex * 2 + 1
        return listOf(uIdx, aIdx).map { pos ->
            val m = messages[pos]
            DreamSource(conversationId, m.nodeId, m.messageId, pos, m.snapshotHash, m.role, m.createdAt, 0, m.text.length)
        }
    }

    private fun makeL0(messages: List<DreamMessage>, turnIndex: Int, text: String, timeLabel: String = ""): SemanticSummaryNode =
        createL0SummaryNode(
            assistantId = assistantId,
            conversationId = conversationId,
            draft = SemanticSummaryDraft(text, timeLabel),
            sources = sourcesForTurn(messages, turnIndex),
            createdAt = (turnIndex + 1) * 10_000L,
        )

    @Test
    fun minimalDecompositionSelectsHighestIntactAncestorAndReversiblyDegradesOnEdit() {
        val original = makeMessages(4)
        val l0a = makeL0(original, 0, "两人在城门初次碰面并交换了暗号。", "第一日黄昏")
        val l0b = makeL0(original, 1, "林夏带我前往归雁客栈暂避风声。", "第一日入夜")
        val l0c = makeL0(original, 2, "我们在客栈雅间核对账簿，发现少了一页。", "次日清晨")
        val l0d = makeL0(original, 3, "两人决定当晚分头打探失踪页的下落。", "次日午后")
        val l1a = createCompressedSummaryNode(assistantId, conversationId, 1, listOf(l0a, l0b),
            SemanticSummaryDraft("第一日黄昏至入夜，我与林夏城门接头后赴归雁客栈避风。", "第一日"), 50_000L)
        val l1b = createCompressedSummaryNode(assistantId, conversationId, 1, listOf(l0c, l0d),
            SemanticSummaryDraft("次日查账发现缺页，两人定下当晚分头追查。", "次日"), 60_000L)
        val l2 = createCompressedSummaryNode(assistantId, conversationId, 2, listOf(l1a, l1b),
            SemanticSummaryDraft("两日内我与林夏接头藏身客栈，查出账簿缺页并分头追查。", "第一日 — 次日"), 70_000L)
        val forest = listOf(l0a, l0b, l0c, l0d, l1a, l1b, l2)

        // 1. 全部完好时最小拆解只选最高的 L2
        val allIntact = selectTieredSummaryNodes(forest, original) { true }
        assertEquals(listOf(l2.id), allIntact.map { it.id })

        // 2. 编辑第 3 轮（turnIndex=2，即 l0c）的原文后：L2 和 L1b 自动降级，旁支 L1a 完好保留，完好叶子 l0d 保留，失效叶子 l0c 跳过
        val edited = original.toMutableList().apply {
            this[4] = this[4].copy(text = "第3轮已被用户改成另一分支")
        }
        val degraded = selectTieredSummaryNodes(forest, edited) { true }
        assertEquals(listOf(l1a.id, l0d.id), degraded.map { it.id })
        val degradedView = buildSummaryForestView(forest, edited)
        assertEquals(1, degradedView.invalidLeafCount)
        assertEquals(3, degradedView.l0Count)
        assertEquals(1, degradedView.l1Count)
        assertEquals(0, degradedView.l2Count)

        // 3. 切回原分支（恢复原消息）：底层数据未被删除，森林自动恢复为单一 L2！
        val restored = selectTieredSummaryNodes(forest, original) { true }
        assertEquals(listOf(l2.id), restored.map { it.id })
    }

    @Test
    fun injectionExcludesLiveWindowAndManualCheckpointAndKeepsNewestUnderBudget() {
        val messages = makeMessages(5)
        val l0s = (0 until 5).map { idx ->
            makeL0(messages, idx, "第${idx + 1}段较长剧情概要：林夏与我在城西区核查旧账线索并记录双方态度变化。", "第${idx + 1}幕")
        }
        val l1Early = createCompressedSummaryNode(assistantId, conversationId, 1, listOf(l0s[0], l0s[1]),
            SemanticSummaryDraft("前两幕合并：两人完成城门会合与客栈安顿。", "第1幕 — 第2幕"), 80_000L)
        val l1Mid = createCompressedSummaryNode(assistantId, conversationId, 1, listOf(l0s[2], l0s[3]),
            SemanticSummaryDraft("中段两幕合并：查账受阻后改道药铺追查。", "第3幕 — 第4幕"), 90_000L)
        val forest = l0s + listOf(l1Early, l1Mid)

        // 假设当前可见窗口包含第 4、5 轮（index 6..9），则 l0s[3] 和 l0s[4] 在窗口内：
        // l1Early(覆盖0,1) 完整在窗口外 -> 用 L1；l1Mid(覆盖2,3) 横跨窗口边界 -> 自动拆出窗口外的 l0s[2]！
        val activeIds = setOf("m-6", "m-7", "m-8", "m-9")
        val plan = planTieredSummaryInjection(
            forest, messages, activeIds, tokenBudget = 2000,
            identity = SemanticRpIdentity(characterName = "顾辰", userName = "林夏"),
        )
        assertEquals(listOf(l1Early.id, l0s[2].id), plan.nodeIds)
        assertEquals(1, plan.l1Count)
        assertEquals(1, plan.l0Count)
        assertEquals(0, plan.droppedCount)
        assertTrue(plan.prompt.contains("其中提到的「顾辰」就是你自己"))
        assertTrue(plan.prompt.contains("「林夏」是眼前与你对话的人"))
        assertFalse(plan.prompt.contains("[前情阶段") || plan.prompt.contains("[近期前情"))
        assertTrue(plan.prompt.indexOf("前两幕合并") < plan.prompt.indexOf("第3段较长剧情概要"))

        // 若存在手动压缩检查点（覆盖到 index 3，minEligiblePosition = 4），则更早的 l1Early 不再重复注入
        val afterCheckpoint = planTieredSummaryInjection(forest, messages, activeIds, tokenBudget = 2000, minEligiblePosition = 4)
        assertEquals(listOf(l0s[2].id), afterCheckpoint.nodeIds)

        // 预算极紧时优先保留更靠近当前窗口的较新摘要，淘汰最旧摘要
        val tight = planTieredSummaryInjection(forest, messages, activeIds, tokenBudget = 135)
        assertEquals(listOf(l0s[2].id), tight.nodeIds)
        assertEquals(1, tight.droppedCount)
    }

    @Test
    fun consolidationPlannerRespectsKeepRecentL0AndCascadesToL2() {
        val messages = makeMessages(7)
        val l0s = (0 until 7).map { makeL0(messages, it, "第${it + 1}段剧情内容。") }
        // keepRecentL0 = 2, batchSize = 3 -> 需要至少 5 条未覆盖 L0
        val view4 = buildSummaryForestView(l0s.take(4), messages)
        assertTrue(planSummaryConsolidationBatch(view4, targetLevel = 1, batchSize = 3, keepRecentL0 = 2).isEmpty())

        val view5 = buildSummaryForestView(l0s.take(5), messages)
        val batch1 = planSummaryConsolidationBatch(view5, targetLevel = 1, batchSize = 3, keepRecentL0 = 2)
        assertEquals(l0s.take(3).map { it.id }, batch1.map { it.id })

        // 合并前 3 条成 L1a，再补 2 条 L0（共 7 条，剩余 4 条未覆盖，不足 2+3=5）-> 暂不触发第二批 L1
        val l1a = createCompressedSummaryNode(assistantId, conversationId, 1, batch1, SemanticSummaryDraft("L1A"), 100_000L)
        val viewAfterL1a = buildSummaryForestView(l0s + l1a, messages)
        assertTrue(planSummaryConsolidationBatch(viewAfterL1a, targetLevel = 1, batchSize = 3, keepRecentL0 = 2).isEmpty())

        // 若 keepRecentL0 = 1，则剩余 4 条 >= 1+3 -> 触发第二批 L1b（l0[3..5]，保留最新 l0[6]）
        val batch2 = planSummaryConsolidationBatch(viewAfterL1a, targetLevel = 1, batchSize = 3, keepRecentL0 = 1)
        assertEquals(l0s.subList(3, 6).map { it.id }, batch2.map { it.id })
        val l1b = createCompressedSummaryNode(assistantId, conversationId, 1, batch2, SemanticSummaryDraft("L1B"), 110_000L)

        // 已有 2 条未覆盖 L1，batchSize = 2 -> 触发 L2 合并
        val viewWithTwoL1 = buildSummaryForestView(l0s + listOf(l1a, l1b), messages)
        val l2Batch = planSummaryConsolidationBatch(viewWithTwoL1, targetLevel = 2, batchSize = 2)
        assertEquals(listOf(l1a.id, l1b.id), l2Batch.map { it.id })
    }

    @Test
    fun parseTieredSummaryResponseHandlesThinkingFencesAndPlainFallback() {
        val rawJson = """
            <thinking>核对时间与关系线</thinking>
            ```json
            {"summary":"第一日入夜两人于客栈核对账簿，林夏坚持独自赴约，我未同意。","timeLabel":"第一日入夜"}
            ```
        """.trimIndent()
        val parsed = parseTieredSummaryResponse(rawJson)
        assertEquals("第一日入夜两人于客栈核对账簿，林夏坚持独自赴约，我未同意。", parsed.summary)
        assertEquals("第一日入夜", parsed.timeLabel)

        val plainSmallModel = "<think>ok</think>\n两人在雨夜赶到药铺外围，决定先观察后门守卫再行动。"
        val fallback = parseTieredSummaryResponse(plainSmallModel)
        assertEquals("两人在雨夜赶到药铺外围，决定先观察后门守卫再行动。", fallback.summary)
        assertEquals("", fallback.timeLabel)
    }

    @Test
    fun dreamDraftAllowsEpisodeSummaryOnlyWhenEnabled() {
        val payload = """
            {
              "changes": [],
              "continuity": null,
              "episodeSummary": {"summary": "两人在客栈定下夜探药铺的计划。", "timeLabel": "入夜"}
            }
        """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) {
            parseDreamDraft(payload, allowEpisodeSummary = false)
        }
        val draft = parseDreamDraft(payload, allowEpisodeSummary = true)
        assertEquals("两人在客栈定下夜探药铺的计划。", draft.episodeSummary?.summary)
        assertEquals("入夜", draft.episodeSummary?.timeLabel)
    }

    @Test
    fun injectTieredSummaryPromptPlacesSummaryRightBeforeLiveChat() {
        val base = listOf(
            UIMessage.system("角色设定"),
            UIMessage.user("最近第一句"),
            UIMessage.assistant("最近第一答"),
        )
        val injected = injectTieredSummaryPrompt(base, "前情分级摘要正文", chatMessageCount = 2)
        assertEquals(4, injected.size)
        assertEquals(MessageRole.SYSTEM, injected[0].role)
        assertEquals("角色设定", injected[0].toText())
        assertEquals(MessageRole.SYSTEM, injected[1].role)
        assertEquals("前情分级摘要正文", injected[1].toText())
        assertEquals("最近第一句", injected[2].toText())
        assertEquals("最近第一答", injected[3].toText())
    }

    @Test
    fun storeRoundTripPersistsNodesIndividuallyAndSurvivesBranchSwitch() = runBlocking {
        val jobs = linkedMapOf<String, SemanticJobEntity>()
        val store = SemanticSummaryForestStore(
            readScopeJobs = { aid, cid -> jobs.values.filter { it.assistantId == aid && it.conversationId == cid && it.kind == SUMMARY_NODE_JOB_KIND } },
            writeJob = { jobs[it.id] = it },
        )
        val branchA = makeMessages(2)
        val branchB = branchA.toMutableList().apply { this[1] = this[1].copy(text = "分支B的另一段助手回复") }
        val leafA = makeL0(branchA, 0, "分支A的剧情摘要")
        val leafB = makeL0(branchB, 0, "分支B的剧情摘要")
        store.put(leafA)
        store.put(leafB)
        assertEquals(2, jobs.size)

        val viewA = store.readView(assistantId, conversationId, branchA)
        assertEquals(listOf(leafA.id), viewA.validLeaves.map { it.id })
        assertEquals(1, viewA.invalidLeafCount)

        val viewB = store.readView(assistantId, conversationId, branchB)
        assertEquals(listOf(leafB.id), viewB.validLeaves.map { it.id })
        assertEquals(1, viewB.invalidLeafCount)
    }
}
