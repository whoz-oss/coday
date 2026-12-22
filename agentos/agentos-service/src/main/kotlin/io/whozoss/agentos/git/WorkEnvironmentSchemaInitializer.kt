package io.whozoss.agentos.git

import mu.KLogging
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.stereotype.Component

/**
 * Idempotent Neo4j schema initialiser for [WorkEnvironment], which then runs [WorkEnvironmentMigration].
 *
 * Like [io.whozoss.agentos.caseFlow.CaseVersionBackfill] it runs once every bean exists, **before the web server
 * and the schedulers start**, and not as an `ApplicationRunner`: a request served between the opening of the port and
 * the end of the migration would read `Case.environmentId = null` for a case of an existing family, and its run would
 * start without the worktree.
 *
 * The unique id is what makes allocation safe under concurrency: an environment takes the id of the case it is
 * created for, so two requests creating the same case would each insert the same node, and the second is refused.
 * (It replaces the `case_resource_binding_active_root_case_unique` constraint, which this version no longer needs
 * and does not drop: a rollback to the previous version reads the bindings and needs it.)
 */
@Component
@ConditionalOnExpression(
    "('\${agentos.persistence.mode:in-memory}' == 'neo4j' " +
        "or '\${agentos.persistence.mode:in-memory}' == 'embedded-neo4j') " +
        "and '\${agentos.git.workspaces.enabled:false}'.equalsIgnoreCase('true')",
)
class WorkEnvironmentSchemaInitializer(
    private val neo4jClient: Neo4jClient,
    private val migration: WorkEnvironmentMigration,
) : SmartInitializingSingleton {
    override fun afterSingletonsInstantiated() {
        ensureSchema()
        migration.migrate()
    }

    fun ensureSchema() {
        ensureIdConstraint()
        ensureNamespaceIndex()
        ensureStatusIndex()
        ensureSweepCursorIndex()
    }

    private fun ensureIdConstraint() {
        neo4jClient
            .query(
                """
                CREATE CONSTRAINT work_environment_id_unique IF NOT EXISTS
                FOR (e:WorkEnvironment) REQUIRE e.id IS UNIQUE
                """.trimIndent(),
            ).run()
        logger.debug { "[WorkEnvironmentSchema] constraint 'work_environment_id_unique' ensured" }
    }

    /** Serves [WorkEnvironmentNodeNeo4jRepository.findActiveByNamespaceId], which filters by namespace. */
    private fun ensureNamespaceIndex() {
        neo4jClient
            .query(
                """
                CREATE INDEX work_environment_namespace_lookup IF NOT EXISTS
                FOR (e:WorkEnvironment) ON (e.namespaceId)
                """.trimIndent(),
            ).run()
        logger.debug { "[WorkEnvironmentSchema] index 'work_environment_namespace_lookup' ensured" }
    }

    /** Serves [WorkEnvironmentNodeNeo4jRepository.findActiveByStatusIn], the first page of the worker's sweeps. */
    private fun ensureStatusIndex() {
        neo4jClient
            .query(
                """
                CREATE INDEX work_environment_active_status IF NOT EXISTS
                FOR (e:ActiveWorkEnvironment) ON (e.status, e.created)
                """.trimIndent(),
            ).run()
        logger.debug { "[WorkEnvironmentSchema] index 'work_environment_active_status' ensured" }
    }

    /**
     * Serves [WorkEnvironmentNodeNeo4jRepository.findActiveByStatusInAfter]: the next pages of a
     * sweep are read in `created, id` order, so a page stops after its limit without a sort.
     */
    private fun ensureSweepCursorIndex() {
        neo4jClient
            .query(
                """
                CREATE INDEX work_environment_active_created_id IF NOT EXISTS
                FOR (e:ActiveWorkEnvironment) ON (e.created, e.id)
                """.trimIndent(),
            ).run()
        logger.debug { "[WorkEnvironmentSchema] index 'work_environment_active_created_id' ensured" }
    }

    companion object : KLogging()
}
