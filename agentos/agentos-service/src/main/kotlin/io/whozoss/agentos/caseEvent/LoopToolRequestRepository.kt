package io.whozoss.agentos.caseEvent

import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.stereotype.Repository
import org.springframework.transaction.annotation.Transactional
import java.time.ZoneOffset
import java.util.UUID

data class ClaimedLoopToolRequest(
    val event: ToolRequestEvent,
    val userId: UUID,
    val agentId: UUID,
    val agentName: String,
    val leaseToken: String,
    val executionStarted: Boolean,
)

/** The request event doubles as the queue entry. Only requests enqueued here have execution metadata. */
@Repository
class LoopToolRequestRepository(
    private val neo4j: Neo4jClient,
    private val events: CaseEventRepository,
) {
    fun enqueue(
        requests: List<ToolRequestEvent>,
        userId: UUID,
        agentId: UUID,
        agentName: String,
    ): List<ToolRequestEvent> =
        neo4j.query(
            $$"""
            MATCH (c:Case {id: $caseId, namespaceId: $namespaceId})
            WHERE c.status = 'RUNNING' AND NOT coalesce(c.removed, false)
            UNWIND $requests AS row
            WITH c, row ORDER BY row.id
            MERGE (r:CaseEvent:ToolRequestEvent {id: row.id})
            ON CREATE SET r += row, r.caseId = c.id, r.namespaceId = c.namespaceId,
                r.executionUserId = $userId, r.executionAgentId = $agentId, r.executionAgentName = $agentName,
                r.executionStatus = 'PENDING', r.executionAvailableAt = datetime.realtime()
            MERGE (r)-[:BELONGS_TO]->(c)
            RETURN r.id AS id
            """,
        ).bindAll(
            mapOf(
                "caseId" to requests.first().caseId.toString(),
                "namespaceId" to requests.first().namespaceId.toString(),
                "requests" to requests.map { request ->
                    mapOf(
                        "id" to request.id.toString(),
                        "toolRequestId" to request.toolRequestId,
                        "toolName" to request.toolName,
                        "args" to request.args,
                        "timestamp" to request.timestamp.atOffset(ZoneOffset.UTC),
                        "created" to request.metadata.created.atOffset(ZoneOffset.UTC),
                        "modified" to request.metadata.modified.atOffset(ZoneOffset.UTC),
                    )
                },
                "userId" to userId.toString(),
                "agentId" to agentId.toString(),
                "agentName" to agentName,
            ),
        ).ids().let { ids ->
            if (ids.isEmpty()) emptyList() else events.findByIds(ids).filterIsInstance<ToolRequestEvent>()
        }

    fun claimBatch(leaseSeconds: Long, limit: Int): List<ClaimedLoopToolRequest> =
        neo4j.query(
            $$"""
            WITH datetime.realtime() AS now
            MATCH (r:ToolRequestEvent)
            WHERE r.executionStatus IN ['PENDING', 'RUNNING'] AND r.executionAvailableAt <= now
              AND NOT coalesce(r.removed, false)
            WITH r ORDER BY r.executionAvailableAt, r.id LIMIT $limit
            WITH r ORDER BY r.id
            $$LOCK_REQUEST
            WHERE r.executionStatus IN ['PENDING', 'RUNNING'] AND r.executionAvailableAt <= datetime.realtime()
              AND NOT coalesce(r.removed, false)
            SET r.executionStatus = 'RUNNING', r.executionLeaseToken = randomUUID(),
                r.executionAvailableAt = datetime.realtime() + duration({seconds: $leaseSeconds})
            RETURN r
            """,
        ).bindAll(mapOf("limit" to limit, "leaseSeconds" to leaseSeconds))
            .fetchAs(ClaimedLoopToolRequest::class.java)
            .mappedBy { _, record ->
                val r = record["r"]
                val id = UUID.fromString(r["id"].asString())
                ClaimedLoopToolRequest(
                    event = ToolRequestEvent(
                        metadata = EntityMetadata(id = id),
                        caseId = UUID.fromString(r["caseId"].asString()),
                        namespaceId = UUID.fromString(r["namespaceId"].asString()),
                        timestamp = r["timestamp"].asZonedDateTime().toInstant(),
                        toolRequestId = r["toolRequestId"].asString(),
                        toolName = r["toolName"].asString(),
                        args = r["args"].asString(null),
                    ),
                    userId = UUID.fromString(r["executionUserId"].asString()),
                    agentId = UUID.fromString(r["executionAgentId"].asString()),
                    agentName = r["executionAgentName"].asString(),
                    leaseToken = r["executionLeaseToken"].asString(),
                    executionStarted = r["executionStarted"].asBoolean(false),
                )
            }.all().toList()

    /** Recheck the lease and parent case immediately before invoking the tool. */
    fun begin(claim: ClaimedLoopToolRequest): Boolean =
        changeLease(claim, "SET r.executionStarted = true", onlyBeforeStart = true)

    fun renew(claim: ClaimedLoopToolRequest, leaseSeconds: Long): Boolean =
        changeLease(
            claim,
            $$"SET r.executionAvailableAt = datetime.realtime() + duration({seconds: $leaseSeconds})",
            mapOf("leaseSeconds" to leaseSeconds),
        )

    private fun changeLease(
        claim: ClaimedLoopToolRequest,
        update: String,
        extra: Map<String, Any> = emptyMap(),
        onlyBeforeStart: Boolean = false,
    ): Boolean =
        neo4j.query(
            $$"""
            MATCH (r:ToolRequestEvent {id: $id})
            $$LOCK_REQUEST
            WHERE $$OWNS_LEASE AND (NOT $onlyBeforeStart OR NOT coalesce(r.executionStarted, false))
            MATCH (r)-[:BELONGS_TO]->(c:Case {status: 'RUNNING'})
            WHERE NOT coalesce(c.removed, false)
            $$update
            RETURN r.id AS id
            """,
        ).bindAll(leaseParameters(claim) + extra + ("onlyBeforeStart" to onlyBeforeStart)).ids().isNotEmpty()

    /** Commit the terminal transition and the case event together. The lease token fences stale workers. */
    @Transactional
    fun complete(
        claim: ClaimedLoopToolRequest,
        result: ToolExecutionResult,
        durationMs: Long? = null,
    ): ToolResponseEvent? = finish(claim, if (result.success) "DONE" else "FAILED", durationMs) { result }

    /** Use the persisted start marker to distinguish a missed deadline from an unknown tool outcome. */
    @Transactional
    fun markTimedOut(claim: ClaimedLoopToolRequest, timeoutSeconds: Long, durationMs: Long): ToolResponseEvent? =
        finish(claim, "FAILED", durationMs) { started ->
            val message = "Tool call timed out after $timeoutSeconds seconds."
            if (started) {
                ToolExecutionResult.error("$message Its outcome is unknown.", OUTCOME_UNKNOWN)
            } else {
                ToolExecutionResult.error("$message The tool was not invoked.", "TIMEOUT")
            }
        }

    private fun finish(
        claim: ClaimedLoopToolRequest,
        status: String,
        durationMs: Long?,
        result: (started: Boolean) -> ToolExecutionResult,
    ): ToolResponseEvent? {
        val started = neo4j.query(
            $$"""
            MATCH (r:ToolRequestEvent {id: $id})
            $$LOCK_REQUEST
            WHERE $$OWNS_LEASE
            SET r.executionStatus = $status
            REMOVE r.executionLeaseToken, r.executionAvailableAt
            RETURN coalesce(r.executionStarted, false) AS started
            """,
        ).bindAll(leaseParameters(claim) + ("status" to status))
            .fetch().one().map { it.getValue("started") as Boolean }.orElse(null)
        return started?.let { saveResponse(claim.event, result(it), durationMs) }
    }

    @Transactional
    fun cancel(requests: List<ToolRequestEvent>): List<ToolResponseEvent> {
        val cancelled = neo4j.query(
            $$"""
            UNWIND $ids AS id
            WITH id ORDER BY id
            MATCH (r:ToolRequestEvent {id: id})
            $$LOCK_REQUEST
            WHERE r.executionStatus IN ['PENDING', 'RUNNING'] AND NOT coalesce(r.removed, false)
            SET r.executionStatus = 'CANCELLED'
            REMOVE r.executionLeaseToken, r.executionAvailableAt
            RETURN r.id AS id, coalesce(r.executionStarted, false) AS started
            """,
        ).bind(requests.map { it.id.toString() }).to("ids")
            .fetch().all().associate { row ->
                UUID.fromString(row.getValue("id") as String) to (row.getValue("started") as Boolean)
            }
        return requests.mapNotNull { request ->
            cancelled[request.id]?.let { started ->
                saveResponse(
                    request,
                    if (started) {
                        uncertainResult()
                    } else {
                        ToolExecutionResult.error("Tool call cancelled before execution.", CANCELLED)
                    },
                )
            }
        }
    }

    fun responses(requests: Collection<ToolRequestEvent>): List<ToolResponseEvent> =
        if (requests.isEmpty()) {
            emptyList()
        } else {
            events.findByIds(requests.map { responseId(it.id) }).filterIsInstance<ToolResponseEvent>()
        }

    private fun saveResponse(
        request: ToolRequestEvent,
        result: ToolExecutionResult,
        durationMs: Long? = null,
    ): ToolResponseEvent =
        events.save(
            ToolResponseEvent(
                metadata = EntityMetadata(id = responseId(request.id)),
                namespaceId = request.namespaceId,
                caseId = request.caseId,
                toolRequestId = request.toolRequestId,
                toolName = request.toolName,
                output = MessageContent.Text(result.output),
                success = result.success,
                durationMs = durationMs,
                toolMetadata = result.errorType?.let { result.metadata + (ERROR_TYPE_KEY to it) } ?: result.metadata,
                images = result.images,
                structuredOutput = result.structuredOutput,
            ),
        ) as ToolResponseEvent

    private fun leaseParameters(claim: ClaimedLoopToolRequest): Map<String, String> =
        mapOf("id" to claim.event.id.toString(), "token" to claim.leaseToken)

    private fun Neo4jClient.RunnableSpec.ids(): Set<UUID> =
        fetchAs(String::class.java).mappedBy { _, record -> record["id"].asString() }.all()
            .mapTo(mutableSetOf(), UUID::fromString)

    companion object {
        // Neo4j must acquire the write lock before rechecking any status or lease predicate.
        private const val LOCK_REQUEST = "SET r.executionLock = true REMOVE r.executionLock WITH r"
        private const val OWNS_LEASE = $$"""
            r.executionStatus = 'RUNNING' AND r.executionLeaseToken = $token
            AND r.executionAvailableAt > datetime.realtime() AND NOT coalesce(r.removed, false)
        """

        private fun responseId(requestId: UUID): UUID = UUID.nameUUIDFromBytes("$requestId:response".toByteArray())

        const val OUTCOME_UNKNOWN = "OUTCOME_UNKNOWN"
        const val CANCELLED = "CANCELLED"
        const val ERROR_TYPE_KEY = "agentos.loop.errorType"

        fun uncertainResult(): ToolExecutionResult =
            ToolExecutionResult.error(
                "Tool execution was interrupted after it started; its outcome is unknown.",
                OUTCOME_UNKNOWN,
            )
    }
}
