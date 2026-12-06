package me.rerere.rikkahub.data.memory.semantic

import kotlinx.serialization.encodeToString

/**
 * 可逆分级摘要森林持久化（复用现有 semantic_job 表，零数据库迁移）：
 * - 每个 L0/L1/L2 节点独立存一行（kind = "summary_forest_node"），避免长剧情突破 CursorWindow 限制；
 * - 节点按确定性内容 ID 幂等写入，不自动删除任何历史或他分支节点，切换分支可完整恢复。
 */
class SemanticSummaryForestStore internal constructor(
    private val readScopeJobs: suspend (assistantId: String, conversationId: String) -> List<SemanticJobEntity>,
    private val writeJob: suspend (SemanticJobEntity) -> Unit,
) {
    constructor(repository: SemanticMemoryRepository) : this(
        readScopeJobs = { assistantId, conversationId ->
            repository.dao.jobsOfKind(assistantId, SUMMARY_NODE_JOB_KIND, conversationId)
        },
        writeJob = { repository.dao.putJob(it) },
    )

    suspend fun readNodes(assistantId: String, conversationId: String): List<SemanticSummaryNode> {
        val jobs = readScopeJobs(assistantId, conversationId)
        return jobs.mapNotNull { job ->
            if (job.assistantId != assistantId || job.conversationId != conversationId || job.kind != SUMMARY_NODE_JOB_KIND) {
                return@mapNotNull null
            }
            runCatching {
                summaryForestJson.decodeFromString<SemanticSummaryNode>(job.payloadJson)
                    .also(::validateSummaryNode)
                    .takeIf { it.assistantId == assistantId && it.conversationId == conversationId }
            }.getOrNull()
        }.sortedWith(compareBy<SemanticSummaryNode> { it.level }.thenBy { it.createdAt }.thenBy { it.id })
    }

    suspend fun readView(
        assistantId: String,
        conversationId: String,
        messages: List<DreamMessage>,
    ): SemanticSummaryView = buildSummaryForestView(readNodes(assistantId, conversationId), messages)

    suspend fun put(node: SemanticSummaryNode) {
        validateSummaryNode(node)
        writeJob(
            SemanticJobEntity(
                id = summaryNodeJobId(node.assistantId, node.conversationId, node.id),
                assistantId = node.assistantId,
                kind = SUMMARY_NODE_JOB_KIND,
                payloadJson = summaryForestJson.encodeToString(node),
                conversationId = node.conversationId,
                updatedAt = node.createdAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
            )
        )
    }
}

internal const val SUMMARY_NODE_JOB_KIND = "summary_forest_node"

private fun summaryScopeHash(assistantId: String, conversationId: String): String =
    dreamHash("${assistantId.length}:$assistantId${conversationId.length}:$conversationId")

internal fun summaryNodeJobId(assistantId: String, conversationId: String, nodeId: String): String =
    "$SUMMARY_NODE_JOB_KIND:${summaryScopeHash(assistantId, conversationId)}:$nodeId"
