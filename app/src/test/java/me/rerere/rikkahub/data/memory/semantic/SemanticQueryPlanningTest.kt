package me.rerere.rikkahub.data.memory.semantic

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import org.junit.Assert.*
import org.junit.Test

class SemanticQueryPlanningTest {
    private fun hit(id: String, score: Double = 0.8) = SemanticRankHit(id, null, 0.7, score)

    @Test fun `柏宝书行协议解析INTENT与最多四条Q并自动剥离思维链和围栏`() {
        val raw = """
            <think>先想一下人物关系，INTENT: 假的思维链内容，Q: 假查询</think>
            ```text
            INTENT: 林夏在码头准备把银钥匙还给顾辰，两人在出发前再次确认先前的约定。
            - Q1: 林夏向顾辰借用银钥匙时的约定和归还条件
            2. Q: 顾辰此前在码头遭遇变故的经过
            Q: 林夏与顾辰之间的关系转折
            Q: 银钥匙的来历与开启对象
            Q: 第五条超出上限应被忽略
            ```
        """.trimIndent()
        val plan = parseSemanticQueryPlan(raw, currentQuery = "还给他")
        assertEquals("success", plan.status)
        assertTrue(plan.intent.contains("银钥匙"))
        assertFalse(plan.intent.contains("假的思维链"))
        assertEquals(4, plan.queries.size)
        assertEquals("林夏向顾辰借用银钥匙时的约定和归还条件", plan.queries[0])
        assertFalse(plan.queries.any { it.contains("第五条") || it.contains("假查询") })
    }

    @Test fun `单条重复或同文跳过不作废其余有效条并支持JSON回退`() {
        val partial = """
            INTENT: 两人正在药店门口讨论伤势。
            Q: 去药店买药
            Q: 林夏左腕受伤的经过
            Q: 林夏左腕受伤的经过
            Q: NONE
        """.trimIndent()
        val parsed = parseSemanticQueryPlan(partial, currentQuery = "去药店买药")
        assertEquals("success", parsed.status)
        assertEquals(listOf("林夏左腕受伤的经过"), parsed.queries)

        val jsonFallback = """```json
            {"intent":"两人在咖啡馆重逢","queries":[{"text":"咖啡馆初遇的约定"},"旧日信物来历"],"extra":true}
        ```""".trimIndent()
        val fromJson = parseSemanticQueryPlan(jsonFallback, currentQuery = "坐下")
        assertEquals("success", fromJson.status)
        assertEquals("两人在咖啡馆重逢", fromJson.intent)
        assertEquals(listOf("咖啡馆初遇的约定", "旧日信物来历"), fromJson.queries)

        assertEquals("empty", parseSemanticQueryPlan("Q: NONE").status)
        assertEquals("empty", parseSemanticQueryPlan("""{"queries":[]}""").status)
        assertEquals("invalid", parseSemanticQueryPlan("这里没有任何有效格式").status)
    }

    @Test fun `独立重写消息单system加单user剧本并明确标出双我角色身份`() {
        val identity = SemanticRpIdentity(
            characterName = "顾辰",
            userName = "林夏",
            userPersonaDescription = "城西药铺学徒",
        )
        val messages = buildSemanticQueryRewriteMessages(
            SemanticQueryRewriteContext(
                turns = listOf(
                    SemanticRewriteTurn("user", "我明天去码头吧，你别忘带东西。"),
                    SemanticRewriteTurn("assistant", "好，我把钥匙带着。"),
                    SemanticRewriteTurn("user", "我一会儿把它还给他。"),
                ),
                historySummary = "上周两人曾在城西码头立下约定。",
                stateSnapshot = "- [物品] 银钥匙 ×1[顾辰]（随身）：林夏所托",
                identity = identity,
            ),
            systemPrompt = QUERY_REWRITE_SYSTEM,
            tailPrompt = QUERY_REWRITE_TAIL,
        )
        assertEquals(2, messages.size)
        assertEquals(MessageRole.SYSTEM, messages[0].role)
        assertEquals(MessageRole.USER, messages[1].role)
        val systemText = messages[0].toText()
        val userText = messages[1].toText()
        assertTrue(systemText.contains("城西码头"))
        assertTrue(systemText.contains("银钥匙"))
        assertTrue(systemText.contains("顾辰") && systemText.contains("林夏") && systemText.contains("城西药铺学徒"))
        assertTrue(systemText.contains("替换成明确的角色名字"))
        assertTrue(userText.contains("林夏（对方角色）：我明天去码头吧"))
        assertTrue(userText.contains("顾辰（当前扮演角色）：好，我把钥匙带着。"))
        assertTrue(userText.contains("明确角色名字"))
    }

    @Test fun `候选按原二新一轮转且扩展间公平并保留原序`() {
        val baseline = (1..6).map { hit("b$it", 100.0 - it) }
        val merged = mergeSemanticPlannedCandidates(baseline,
            listOf(listOf(hit("b1"), hit("p1"), hit("p2"), hit("p3")),
                listOf(hit("q1"), hit("q2"))))
        assertEquals(listOf("b1", "b2", "p1", "b3", "b4", "q1", "b5", "b6", "p2", "q2", "p3"),
            merged.hits.map { it.id })
        assertEquals(baseline.map { it.id }, merged.baselineCandidateIds)
        assertEquals(listOf("p1", "q1", "p2", "q2", "p3"), merged.plannedCandidateIds)
        assertTrue(merged.hits.zipWithNext().all { (a, b) -> a.score > b.score })
        assertTrue(merged.hits.all { it.score in 0.0..1.0 })
        assertEquals(merged.hits.take(6), applySemanticMmr(merged.hits, 6) { it })
        assertEquals(baseline, mergeSemanticPlannedCandidates(baseline, emptyList()).hits)
    }

    @Test fun `错误扩展能够挤掉部分原TopK必须可见`() {
        val baseline = (1..6).map { hit("b$it") }
        val merged = mergeSemanticPlannedCandidates(baseline, listOf(listOf(hit("wrong"))))
        val selected = applySemanticMmr(merged.hits, 3) { it }.map { it.id }
        assertEquals(listOf("b1", "b2", "wrong"), selected)
        assertFalse("b3" in selected)
        assertTrue("b3" in merged.baselineCandidateIds)
    }

    @Test fun `embedding扩展失败只重试原batch且取消重抛`() = runBlocking {
        val calls = mutableListOf<List<String>>()
        val result = requestSemanticPlannedBatch(listOf("original", "assistant"), listOf("planned")) {
            calls += it
            if ("planned" in it) error("含敏感正文的错误")
            it.map { listOf(1f, 0f) }
        }
        assertEquals(listOf(listOf("original", "assistant", "planned"), listOf("original", "assistant")), calls)
        assertTrue(result.plannedFailed)
        assertEquals(2, result.value.size)
        calls.clear()
        try {
            requestSemanticPlannedBatch(listOf("original"), listOf("planned")) {
                calls += it
                throw CancellationException("外部取消")
            }
            fail("取消必须重抛")
        } catch (_: CancellationException) { assertEquals(1, calls.size) }
    }

    @Test fun `空扩展batch零额外请求`() = runBlocking {
        var calls = 0
        val result = requestSemanticPlannedBatch(listOf("original"), emptyList()) {
            calls++
            assertEquals(listOf("original"), it)
            "ok"
        }
        assertEquals("ok", result.value)
        assertFalse(result.plannedFailed)
        assertEquals(1, calls)
    }
}
