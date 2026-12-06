package me.rerere.rikkahub.data.memory.semantic

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class SemanticMemorySettings(
    val enabled: Boolean = false,
    val embeddingModelId: Uuid? = null,
    val dimensions: Int? = null,
    val topK: Int = 6,
    val minSimilarity: Double = 0.35,
    val candidateMultiplier: Int = 3,
    val rrfK: Int = 60,
    val coreBudget: Int = 2,
    val dream: SemanticDreamSettings = SemanticDreamSettings(),
    val useAssistantContext: Boolean = true,
    val sourceExpansionEnabled: Boolean = false,
    /** 与现有做梦共用提取、调度和事务；启用后另存可校验的剧情状态。 */
    val narrativeStateEnabled: Boolean = false,
    /** 结构化剧情状态的独立 token 预算；默认 600，避免被 RAG 预算挤成残片。 */
    val narrativeStateTokenBudget: Int = 600,
    /** 独立查询重写开关：将近期多轮对话与状态重写为 INTENT + 多条检索短句，原查询基线保留。 */
    val queryPlanningEnabled: Boolean = false,
    /** 查询重写专用聊天模型（可选第三方小模型）；null 回落做梦模型或默认聊天模型。 */
    val queryRewriteModelId: Uuid? = null,
    /** 重写出的自然语言短句是否参与 BM25 词法检索；默认关闭（纯向量），可开启对照效果。 */
    val queryRewriteUseLexical: Boolean = false,
    /** 阶段 3：可逆分级摘要森林（L0 -> L1 -> L2），默认关闭；仅对滚出当前窗口的历史按需注入。 */
    val tieredSummaryEnabled: Boolean = false,
    /** 分级摘要独立注入预算（token，150—4000），置于聊天历史顶部，不挤占召回与状态预算。 */
    val tieredSummaryTokenBudget: Int = 900,
    /** 保留最新 N 批 L0 不压缩成 L1，防止近期剧情出现细节断崖。 */
    val tieredSummaryKeepRecentL0: Int = 2,
    /** 累积多少批未压缩 L0 后合并为 1 条 L1。 */
    val tieredSummaryL1BatchSize: Int = 5,
    /** 累积多少条未压缩 L1 后合并为 1 条 L2。 */
    val tieredSummaryL2BatchSize: Int = 4,
    /** L1/L2 压缩专用聊天模型（可选第三方小模型）；null 回落做梦模型或默认聊天模型。 */
    val tieredSummaryModelId: Uuid? = null,
) {
    fun normalized() = copy(
        dimensions = dimensions?.coerceIn(1, 65536),
        topK = topK.coerceIn(1, 50),
        minSimilarity = if (minSimilarity.isFinite()) minSimilarity.coerceIn(-1.0, 1.0) else 0.35,
        candidateMultiplier = candidateMultiplier.coerceIn(1, 10),
        rrfK = rrfK.coerceIn(1, 1000),
        coreBudget = coreBudget.coerceIn(0, topK.coerceIn(1, 50)),
        narrativeStateTokenBudget = narrativeStateTokenBudget.coerceIn(128, 4000),
        tieredSummaryTokenBudget = tieredSummaryTokenBudget.coerceIn(150, 4000),
        tieredSummaryKeepRecentL0 = tieredSummaryKeepRecentL0.coerceIn(0, 6),
        tieredSummaryL1BatchSize = tieredSummaryL1BatchSize.coerceIn(2, 12),
        tieredSummaryL2BatchSize = tieredSummaryL2BatchSize.coerceIn(2, 10),
        dream = dream.normalized(),
    )
}
