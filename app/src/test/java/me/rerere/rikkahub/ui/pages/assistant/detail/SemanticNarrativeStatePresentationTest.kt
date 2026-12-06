package me.rerere.rikkahub.ui.pages.assistant.detail

import me.rerere.rikkahub.data.memory.semantic.*
import org.junit.Assert.*
import org.junit.Test

class SemanticNarrativeStatePresentationTest {
    private val messages = listOf(
        DreamMessage("node", "message", "assistant", "林夏归还了钥匙，约定已经完成。", 1, true),
    )
    private val source = DreamSource("conversation", "node", "message", 0,
        messages[0].snapshotHash, "assistant", 1, 0, messages[0].text.length)
    private fun entry(kind: String = "promise", status: String = "done", reason: String = "钥匙已归还") =
        SemanticStateEntry("entry", kind, "林夏", "归还钥匙", "已归还", status, reason, 1, listOf(source), 0)
    private fun view(entries: List<SemanticStateEntry> = listOf(entry()), pending: Int = 0) =
        SemanticStateView(emptySemanticState("assistant", "conversation").copy(
            coveredCount = 1, prefixHash = semanticStatePrefixHash(messages, 1), entries = entries),
            messages, pending)

    @Test
    fun allFiveGroupsRemainVisibleIncludingClosedPromises() {
        val entries = listOf("scene", "promise", "item", "relationship", "character").mapIndexed { index, kind ->
            entry(kind).copy(id = "entry-$index")
        }
        val groups = semanticNarrativeGroups(entries)
        assertEquals(listOf("人物", "关系", "物品", "约定", "场景"), groups.map { it.label })
        assertEquals(5, groups.sumOf { it.entries.size })
        assertEquals("done", groups.single { it.kind == "promise" }.entries.single().status)
        assertEquals(5, semanticNarrativeGroups(emptyList()).size)
    }

    @Test
    fun closedOutcomeAndReasonAreShownWithoutRevivingThePromise() {
        for ((status, label) in listOf("done" to "已完成", "cancelled" to "已取消", "failed" to "失败")) {
            assertEquals("已结案 · $label", semanticNarrativeStatusLabel(status))
        }
        assertEquals("在进行", semanticNarrativeStatusLabel("open"))
        assertEquals("已清除", semanticNarrativeStatusLabel("cleared"))
        val preview = semanticNarrativeSourcePreview(view(), entry())
        assertTrue(preview.contains("钥匙已归还"))
        assertTrue(preview.contains("已结案"))
        assertTrue(preview.contains("版本 1"))
    }

    @Test
    fun coverageAndGapAreIndependentFromNumberOfEntries() {
        val empty = view(emptyList(), pending = 2)
        val line = semanticNarrativeCoverageLine(empty)
        assertTrue(line.contains("已覆盖 1 条"))
        assertTrue(line.contains("缺口 2 条"))
        assertTrue(line.contains("0 格"))
    }

    @Test
    fun validPrefixWithPendingGapRemainsSafeWhileDisabledOrEmptyCoverageIsRejected() {
        assertTrue(semanticNarrativePreviewSafe(view(), true, "assistant", "conversation"))
        // 前缀有效但尾部存在未做梦缺口时允许预览和提供重写快照（简报头会显式标注边界）。
        assertTrue(semanticNarrativePreviewSafe(view(pending = 1), true, "assistant", "conversation"))
        assertFalse(semanticNarrativePreviewSafe(view(), false, "assistant", "conversation"))
    }

    @Test
    fun metaSummaryFormatsStructuredSceneItemPromiseAndCharacterFields() {
        val item = entry(kind = "item", status = "active", reason = "").copy(
            owner = "林夏", qty = 2, carried = false, location = "城西客栈")
        val itemMeta = semanticNarrativeMetaSummary(item)
        assertTrue(itemMeta.contains("归属：林夏") && itemMeta.contains("数量：×2") && itemMeta.contains("寄存：城西客栈"))
        val scene = entry(kind = "scene", status = "active", reason = "").copy(
            path = listOf("王都", "城西区", "归雁客栈"), participants = listOf("林夏", "顾辰"))
        val sceneMeta = semanticNarrativeMetaSummary(scene)
        assertTrue(sceneMeta.contains("王都 › 城西区 › 归雁客栈") && sceneMeta.contains("在场：林夏、顾辰"))
        val promise = entry(kind = "promise", status = "open", reason = "").copy(
            subkind = "suspense", targetTime = "三日后")
        val promiseMeta = semanticNarrativeMetaSummary(promise)
        assertTrue(promiseMeta.contains("悬念") && promiseMeta.contains("目标时间：三日后"))
    }

    @Test
    fun wrongScopeAndEditedOrIncompleteMessagesCannotBecomePlannerState() {
        assertFalse(semanticNarrativePreviewSafe(view(), true, "another-assistant", "conversation"))
        assertFalse(semanticNarrativePreviewSafe(view(), true, "assistant", "another-conversation"))
        assertFalse(semanticNarrativePreviewSafe(view().copy(messages = listOf(messages[0].copy(text = "钥匙尚未归还"))),
            true, "assistant", "conversation"))
        assertFalse(semanticNarrativePreviewSafe(view().copy(messages = listOf(messages[0].copy(finished = false))),
            true, "assistant", "conversation"))
    }

    @Test
    fun sourcePreviewLocatesMessageAndVerifiedExcerpt() {
        val preview = semanticNarrativeSourcePreview(view(), entry())
        assertTrue(preview.contains("第 1 条原文"))
        assertTrue(preview.contains("message"))
        assertTrue(preview.contains("偏移 0—${messages[0].text.length}"))
        assertTrue(preview.contains(messages[0].text))
    }

    @Test
    fun staleSourceDoesNotDisplayChangedTextAsEvidence() {
        val edited = view().copy(messages = listOf(messages[0].copy(text = "私密的新正文")))
        val preview = semanticNarrativeSourcePreview(edited, entry())
        assertTrue(preview.contains("来源已变化"))
        assertFalse(preview.contains("私密的新正文"))
        assertFalse(preview.contains(messages[0].text))
    }

    @Test
    fun onlyExpansionExclusiveCandidatesAreCountedAndDuplicatesCountOnce() {
        assertEquals(2, semanticPlannedCandidateCount(listOf("a", "b"), listOf("b", "c", "c", "d")))
        assertEquals(0, semanticPlannedCandidateCount(listOf("a"), listOf("a", "a")))
    }

    @Test
    fun queryPlanningStatusesUseChineseAndExplainFallback() {
        assertEquals("已关闭", semanticQueryPlanningStatusLabel("disabled"))
        assertEquals("已生成辅助查询", semanticQueryPlanningStatusLabel("success"))
        for (status in listOf("empty", "timeout", "invalid", "failure")) {
            assertTrue(semanticQueryPlanningStatusLabel(status).contains("沿用普通召回"))
        }
    }

    @Test
    fun unknownInternalStatusNeverLeaksEnglishIntoTheStateLabel() {
        assertEquals("未知状态", semanticNarrativeStatusLabel("future_status"))
        assertFalse(semanticQueryPlanningStatusLabel("future_status").contains("future_status"))
    }

    @Test
    fun dashboardGroupsSceneCharactersItemsAndPlansConsistentWithInjection() {
        val convo = listOf(
            DreamMessage("n0", "m0", "user", "我们到王都城西区的归雁客栈核对账簿，药铺在城西区，木匣寄存在北境关隘。", 1, true),
            DreamMessage("n1", "m1", "assistant", "我收好铜钥匙，林夏左腕包扎，沈清是主线人物，赵掌柜在药铺，陆远在北境关隘，约定今夜子时夜探药铺。", 2, true),
        )
        val window = requireNotNull(semanticStateWindow("conversation", convo, 0))
        val e0 = window.evidence[0].evidenceId
        val e1 = window.evidence[1].evidenceId
        val empty = emptySemanticState("assistant", "conversation")
        val draft = SemanticStateDraft(
            baseRevision = empty.revision,
            changes = listOf(
                SemanticStateChange("set", listOf(e0), kind = "scene", subject = "当前场景", facet = "当前位置",
                    value = "归雁客栈", location = "归雁客栈", path = listOf("王都", "城西区", "归雁客栈")),
                SemanticStateChange("set", listOf(e0), kind = "scene", subject = "当前场景", facet = "互动局势",
                    value = "两人对账", participants = listOf("林夏")),
                SemanticStateChange("set", listOf(e0), kind = "scene", subject = "药铺", facet = "地点",
                    value = "城西老药铺", path = listOf("王都", "城西区", "药铺")),
                SemanticStateChange("set", listOf(e1), kind = "character", subject = "沈清", facet = "身份",
                    value = "主线人物", important = true),
                SemanticStateChange("set", listOf(e1), kind = "character", subject = "林夏", facet = "伤势",
                    value = "左腕包扎", location = "归雁客栈"),
                SemanticStateChange("set", listOf(e1), kind = "character", subject = "赵掌柜", facet = "位置",
                    value = "在药铺", location = "药铺"),
                SemanticStateChange("set", listOf(e1), kind = "character", subject = "陆远", facet = "位置",
                    value = "远在北境", location = "北境关隘"),
                SemanticStateChange("set", listOf(e1), kind = "item", subject = "铜钥匙", facet = "物品",
                    value = "客栈密室钥匙", owner = "林夏", qty = 1, carried = true),
                SemanticStateChange("set", listOf(e0), kind = "item", subject = "木匣", facet = "物品",
                    value = "寄存于北境", owner = "林夏", qty = 1, carried = false, location = "北境关隘"),
                SemanticStateChange("set", listOf(e1), kind = "promise", subject = "林夏", facet = "夜探药铺",
                    value = "午夜前往药铺核对账簿", subkind = "plan", targetTime = "今夜子时"),
            ),
        )
        val cp1 = planSemanticStateChanges(empty, draft, window, convo)
        val stateView = SemanticStateView(cp1, convo, pendingMessages = 0)

        val dash = buildSemanticNarrativeDashboard(stateView)
        assertEquals("归雁客栈", dash.currentLocation)
        assertEquals(listOf("王都", "城西区", "归雁客栈"), dash.currentPath)
        assertEquals("两人对账", dash.focusEntry?.value)
        assertEquals(listOf("药铺"), dash.knownScenes.map { it.subject })
        assertEquals(
            listOf(
                CharacterPresenceTier.IMPORTANT to listOf("沈清"),
                CharacterPresenceTier.PRESENT to listOf("林夏"),
                CharacterPresenceTier.NEARBY to listOf("赵掌柜"),
                CharacterPresenceTier.ABSENT to listOf("陆远"),
            ),
            dash.characterTiers.map { it.tier to it.characters.map { c -> c.subject } },
        )
        assertEquals(listOf("铜钥匙"), dash.reachableItems.map { it.subject })
        assertEquals(listOf("木匣"), dash.storedItems.map { it.subject })
        assertEquals(listOf("林夏"), dash.openPlans.map { it.subject })

        val brief = semanticNarrativeLiveBrief(
            stateView,
            SemanticMemorySettings(enabled = true, narrativeStateEnabled = true, narrativeStateTokenBudget = 800),
            "assistant",
            "conversation",
        )
        assertNotNull(brief)
        assertTrue(brief!!.prompt.contains("当前地点：归雁客栈"))
        assertTrue(brief.prompt.contains("[他处寄存] 木匣"))
        assertNull(
            semanticNarrativeLiveBrief(
                stateView,
                SemanticMemorySettings(enabled = true, narrativeStateEnabled = false),
                "assistant",
                "conversation",
            )
        )
    }
}
