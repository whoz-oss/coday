package io.whozoss.factory.workflow.persistence

import io.whozoss.factory.workflow.domain.WorkflowDefinitionStatuses
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowStatuses
import io.whozoss.factory.workflow.domain.workflowException
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.stereotype.Component
import tools.jackson.databind.ObjectMapper
import java.time.Instant
import java.time.ZoneOffset

/**
 * Serializes archiving of a workflow definition with the creation of durable pins, never with ordinary run or
 * projection updates.
 *
 * Archiving (soft delete) is refused only while a NON-TERMINAL run pins the exact `type@version`. Removed, purged,
 * completed, failed, cancelled and destroyed runs never block it, and an archived definition is refused for any new
 * pin ([assertPinsAvailable]).
 */
@Component
class WorkflowDefinitionArchiveGuard(
    private val client: Neo4jClient,
    private val objectMapper: ObjectMapper,
) {
    /** Locked state of a definition: its hash and its lifecycle status (`ACTIVE` when never archived). */
    data class LockedDefinition(
        val hash: String?,
        val status: String,
    )

    /** Takes the pin lock of the definition and reads its hash and status in one statement; `null` when absent. */
    fun lockState(
        organizationId: String,
        type: String,
        version: String,
    ): LockedDefinition? =
        client
            .query(
                """
                MATCH (d:WorkflowDefinition {id: ${'$'}id})
                SET d.pinLock = coalesce(d.pinLock, 0) + 1
                RETURN d.definitionHash AS hash, coalesce(d.status, 'ACTIVE') AS status
                """.trimIndent(),
            ).bind(WorkflowDefinitionNode.compositeId(organizationId, type, version))
            .to("id")
            .fetch()
            .one()
            .orElse(null)
            ?.let { row ->
                LockedDefinition(row["hash"] as? String, row["status"] as? String ?: WorkflowDefinitionStatuses.ACTIVE)
            }

    fun lock(
        organizationId: String,
        type: String,
        version: String,
    ): String? = lockState(organizationId, type, version)?.hash

    fun assertPinsAvailable(
        organizationId: String,
        versions: Map<String, String>,
        hashes: Map<String, String> = emptyMap(),
    ) {
        versions.toSortedMap().forEach { (type, version) ->
            val state =
                lockState(organizationId, type, version)
                    ?: throw workflowException(
                        WorkflowErrorCodes.WORKFLOW_DEFINITION_NOT_FOUND,
                        "The pinned workflow definition '$type@$version' is unavailable.",
                    )
            if (hashes[type] != null && state.hash != hashes[type]) {
                throw workflowException(
                    WorkflowErrorCodes.WORKFLOW_DEFINITION_MISMATCH,
                    "The pinned workflow definition hash does not match.",
                )
            }
            if (state.status == WorkflowDefinitionStatuses.DEPRECATED) {
                throw workflowException(
                    WorkflowErrorCodes.WORKFLOW_DEFINITION_DEPRECATED,
                    "The workflow definition '$type@$version' is archived and cannot be used for a new run. Edit it and save a new version.",
                )
            }
        }
    }

    /**
     * Refuses archiving while an active workflow uses the exact `type@version`, or a non-terminal parent Run
     * has it in its frozen catalog. The latter protects future fragments, even if the flow is not yet in use.
     * Also checks legacy instances without projections, whose run status lives only in the instance JSON.
     */
    fun assertNoActiveRuns(
        organizationId: String,
        type: String,
        version: String,
    ) {
        val pinKey = "$type@$version"
        val parameters =
            mapOf(
                "organizationId" to organizationId,
                "pinKey" to pinKey,
                "terminal" to WorkflowStatuses.TERMINAL.toList(),
            )
        val activeProjection =
            client
                .query(
                    """
                    MATCH (p:WorkflowProjection {organizationId: ${'$'}organizationId, pinnedDefinition: ${'$'}pinKey})
                    WHERE coalesce(p.lifecycleState, 'active') = 'active' AND NOT coalesce(p.status, '') IN ${'$'}terminal
                    RETURN count(p) > 0 AS active
                    """.trimIndent(),
                ).bindAll(parameters)
                .fetch()
                .one()
                .orElse(null)
                ?.get("active") == true
        val activeParentRun =
            client
                .query(
                    """
                    MATCH (r:FactoryRun {organizationId: ${'$'}organizationId})
                    WHERE ${'$'}pinKey IN coalesce(r.pinnedDefinitions, []) AND NOT coalesce(r.status, '') IN ${'$'}terminal
                    RETURN count(r) > 0 AS active
                    """.trimIndent(),
                ).bindAll(parameters)
                .fetch()
                .one()
                .orElse(null)
                ?.get("active") == true
        if (activeProjection || activeParentRun || hasActiveInstanceWithoutProjection(organizationId, pinKey)) {
            throw workflowException(
                WorkflowErrorCodes.WORKFLOW_DEFINITION_IN_USE_BY_ACTIVE_RUN,
                "Cannot archive '$pinKey': an active workflow uses this definition or an active parent Run has it in its frozen catalog and may use it later. " +
                    "Wait until the run finishes or stop it, then retry. Finished, failed, cancelled and destroyed runs do not block archiving.",
            )
        }
    }

    /**
     * An instance without a projection row is the safety net for a legacy or partially written run. Its run status is
     * only in the instance JSON, so a non-terminal or unreadable status blocks archiving.
     */
    private fun hasActiveInstanceWithoutProjection(
        organizationId: String,
        pinKey: String,
    ): Boolean {
        // Keyset pagination bounds memory without overlooking a blocking instance beyond the first page.
        var after = ""
        while (true) {
            val rows =
                client
                    .query(
                        """
                        MATCH (i:WorkflowInstance {organizationId: ${'$'}organizationId, pinnedDefinition: ${'$'}pinKey})
                        WHERE i.status = 'active' AND (${'$'}after = '' OR i.id > ${'$'}after)
                        OPTIONAL MATCH (p:WorkflowProjection {id: i.id})
                        WITH i, p WHERE p IS NULL
                        RETURN i.id AS id, i.instance AS instance ORDER BY id LIMIT 100
                        """.trimIndent(),
                    ).bindAll(mapOf("organizationId" to organizationId, "pinKey" to pinKey, "after" to after))
                    .fetch()
                    .all()
            for (row in rows) {
                val raw = row["instance"] as? String ?: return true
                val status =
                    runCatching { objectMapper.readValue(raw, Map::class.java)["status"] as? String }.getOrNull()
                if (status == null || !WorkflowStatuses.isTerminal(status)) return true
                after = row["id"] as? String ?: return true
            }
            if (rows.size < 100) return false
        }
    }

    /** Archives the definition: `status = DEPRECATED`, the first archive time is kept, the node is never deleted. */
    fun markDeprecated(
        organizationId: String,
        type: String,
        version: String,
        now: Instant,
    ) {
        client
            .query(
                """
                MATCH (d:WorkflowDefinition {id: ${'$'}id})
                SET d.status = ${'$'}status,
                    d.deprecatedAt = coalesce(d.deprecatedAt, ${'$'}now),
                    d.updatedAt = ${'$'}now
                """.trimIndent(),
            ).bindAll(
                mapOf(
                    "id" to WorkflowDefinitionNode.compositeId(organizationId, type, version),
                    "status" to WorkflowDefinitionStatuses.DEPRECATED,
                    "now" to now.atZone(ZoneOffset.UTC),
                ),
            ).run()
    }
}
