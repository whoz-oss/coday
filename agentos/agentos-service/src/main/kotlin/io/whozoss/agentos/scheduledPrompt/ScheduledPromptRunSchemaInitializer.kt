package io.whozoss.agentos.scheduledPrompt

import mu.KLogging
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.stereotype.Component

/**
 * Idempotent Neo4j schema initialiser for [ScheduledPromptRun].
 *
 * Creates:
 * - A composite UNIQUE constraint on `(scheduledPromptId, scheduledFor)` to prevent
 *   double-firing for the same slot.
 * - Auxiliary indexes on [ScheduledPromptRunNode.scheduledPromptId] and
 *   [ScheduledPromptRunNode.status] to back the [ScheduledPromptRunNodeNeo4jRepository.existsActiveByScheduledPromptId]
 *   query.
 */
@Component
@ConditionalOnExpression(
    "'\${agentos.persistence.mode:in-memory}' == 'neo4j' " +
        "or '\${agentos.persistence.mode:in-memory}' == 'embedded-neo4j'",
)
class ScheduledPromptRunSchemaInitializer(
    private val neo4jClient: Neo4jClient,
) : ApplicationRunner {
    override fun run(args: ApplicationArguments) {
        ensureIdUniqueConstraint()
        ensureSlotUniqueConstraint()
        ensureScheduledPromptIdIndex()
        ensureStatusIndex()
    }

    private fun ensureIdUniqueConstraint() {
        neo4jClient
            .query(
                "CREATE CONSTRAINT scheduled_prompt_run_id_unique IF NOT EXISTS " +
                    "FOR (r:ScheduledPromptRun) REQUIRE r.id IS UNIQUE",
            ).run()
        logger.debug { "[ScheduledPromptRunSchema] constraint 'scheduled_prompt_run_id_unique' ensured" }
    }

    private fun ensureSlotUniqueConstraint() {
        neo4jClient
            .query(
                "CREATE CONSTRAINT scheduled_prompt_run_slot_unique IF NOT EXISTS " +
                    "FOR (r:ScheduledPromptRun) REQUIRE (r.scheduledPromptId, r.scheduledFor) IS UNIQUE",
            ).run()
        logger.debug { "[ScheduledPromptRunSchema] constraint 'scheduled_prompt_run_slot_unique' ensured" }
    }

    private fun ensureScheduledPromptIdIndex() {
        neo4jClient
            .query(
                "CREATE INDEX scheduled_prompt_run_sp_id IF NOT EXISTS FOR (r:ScheduledPromptRun) ON (r.scheduledPromptId)",
            ).run()
        logger.debug { "[ScheduledPromptRunSchema] index 'scheduled_prompt_run_sp_id' ensured" }
    }

    private fun ensureStatusIndex() {
        neo4jClient
            .query(
                "CREATE INDEX scheduled_prompt_run_status IF NOT EXISTS FOR (r:ScheduledPromptRun) ON (r.status)",
            ).run()
        logger.debug { "[ScheduledPromptRunSchema] index 'scheduled_prompt_run_status' ensured" }
    }

    companion object : KLogging()
}
