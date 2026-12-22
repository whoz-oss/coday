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
 * ## What it does, at every start
 *
 * 1. **Environments.** Each active binding becomes a `WorkEnvironment` (and `ActiveWorkEnvironment`) with
 *    `id = rootCaseId` and `createdForCaseId = rootCaseId`, every other field copied as it is, `method = WORKTREE`
 *    and a name (the title of the case, cut to [WorkEnvironment.MAX_NAME_LENGTH], else `Environment <8 first chars of
 *    the id>`).
 *    A binding that was soft-deleted (a namespace that was deleted, never a case) is an audit row: it becomes a
 *    removed `WorkEnvironment` under **its own id**, without the active label, since the id of its root case may
 *    belong to a newer binding. It is kept so that nothing the old model recorded disappears from the new one.
 * 2. **Cases of the bindings.** The root case of each migrated environment, and every case below it, get
 *    `environmentId`. The family is followed through the `PARENT_OF` edges **and** through `parentCaseId`, deleted
 *    cases included, because older cases do not always have the edge. It stays inside the namespace of the binding.
 *    A family deeper than [MAX_FAMILY_DEPTH] levels is **not** declared linked: it is logged at ERROR, its binding
 *    keeps no `casesLinkedToWorkEnvironment` mark, and it is tried again (and reported again) at the next start.
 * 3. **Restamp of every active environment.** Whatever happened to the bindings, each non-removed environment whose id
 *    is a case gives its `environmentId` to the cases of that case's family that have none. A case with another
 *    `environmentId` is never touched. This is what makes the cleanup safe against a case that missed its stamp (a
 *    run interrupted, a family cut by the depth bound, a case created by an older version after a rollback and before
 *    a re-upgrade): see [GitWorkspaceLifecycleService], which removes a worktree when no case uses it any more.
 *
 * ## Idempotent and reversible
 *
 * Each source binding is marked (`migratedToWorkEnvironment`, then `casesLinkedToWorkEnvironment`) in the same
 * statement that writes its environment, or once its cases are stamped, so a run interrupted at any point finishes on
 * the next start. **The source bindings are never changed otherwise and never deleted**: rolling back to the previous
 * version finds the bindings in the state they had at migration time (their status, branch and summary are not
 * updated afterwards: those now live on the environment), and ignores the added properties. The previous version's
 * constraints and indexes on the binding label are left in place for the same reason.
 *
 * ## Cost
 *
 * A run with nothing to migrate is not free: it reads the binding nodes that are still unmarked (a null check cannot
 * use an index, so the binding label is scanned, one node per family ever equipped, which is why the marks are not
 * indexed), and it walks the family of **every** active environment, one indexed query per level (`case_parent_case_id`),
 * in pages of [PENDING_ENVIRONMENTS] environments. It writes only what is missing. Each batch is logged at INFO, and
 * the total duration of the run is logged at the end, so that an operator can see what a start costs.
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
    /**
     * What a run did: environments created, cases stamped (the cases of the bindings and the ones the restamp found
     * missing: both zero once everything is migrated), and the families left unlinked because they are too deep.
     */
    data class Result(
        val environments: Long,
        val cases: Long,
        val incompleteFamilies: Long = 0,
    )

    fun migrate(): Result {
        val started = System.nanoTime()
        assertNoDuplicateRootCaseKeys()
        val environments =
            migrateBindings(ACTIVE_BINDINGS, ENVIRONMENT_ID_OF_ACTIVE) + migrateBindings(INACTIVE_BINDINGS, ENVIRONMENT_ID_OF_INACTIVE)
        val linked = stampCasesOfBindings()
        val restamped = restampActiveEnvironments(alreadyReported = linked.incomplete)
        val result = Result(environments, linked.cases + restamped.cases, (linked.incomplete + restamped.incomplete).size.toLong())
        logger.info {
            "[WorkEnvironmentMigration] done in ${(System.nanoTime() - started) / NANOS_PER_MILLI} ms: " +
                "$environments binding(s) migrated, ${result.cases} case(s) linked to their environment" +
                if (result.incompleteFamilies > 0) ", ${result.incompleteFamilies} family(ies) left incomplete (see ERROR)" else ""
        }
        return result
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
            if (batch > 0L) logger.info { "[WorkEnvironmentMigration] $batch binding(s) migrated in this batch ($total so far)" }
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

    /** Cases stamped, and the (distinct) environments whose family could not be followed to its end. */
    private data class Stamped(
        val cases: Long,
        val incomplete: Set<String>,
    ) {
        operator fun plus(other: Stamped) = Stamped(cases + other.cases, incomplete + other.incomplete)
    }

    /**
     * Gives `environmentId` to the cases of every migrated active binding that has not been linked yet, a few
     * environments at a time. A binding whose family was too deep keeps no mark, so it comes back at every start; it
     * is remembered for the duration of this run, or the loop would read it again for ever.
     */
    private fun stampCasesOfBindings(): Stamped {
        var total = Stamped(0, emptySet())
        val attempted = mutableSetOf<String>()
        do {
            val pending =
                neo4jClient
                    .query(
                        """
                        MATCH (b:ActiveCaseResourceBinding)
                        WHERE b.migratedToWorkEnvironment = true AND b.casesLinkedToWorkEnvironment IS NULL
                          AND NOT b.rootCaseId IN ${'$'}attempted
                        RETURN b.rootCaseId AS environmentId, b.namespaceId AS namespaceId
                        LIMIT ${'$'}limit
                        """.trimIndent(),
                    ).bindAll(mapOf("limit" to PENDING_ENVIRONMENTS, "attempted" to attempted.toList()))
                    .fetch()
                    .all()
            var batch = Stamped(0, emptySet())
            pending.forEach { row ->
                val environmentId = row["environmentId"] as String
                attempted += environmentId
                val stamped = stampFamily(environmentId, row["namespaceId"] as String)
                // Only a family followed to its end is declared linked: the mark is what stops it being read again.
                if (stamped.incomplete.isEmpty()) markLinked(environmentId)
                batch += stamped
            }
            total += batch
            if (pending.isNotEmpty()) {
                logger.info {
                    "[WorkEnvironmentMigration] ${pending.size} binding(s) linked to their cases in this batch (${batch.cases} case(s) stamped)"
                }
            }
        } while (pending.isNotEmpty())
        return total
    }

    private fun markLinked(environmentId: String) {
        neo4jClient
            .query("MATCH (b:ActiveCaseResourceBinding {rootCaseId: \$environmentId}) SET b.casesLinkedToWorkEnvironment = true")
            .bind(environmentId)
            .to("environmentId")
            .run()
    }

    /**
     * Restamps the family of every non-removed environment whose id is a case, in pages of [PENDING_ENVIRONMENTS],
     * keyset by id. Only the cases without an `environmentId` are written, so a start with nothing missing writes
     * nothing.
     */
    private fun restampActiveEnvironments(alreadyReported: Set<String>): Stamped {
        var total = Stamped(0, emptySet())
        var after = ""
        do {
            val page =
                neo4jClient
                    .query(
                        """
                        MATCH (e:ActiveWorkEnvironment)
                        WHERE e.id > ${'$'}after AND (e.removed IS NULL OR e.removed = false)
                        MATCH (:Case {id: e.id})
                        RETURN e.id AS id, e.namespaceId AS namespaceId
                        ORDER BY e.id
                        LIMIT ${'$'}limit
                        """.trimIndent(),
                    ).bindAll(mapOf("after" to after, "limit" to PENDING_ENVIRONMENTS))
                    .fetch()
                    .all()
            var batch = Stamped(0, emptySet())
            page.forEach { row ->
                val id = row["id"] as String
                batch += stampFamily(id, row["namespaceId"] as String, report = id !in alreadyReported)
            }
            total += batch
            if (batch.cases >
                0
            ) {
                logger.info {
                    "[WorkEnvironmentMigration] restamp: ${batch.cases} case(s) without environment found in this page of ${page.size}"
                }
            }
            after = page.lastOrNull()?.get("id") as String? ?: after
        } while (page.size == PENDING_ENVIRONMENTS)
        return total
    }

    /**
     * The cases of the family rooted at [environmentId], level by level, that have no environment yet, get it. A family
     * that is still growing after [MAX_FAMILY_DEPTH] levels is stamped as far as it was followed, reported at ERROR,
     * and counted as incomplete: the caller must not treat it as done.
     */
    private fun stampFamily(
        environmentId: String,
        namespaceId: String,
        report: Boolean = true,
    ): Stamped {
        val family = linkedSetOf(environmentId)
        var frontier = listOf(environmentId)
        var depth = 0
        while (frontier.isNotEmpty() && depth < MAX_FAMILY_DEPTH) {
            frontier = childrenOf(frontier, namespaceId).filter { family.add(it) }
            depth++
        }
        val truncated = frontier.isNotEmpty()
        if (truncated && report) {
            logger.error {
                "[WorkEnvironmentMigration] the family of $environmentId is deeper than $MAX_FAMILY_DEPTH levels: the cases " +
                    "below that depth are NOT linked to their environment, and it will be tried again at the next start. " +
                    "Until then the cleanup keeps the worktree."
            }
        }
        val stamped = family.chunked(STAMP_CHUNK_SIZE).sumOf { ids -> setEnvironment(ids, environmentId) }
        return Stamped(stamped, if (truncated) setOf(environmentId) else emptySet())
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

    /** Only a case that has no environment yet is written: one that already has an environment, this one included, is left. */
    private fun setEnvironment(
        ids: List<String>,
        environmentId: String,
    ): Long =
        neo4jClient
            .query(
                """
                MATCH (c:Case)
                WHERE c.id IN ${'$'}ids AND c.environmentId IS NULL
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
        private const val NANOS_PER_MILLI = 1_000_000L

        /** The service bounds delegation well below this: it only defends against a cycle in damaged data. */
        internal const val MAX_FAMILY_DEPTH = 64

        private const val ACTIVE_BINDINGS = "MATCH (b:ActiveCaseResourceBinding)"
        private const val INACTIVE_BINDINGS = "MATCH (b:CaseResourceBinding) WHERE NOT b:ActiveCaseResourceBinding WITH b"
        private const val ENVIRONMENT_ID_OF_ACTIVE = "b.rootCaseId"
        private const val ENVIRONMENT_ID_OF_INACTIVE = "b.id"
    }
}
