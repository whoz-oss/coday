package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.caseEvent.CaseEventNodeNeo4jRepository
import io.whozoss.agentos.feedback.FeedbackNodeNeo4jRepository
import io.whozoss.agentos.notification.NotificationNodeNeo4jRepository
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Component
import java.time.Instant
import java.time.ZonedDateTime
import java.util.UUID

/**
 * Neo4j-backed [CaseErasureStore]. The Cypher lives in the Spring Data repositories of each kind of node.
 */
@Component
@ConditionalOnExpression(
    "'\${agentos.persistence.mode:embedded-neo4j}' == 'neo4j' " +
        "or '\${agentos.persistence.mode:embedded-neo4j}' == 'embedded-neo4j'",
)
class Neo4jCaseErasureStore(
    private val cases: CaseNodeNeo4jRepository,
    private val events: CaseEventNodeNeo4jRepository,
    private val feedback: FeedbackNodeNeo4jRepository,
    private val notifications: NotificationNodeNeo4jRepository,
) : CaseErasureStore {
    override fun descendantsOf(rootId: UUID): List<UUID> {
        val seen = linkedSetOf(rootId.toString())
        var frontier = listOf(rootId.toString())
        var depth = 0
        // The bound defends against a cycle written by mistake: a legal family is far shallower.
        while (frontier.isNotEmpty() && depth < MAX_DEPTH) {
            frontier = cases.childIds(frontier).filter { seen.add(it) }
            depth++
        }
        return seen.drop(1).map(UUID::fromString)
    }

    override fun workspaceOwners(caseIds: Collection<UUID>): Set<UUID> =
        caseIds.chunkedIds { cases.workspaceOwners(it) }.map(UUID::fromString).toSet()

    override fun eraseEvents(caseIds: Collection<UUID>): Int {
        var total = 0
        caseIds.toStrings().chunked(ID_CHUNK).forEach { chunk ->
            do {
                val removed = events.eraseBatchByCaseIds(chunk, EVENT_BATCH).toInt()
                total += removed
            } while (removed >= EVENT_BATCH)
        }
        return total
    }

    override fun eraseFeedback(caseIds: Collection<UUID>): Int =
        caseIds.toStrings().chunked(ID_CHUNK).sumOf { feedback.eraseByCaseIds(it) }

    override fun eraseNotifications(caseIds: Collection<UUID>): Int =
        caseIds.toStrings().chunked(ID_CHUNK).sumOf { notifications.eraseAboutCases(it) }

    override fun eraseBindings(caseIds: Collection<UUID>): Int =
        caseIds.toStrings().chunked(ID_CHUNK).sumOf { cases.eraseBindings(it).toInt() }

    override fun eraseCases(caseIds: Collection<UUID>): Int =
        caseIds.toStrings().chunked(ID_CHUNK).sumOf { cases.eraseCases(it).toInt() }

    override fun latestEventAt(caseIds: Collection<UUID>): Instant? =
        caseIds
            .toStrings()
            .chunked(ID_CHUNK)
            .mapNotNull { chunk ->
                // A raw map projection: the driver returns the temporal as a ZonedDateTime.
                events
                    .findLatestTimestamp(chunk)
                    .firstOrNull()
                    ?.get("latest")
                    ?.let { (it as ZonedDateTime).toInstant() }
            }.maxOrNull()

    override fun rootsCreatedBefore(
        cutoff: Instant,
        after: RootCursor?,
        limit: Int,
    ): List<Case> =
        cases
            .findRootsCreatedBefore(cutoff, after?.created ?: Instant.EPOCH, after?.id?.toString().orEmpty(), limit)
            .map { it.toDomain() }

    private fun Collection<UUID>.toStrings(): List<String> = map { it.toString() }

    private fun Collection<UUID>.chunkedIds(query: (List<String>) -> List<String>): List<String> =
        toStrings().chunked(ID_CHUNK).flatMap(query)

    private companion object {
        /** Ids per query: a family is a handful of cases, this only bounds a pathological one. */
        const val ID_CHUNK = 500

        /** Events removed per transaction. */
        const val EVENT_BATCH = 500

        const val MAX_DEPTH = 32
    }
}
