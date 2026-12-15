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

/**
 * Durable queue of AgentLoop tool calls, with leases.
 *
 * The [ToolRequestEvent] stays an immutable history event: nothing here mutates it, the queue only reads its
 * `removed` flag. Each queued request gets a `LoopToolExecution` node holding the mutable job state: status, lease,
 * start marker and the identity of the triggering user and agent. It mirrors the `ScheduledPromptUserRun` pattern:
 * ```
 * (:LoopToolExecution {requestId, status, userId, agentId, agentName, started, availableAt, leaseToken})
 *   -[:EXECUTES]->(:CaseEvent:ToolRequestEvent)-[:BELONGS_TO]->(:Case)
 * ```
 * `LoopToolExecution` is not a Spring Data entity: it is only reached through the raw Cypher of this class, so a
 * save or a soft delete of the event through [CaseEventRepository] can never touch a lease.
 *
 * Terminal executions (DONE, FAILED, CANCELLED) are kept as an audit trail; dropping `availableAt` takes them out of
 * the claim scan index. Requests without an execution node (historical ones, tools executed inline by SIMPLE and
 * ADVANCED agents) are never claimed.
 *
 * Durations are in milliseconds.
 */
@Repository
class LoopToolRequestRepository(
    private val neo4j: Neo4jClient,
    private val caseEventRepository: CaseEventRepository,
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
            ON CREATE SET r += row, r.caseId = c.id, r.namespaceId = c.namespaceId
            MERGE (r)-[:BELONGS_TO]->(c)
            MERGE (x:LoopToolExecution {requestId: row.id})
            ON CREATE SET x.status = $pending, x.availableAt = datetime.realtime(),
                x.userId = $userId, x.agentId = $agentId, x.agentName = $agentName
            MERGE (x)-[:EXECUTES]->(r)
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
                "pending" to LoopToolExecutionStatus.PENDING.name,
                "userId" to userId.toString(),
                "agentId" to agentId.toString(),
                "agentName" to agentName,
            ),
        ).ids().let { ids ->
            if (ids.isEmpty()) emptyList() else caseEventRepository.findByIds(ids).filterIsInstance<ToolRequestEvent>()
        }

    fun claimBatch(leaseMs: Long, limit: Int): List<ClaimedLoopToolRequest> =
        neo4j.query(
            $$"""
            WITH datetime.realtime() AS now
            MATCH (x:LoopToolExecution)-[:EXECUTES]->(r:ToolRequestEvent)
            WHERE x.status IN $claimable AND x.availableAt <= now
              AND NOT coalesce(r.removed, false)
            WITH x, r ORDER BY x.availableAt, x.requestId LIMIT $limit
            WITH x, r ORDER BY x.requestId
            $$LOCK_EXECUTION
            WHERE x.status IN $claimable AND x.availableAt <= datetime.realtime()
              AND NOT coalesce(r.removed, false)
            SET x.status = $running, x.leaseToken = randomUUID(),
                x.availableAt = datetime.realtime() + duration({milliseconds: $leaseMs})
            RETURN x, r
            """,
        ).bindAll(
            mapOf(
                "limit" to limit,
                "leaseMs" to leaseMs,
                "claimable" to CLAIMABLE,
                "running" to LoopToolExecutionStatus.RUNNING.name,
            ),
        ).fetchAs(ClaimedLoopToolRequest::class.java)
            .mappedBy { _, record ->
                val r = record["r"]
                val x = record["x"]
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
                    userId = UUID.fromString(x["userId"].asString()),
                    agentId = UUID.fromString(x["agentId"].asString()),
                    agentName = x["agentName"].asString(),
                    leaseToken = x["leaseToken"].asString(),
                    executionStarted = x["started"].asBoolean(false),
                )
            }.all().toList()

    /** Recheck the lease and parent case immediately before invoking the tool. */
    fun begin(claim: ClaimedLoopToolRequest): Boolean =
        changeLease(claim, "SET x.started = true", onlyBeforeStart = true)

    fun renew(claim: ClaimedLoopToolRequest, leaseMs: Long): Boolean =
        changeLease(
            claim,
            $$"SET x.availableAt = datetime.realtime() + duration({milliseconds: $leaseMs})",
            mapOf("leaseMs" to leaseMs),
        )

    private fun changeLease(
        claim: ClaimedLoopToolRequest,
        update: String,
        extra: Map<String, Any> = emptyMap(),
        onlyBeforeStart: Boolean = false,
    ): Boolean =
        neo4j.query(
            $$"""
            MATCH (x:LoopToolExecution {requestId: $id})-[:EXECUTES]->(r:ToolRequestEvent)
            $$LOCK_EXECUTION
            WHERE $$OWNS_LEASE AND (NOT $onlyBeforeStart OR NOT coalesce(x.started, false))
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
    ): ToolResponseEvent? {
        val status = if (result.success) LoopToolExecutionStatus.DONE else LoopToolExecutionStatus.FAILED
        return finish(claim, status, durationMs) { result }
    }

    /** Use the persisted start marker to distinguish a missed deadline from an unknown tool outcome. */
    @Transactional
    fun markTimedOut(claim: ClaimedLoopToolRequest, timeoutMs: Long, durationMs: Long): ToolResponseEvent? =
        finish(claim, LoopToolExecutionStatus.FAILED, durationMs) { started ->
            val message = "Tool call timed out after $timeoutMs ms."
            if (started) {
                ToolExecutionResult.error("$message Its outcome is unknown.", LoopToolErrorCode.OUTCOME_UNKNOWN.name)
            } else {
                ToolExecutionResult.error("$message The tool was not invoked.", LoopToolErrorCode.TIMEOUT.name)
            }
        }

    private fun finish(
        claim: ClaimedLoopToolRequest,
        status: LoopToolExecutionStatus,
        durationMs: Long?,
        result: (started: Boolean) -> ToolExecutionResult,
    ): ToolResponseEvent? {
        val started = neo4j.query(
            $$"""
            MATCH (x:LoopToolExecution {requestId: $id})-[:EXECUTES]->(r:ToolRequestEvent)
            $$LOCK_EXECUTION
            WHERE $$OWNS_LEASE
            SET x.status = $status
            REMOVE x.leaseToken, x.availableAt
            RETURN coalesce(x.started, false) AS started
            """,
        ).bindAll(leaseParameters(claim) + ("status" to status.name))
            .fetch().one().map { it.getValue("started") as Boolean }.orElse(null)
        return started?.let { saveResponse(claim.event, result(it), durationMs) }
    }

    @Transactional
    fun cancel(requests: List<ToolRequestEvent>): List<ToolResponseEvent> {
        val cancelled = neo4j.query(
            $$"""
            UNWIND $ids AS id
            WITH id ORDER BY id
            MATCH (x:LoopToolExecution {requestId: id})-[:EXECUTES]->(r:ToolRequestEvent)
            $$LOCK_EXECUTION
            WHERE x.status IN $claimable AND NOT coalesce(r.removed, false)
            SET x.status = $cancelled
            REMOVE x.leaseToken, x.availableAt
            RETURN r.id AS id, coalesce(x.started, false) AS started
            """,
        ).bindAll(
            mapOf(
                "ids" to requests.map { it.id.toString() },
                "claimable" to CLAIMABLE,
                "cancelled" to LoopToolExecutionStatus.CANCELLED.name,
            ),
        ).fetch().all().associate { row ->
            UUID.fromString(row.getValue("id") as String) to (row.getValue("started") as Boolean)
        }
        return requests.mapNotNull { request ->
            cancelled[request.id]?.let { started ->
                saveResponse(
                    request,
                    if (started) {
                        uncertainResult()
                    } else {
                        ToolExecutionResult.error(
                            "Tool call cancelled before execution.",
                            LoopToolErrorCode.CANCELLED.name,
                        )
                    },
                )
            }
        }
    }

    fun responses(requests: Collection<ToolRequestEvent>): List<ToolResponseEvent> =
        if (requests.isEmpty()) {
            emptyList()
        } else {
            caseEventRepository.findByIds(requests.map { responseId(it.id) }).filterIsInstance<ToolResponseEvent>()
        }

    private fun saveResponse(
        request: ToolRequestEvent,
        result: ToolExecutionResult,
        durationMs: Long? = null,
    ): ToolResponseEvent =
        caseEventRepository.save(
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
        mapOf(
            "id" to claim.event.id.toString(),
            "token" to claim.leaseToken,
            "running" to LoopToolExecutionStatus.RUNNING.name,
        )

    private fun Neo4jClient.RunnableSpec.ids(): Set<UUID> =
        fetchAs(String::class.java).mappedBy { _, record -> record["id"].asString() }.all()
            .mapTo(mutableSetOf(), UUID::fromString)

    companion object {
        // Neo4j must acquire the write lock before rechecking any status or lease predicate.
        private const val LOCK_EXECUTION = "SET x.lock = true REMOVE x.lock WITH x, r"
        private const val OWNS_LEASE = $$"""
            x.status = $running AND x.leaseToken = $token
            AND x.availableAt > datetime.realtime() AND NOT coalesce(r.removed, false)
        """

        /** Statuses a worker can still claim or cancel: not yet terminal. */
        private val CLAIMABLE = listOf(LoopToolExecutionStatus.PENDING.name, LoopToolExecutionStatus.RUNNING.name)

        private fun responseId(requestId: UUID): UUID = UUID.nameUUIDFromBytes("$requestId:response".toByteArray())

        /** Key of the `toolMetadata` of a response under which the queue keeps the `errorType` of its result. */
        const val ERROR_TYPE_KEY = "agentos.loop.errorType"

        fun uncertainResult(): ToolExecutionResult =
            ToolExecutionResult.error(
                "Tool execution was interrupted after it started; its outcome is unknown.",
                LoopToolErrorCode.OUTCOME_UNKNOWN.name,
            )
    }
}
