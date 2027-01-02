package io.whozoss.agentos.retention

import mu.KLogging
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.data.neo4j.core.Neo4jClient
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lets only one AgentOS instance run the purge of a given day, when several instances share one database.
 *
 * It is the approach of the prompt scheduler (`SchedulerScanner`): a node under a UNIQUE constraint is the claim, and
 * whoever creates it owns the slot. Here the node is `(:RetentionRun {slot})`, one per UTC day, created by a `MERGE` on
 * the constraint: concurrent instances are serialised by it, the one that creates the node sees its own token come back,
 * the others find the token of the winner. A restart, or a second instance starting late, therefore never purges twice
 * in the same day. Nothing else reads the node, and it holds no case data.
 */
class RetentionSlotClaim(
    private val neo4jClient: Neo4jClient,
) {
    private val schemaEnsured = AtomicBoolean(false)

    /** True when this call created the claim of [slot] (for instance `2026-12-05`), false when it was already claimed. */
    fun claim(slot: String): Boolean {
        ensureSchema()
        val token = UUID.randomUUID().toString()
        val owner =
            try {
                neo4jClient
                    .query(
                        """
                        MERGE (r:RetentionRun {slot: ${'$'}slot})
                        ON CREATE SET r.token = ${'$'}token, r.claimedAt = datetime()
                        RETURN r.token AS token
                        """.trimIndent(),
                    ).bind(slot)
                    .to("slot")
                    .bind(token)
                    .to("token")
                    .fetch()
                    .one()
                    .map { it["token"] as String }
                    .orElse(null)
            } catch (e: DataIntegrityViolationException) {
                // A concurrent instance created the node between our match and our create: the slot is theirs.
                null
            }
        return (owner == token).also { logger.debug { "[Retention] slot $slot claimed=$it" } }
    }

    /** The constraint is what makes the claim safe: created once, idempotently, before the first claim. */
    private fun ensureSchema() {
        if (schemaEnsured.compareAndSet(false, true)) {
            neo4jClient
                .query("CREATE CONSTRAINT retention_run_slot_unique IF NOT EXISTS FOR (r:RetentionRun) REQUIRE r.slot IS UNIQUE")
                .run()
        }
    }

    private companion object : KLogging()
}
