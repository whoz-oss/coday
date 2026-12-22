package io.whozoss.agentos.git

import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.stereotype.Component

/**
 * Turns the `CaseResourceBinding` nodes of the previous version into [WorkEnvironment]s, and tells the cases that
 * use them (#2242, step 2). Nothing changes for anyone: paths, Git registrations, refs and locks are all derived from
 * the id of the environment, and an environment created from a binding takes the id of its root case, which is what
 * named all of them.
 *
 * ## What it does
 *
 * 1. **Environments.** Each active binding becomes a `WorkEnvironment` (and `ActiveWorkEnvironment`) with
 *    `id = rootCaseId` and `createdForCaseId = rootCaseId`, every other field copied as it is, `method = WORKTREE`
 *    and a name (the title of the case, cut to [WorkEnvironment.MAX_NAME_LENGTH], else `Environment <8 first chars of
 *    the id>`).
 *    A binding that was soft-deleted (a namespace that was deleted, never a case) is an audit row: it becomes a
 *    removed `WorkEnvironment` under **its own id**, without the active label, since the id of its root case may
 *    belong to a newer binding. It is kept so that nothing the old model recorded disappears from the new one.
 * 2. **Cases.** The root case of each environment, and every case below it, get `environmentId`. The family is
 *    followed through the `PARENT_OF` edges **and** through `parentCaseId`, deleted cases included, because older
 *    cases do not always have the edge. It stays inside the namespace of the binding.
 *
 * ## Idempotent and reversible
 *
 * Each source binding is marked (`migratedToWorkEnvironment`, then `casesLinkedToWorkEnvironment`) in the same
 * statement that writes its environment, or once its cases are stamped, so a run interrupted at any point finishes on
 * the next start, and a run with nothing left to do reads and writes nothing. **The source bindings are never changed
 * otherwise and never deleted**: rolling back to the previous version finds the bindings in the state they had at
 * migration time (their status, branch and summary are not updated afterwards: those now live on the environment),
 * and ignores the added properties. The previous version's constraints and indexes on the binding label are left in
 * place for the same reason.
 *
 * Refuses to start when two active bindings share a root case: the previous version's constraint made that
 * impossible, so it can only be a manual repair gone wrong, and the migration cannot choose which one is right.
 */
@Component
@ConditionalOnExpression(
    "('\${agentos.persistence.mode:in-memory}' == 'neo4j' " +
        "or '\${agentos.persistence.mode:in-memory}' == 'embedded-neo4j') " +
        "and '\${agentos.git.workspaces.enabled:false}'.equalsIgnoreCase('true')",
)
class WorkEnvironmentMigration(
    private val neo4jClient: Neo4jClient,
) {
    /** What a run did: environments created and cases stamped (both zero once everything is migrated). */
    data class Result(
        val environments: Long,
        val cases: Long,
    )

    fun migrate(): Result {
        assertNoDuplicateRootCaseKeys()
        val environments =
            migrateBindings(ACTIVE_BINDINGS, ENVIRONMENT_ID_OF_ACTIVE) + migrateBindings(INACTIVE_BINDINGS, ENVIRONMENT_ID_OF_INACTIVE)
        val cases = stampCases()
        if (environments > 0 || cases > 0) {
            logger.info {
                "[WorkEnvironmentMigration] migrated $environments binding(s) to work environments, $cases case(s) linked to them"
            }
        }
        return Result(environments, cases)
    }

    private fun assertNoDuplicateRootCaseKeys() {
        val offending =
            neo4jClient
                .query(
                    """
                    MATCH (b:ActiveCaseResourceBinding)
                    WHERE b.migratedToWorkEnvironment IS NULL
                    WITH b.rootCaseId AS key, count(b) AS dups
                    WHERE dups > 1
                    RETURN key ORDER BY dups DESC LIMIT 3
                    """.trimIndent(),
                ).fetchAs(String::class.java)
                .all()
        if (offending.isNotEmpty()) {
            error(
                "[WorkEnvironmentMigration] aborting: ${offending.size} root case(s) own more than one " +
                    "active workspace binding. Soft-delete the extras before next start. " +
                    "Sample: ${offending.joinToString(prefix = "[", postfix = "]")}",
            )
        }
    }

    /** Copies bindings by batches until none of the kind is left to migrate. Returns how many were. */
    private fun migrateBindings(
        match: String,
        environmentId: String,
    ): Long {
        var total = 0L
        do {
            val batch =
                neo4jClient
                    .query(migrationQuery(match, environmentId))
                    .bind(BATCH_SIZE)
                    .to("limit")
                    .fetchAs(Long::class.java)
                    .mappedBy { _, record -> record["migrated"].asLong() }
                    .one()
                    .orElse(0L)
            total += batch
        } while (batch > 0L)
        return total
    }

    /**
     * `MERGE` on the target id keeps the statement idempotent even if the mark of a source were lost: the environment
     * is found, not created twice, and only ever created with what the binding says (`ON CREATE`).
     *
     * The title is read from the case when it exists. A binding older than the version and setup-state backfills of the
     * previous version still reads right: the missing version is 0 and the setup state is derived from the former flags.
     */
    private fun migrationQuery(
        match: String,
        environmentId: String,
    ): String =
        """
        $match
        WHERE b.migratedToWorkEnvironment IS NULL
        WITH b ORDER BY b.created ASC, b.id ASC LIMIT ${'$'}limit
        OPTIONAL MATCH (c:Case {id: b.rootCaseId})
        WITH b, c, $environmentId AS environmentId
        MERGE (e:WorkEnvironment {id: environmentId})
          ON CREATE SET
            e.namespaceId = b.namespaceId,
            e.name = CASE WHEN c.title IS NOT NULL AND trim(c.title) <> '' THEN left(trim(c.title), ${WorkEnvironment.MAX_NAME_LENGTH})
                          ELSE 'Environment ' + left(environmentId, 8) END,
            e.method = '${BuildMethod.WORKTREE.name}',
            e.createdForCaseId = b.rootCaseId,
            e.integrationConfigId = b.integrationConfigId,
            e.status = b.status,
            e.branchName = b.branchName,
            e.baseSha = b.baseSha,
            e.failureReason = b.failureReason,
            e.settingsJson = b.settingsJson,
            e.summaryJson = b.summaryJson,
            e.cleanupReason = b.cleanupReason,
            e.setupState = coalesce(b.setupState, CASE WHEN b.setupCompleted THEN 'COMPLETED' WHEN b.setupStarted THEN 'STARTED' ELSE 'NOT_STARTED' END),
            e.worktreePath = b.worktreePath,
            e.configPathInRepository = b.configPathInRepository,
            e.version = coalesce(b.version, 0),
            e.created = b.created,
            e.createdBy = b.createdBy,
            e.modified = b.modified,
            e.modifiedBy = b.modifiedBy,
            e.removed = b.removed
        FOREACH (ignored IN CASE WHEN b:ActiveCaseResourceBinding THEN [1] ELSE [] END | SET e:ActiveWorkEnvironment)
        SET b.migratedToWorkEnvironment = true
        FOREACH (ignored IN CASE WHEN b:ActiveCaseResourceBinding THEN [] ELSE [1] END | SET b.casesLinkedToWorkEnvironment = true)
        RETURN count(b) AS migrated
        """.trimIndent()

    /**
     * Gives `environmentId` to the cases of every migrated active binding that has not been linked yet, a few
     * environments at a time. Returns how many cases were stamped.
     */
    private fun stampCases(): Long {
        var total = 0L
        do {
            val pending =
                neo4jClient
                    .query(
                        """
                        MATCH (b:ActiveCaseResourceBinding)
                        WHERE b.migratedToWorkEnvironment = true AND b.casesLinkedToWorkEnvironment IS NULL
                        RETURN b.rootCaseId AS environmentId, b.namespaceId AS namespaceId
                        LIMIT ${'$'}limit
                        """.trimIndent(),
                    ).bind(PENDING_ENVIRONMENTS)
                    .to("limit")
                    .fetch()
                    .all()
            pending.forEach { row -> total += stamp(row["environmentId"] as String, row["namespaceId"] as String) }
        } while (pending.isNotEmpty())
        return total
    }

    /** The cases of the family rooted at [environmentId], level by level, then the binding is marked as linked. */
    private fun stamp(
        environmentId: String,
        namespaceId: String,
    ): Long {
        val family = linkedSetOf(environmentId)
        var frontier = listOf(environmentId)
        var depth = 0
        while (frontier.isNotEmpty() && depth < MAX_FAMILY_DEPTH) {
            frontier = childrenOf(frontier, namespaceId).filter { family.add(it) }
            depth++
        }
        if (frontier.isNotEmpty()) {
            logger.warn {
                "[WorkEnvironmentMigration] the family of $environmentId is deeper than $MAX_FAMILY_DEPTH levels: the rest is left on the namespace root"
            }
        }
        val stamped = family.chunked(STAMP_CHUNK_SIZE).sumOf { ids -> setEnvironment(ids, environmentId) }
        neo4jClient
            .query("MATCH (b:ActiveCaseResourceBinding {rootCaseId: \$environmentId}) SET b.casesLinkedToWorkEnvironment = true")
            .bind(environmentId)
            .to("environmentId")
            .run()
        return stamped
    }

    /**
     * The cases whose `parentCaseId` is one of [parents], or that a `PARENT_OF` edge from one of them reaches, in the
     * namespace: both ways, because a case saved before the edge existed has only the property.
     */
    private fun childrenOf(
        parents: List<String>,
        namespaceId: String,
    ): List<String> =
        neo4jClient
            .query(
                """
                MATCH (c:Case)
                WHERE c.parentCaseId IN ${'$'}parents AND c.namespaceId = ${'$'}namespaceId
                RETURN c.id AS id
                UNION
                MATCH (p:Case)-[:PARENT_OF]->(c:Case)
                WHERE p.id IN ${'$'}parents AND c.namespaceId = ${'$'}namespaceId
                RETURN c.id AS id
                """.trimIndent(),
            ).bindAll(mapOf("parents" to parents, "namespaceId" to namespaceId))
            .fetchAs(String::class.java)
            .mappedBy { _, record -> record["id"].asString() }
            .all()
            .toList()

    /** Never takes a case from another environment: only a case that has none yet, or already has this one. */
    private fun setEnvironment(
        ids: List<String>,
        environmentId: String,
    ): Long =
        neo4jClient
            .query(
                """
                MATCH (c:Case)
                WHERE c.id IN ${'$'}ids AND (c.environmentId IS NULL OR c.environmentId = ${'$'}environmentId)
                SET c.environmentId = ${'$'}environmentId
                RETURN count(c) AS stamped
                """.trimIndent(),
            ).bindAll(mapOf("ids" to ids, "environmentId" to environmentId))
            .fetchAs(Long::class.java)
            .mappedBy { _, record -> record["stamped"].asLong() }
            .one()
            .orElse(0L)

    companion object : KLogging() {
        private const val BATCH_SIZE = 200
        private const val PENDING_ENVIRONMENTS = 20
        private const val STAMP_CHUNK_SIZE = 500

        /** The service bounds delegation well below this: it only defends against a cycle in damaged data. */
        private const val MAX_FAMILY_DEPTH = 64

        private const val ACTIVE_BINDINGS = "MATCH (b:ActiveCaseResourceBinding)"
        private const val INACTIVE_BINDINGS = "MATCH (b:CaseResourceBinding) WHERE NOT b:ActiveCaseResourceBinding WITH b"
        private const val ENVIRONMENT_ID_OF_ACTIVE = "b.rootCaseId"
        private const val ENVIRONMENT_ID_OF_INACTIVE = "b.id"
    }
}
