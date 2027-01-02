package io.whozoss.agentos.caseEvent

import org.springframework.data.neo4j.repository.Neo4jRepository
import org.springframework.data.neo4j.repository.query.Query
import org.springframework.data.repository.query.Param
import org.springframework.transaction.annotation.Transactional

/**
 * Spring Data Neo4j repository for [CaseEventNode].
 */
interface CaseEventNodeNeo4jRepository : Neo4jRepository<CaseEventNode, String> {
    /**
     * Find all non-removed events for a case, ordered by timestamp then id.
     *
     * Returns `e, r, c` so SDN maps the [CaseEventNode.case] @Relationship field.
     */
    @Query(
        $$"""MATCH (e:CaseEvent)
            WHERE e.caseId = $caseId AND (e.removed IS NULL OR e.removed = false)
            OPTIONAL MATCH (e)-[r:BELONGS_TO]->(c:Case)
            RETURN e, r, c ORDER BY e.timestamp ASC, e.id ASC
            """,
    )
    fun findActiveByCaseId(caseId: String): List<CaseEventNode>

    /**
     * Return the timestamp of the most recent [MessageEventNode] for each of the given case ids.
     *
     * Returns one row per case that has at least one message. Cases with no messages are absent
     * from the result — the caller should fall back to the case's own creation timestamp.
     *
     * The result is a list of maps each holding `caseId` (String) and `lastMessageAt` (ZonedDateTime),
     * returned as a single `collect(...)` column so SDN can map it without a custom converter.
     * The Neo4j driver returns temporal values as [java.time.ZonedDateTime] in raw Map projections;
     * the caller must convert to [java.time.Instant] via [java.time.ZonedDateTime.toInstant].
     *
     * Used by [io.whozoss.agentos.caseFlow.CaseController] to enrich list responses with
     * [io.whozoss.agentos.sdk.api.case.CaseDto.lastMessageAt] without storing the value
     * on the Case node itself.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""UNWIND $caseIds AS cid
            MATCH (msg:MessageEvent {caseId: cid})
            WITH cid, max(msg.timestamp) AS lastMessageAt
            RETURN collect({caseId: cid, lastMessageAt: lastMessageAt})
            """,
    )
    fun findLastMessageTimestamps(
        @Param("caseIds") caseIds: List<String>,
    ): List<Map<String, Any>>

    /**
     * Non-removed [MessageEventNode]s of [caseIds] whose stored content contains [term] (case-insensitive,
     * literal), newest first, at most [maxRows]. The term is a parameter, never concatenated into the query.
     *
     * [MessageEventNode.contentJson] is the serialised content, so the caller must filter the hits on the text
     * it shows (keys and escapes of the JSON also match).
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (e:MessageEvent)
            WHERE e.caseId IN $caseIds AND coalesce(e.removed, false) = false
              AND toLower(e.contentJson) CONTAINS toLower($term)
            RETURN e ORDER BY e.timestamp DESC, e.id DESC LIMIT $maxRows
            """,
    )
    fun searchMessages(
        @Param("caseIds") caseIds: List<String>,
        @Param("term") term: String,
        @Param("maxRows") maxRows: Long,
    ): List<CaseEventNode>

    /**
     * Physically remove the events [eventIds] of [caseId], with their relationships (`DETACH DELETE`) and the
     * `Feedback` nodes attached to them (`FEEDBACK_ON`, free-text comment included), which would otherwise outlive
     * their event. An id that belongs to another case is not touched. Returns the number of events removed.
     *
     * The one hard delete of the event store: every other deletion is a soft delete (`removed = true`).
     */
    @Query(
        $$"""MATCH (e:CaseEvent)
            WHERE e.caseId = $caseId AND e.id IN $eventIds
            OPTIONAL MATCH (f:Feedback) WHERE f.caseEventId = e.id
            WITH e, collect(f) AS feedbacks
            FOREACH (x IN feedbacks | DETACH DELETE x)
            DETACH DELETE e
            RETURN count(*)
            """,
    )
    fun hardDeleteByCaseIdAndIds(
        @Param("caseId") caseId: String,
        @Param("eventIds") eventIds: List<String>,
    ): Long

    /**
     * Physically removes up to [batch] events of [caseIds], with their relationships: called again until it removes
     * less than [batch], so that no transaction holds the whole history of a large case. Returns how many went.
     */
    @Transactional
    @Query(
        $$"""MATCH (e:CaseEvent) WHERE e.caseId IN $caseIds
            WITH e LIMIT $batch
            DETACH DELETE e
            RETURN count(*)
            """,
    )
    fun eraseBatchByCaseIds(
        @Param("caseIds") caseIds: List<String>,
        @Param("batch") batch: Int,
    ): Long

    /**
     * The timestamp of the most recent event of [caseIds], every type counted, as a single-column `collect` of at most
     * one map `{latest: ...}` (a ZonedDateTime, as in [findLastMessageTimestamps]). Empty when none has an event.
     */
    @Transactional(readOnly = true)
    @Query(
        $$"""MATCH (e:CaseEvent) WHERE e.caseId IN $caseIds
            WITH max(e.timestamp) AS latest
            WHERE latest IS NOT NULL
            RETURN collect({latest: latest})
            """,
    )
    fun findLatestTimestamp(
        @Param("caseIds") caseIds: List<String>,
    ): List<Map<String, Any>>
}
