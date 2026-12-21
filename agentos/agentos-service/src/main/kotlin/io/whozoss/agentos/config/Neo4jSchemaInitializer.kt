package io.whozoss.agentos.config

import io.whozoss.agentos.sdk.caseEvent.CaseEventType
import mu.KLogging
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.stereotype.Component

@Component
@ConditionalOnExpression(
    "'\${agentos.persistence.mode:embedded-neo4j}' == 'neo4j' " +
        "or '\${agentos.persistence.mode:embedded-neo4j}' == 'embedded-neo4j'",
)
class Neo4jSchemaInitializer(
    private val neo4jClient: Neo4jClient,
) : ApplicationRunner {
    override fun run(args: ApplicationArguments) {
        neo4jClient
            .query(
                "CREATE CONSTRAINT user_group_name_namespace_unique IF NOT EXISTS " +
                    "FOR (g:ActiveUserGroup) REQUIRE (g.name, g.namespaceId) IS UNIQUE",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Constraint user_group_name_namespace_unique ensured" }

        neo4jClient
            .query(
                "CREATE CONSTRAINT namespace_external_id_unique IF NOT EXISTS " +
                    "FOR (n:ActiveNamespace) REQUIRE n.externalId IS UNIQUE",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Constraint namespace_external_id_unique ensured" }

        neo4jClient
            .query(
                "CREATE CONSTRAINT user_external_id_unique IF NOT EXISTS " +
                    "FOR (u:ActiveUser) REQUIRE u.externalId IS UNIQUE",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Constraint user_external_id_unique ensured" }

        neo4jClient
            .query(
                "CREATE INDEX namespace_externalId IF NOT EXISTS FOR (n:Namespace) ON (n.externalId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index namespace_externalId created" }

        neo4jClient
            .query(
                "CREATE INDEX user_externalId IF NOT EXISTS FOR (u:User) ON (u.externalId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index user_externalId created" }

        neo4jClient
            .query(
                "CREATE TEXT INDEX user_email_text_index IF NOT EXISTS FOR (u:User) ON (u.email)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index user_email_text_index created" }

        neo4jClient
            .query(
                "CREATE TEXT INDEX user_externalId_text_index IF NOT EXISTS FOR (u:User) ON (u.externalId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index user_externalId_text_index created" }

        // Not unique: a duplicated email must stay representable, the chat bridge refuses to guess between users.
        neo4jClient
            .query(
                "CREATE INDEX user_email IF NOT EXISTS FOR (u:User) ON (u.email)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index user_email created" }

        // Index on MessageEvent.caseId
        // queries to sort conversations by last-message date without scanning all events.
        neo4jClient
            .query(
                "CREATE INDEX message_event_caseId IF NOT EXISTS FOR (e:MessageEvent) ON (e.caseId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index message_event_caseId created" }

        // Index on CaseEvent.caseId (generic label) — the MessageEvent sub-label index above
        // is not used when queries match on the base CaseEvent label.
        neo4jClient
            .query(
                "CREATE INDEX case_event_case_id IF NOT EXISTS FOR (e:CaseEvent) ON (e.caseId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index case_event_case_id created" }

        // AgentLoop tool queue: one LoopToolExecution node per queued ToolRequestEvent. The uniqueness
        // constraint keeps the concurrent MERGE of an enqueue safe; the index serves the claim scan.
        neo4jClient
            .query(
                "CREATE CONSTRAINT loop_tool_execution_request_id_unique IF NOT EXISTS " +
                    "FOR (x:LoopToolExecution) REQUIRE x.requestId IS UNIQUE",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Constraint loop_tool_execution_request_id_unique ensured" }

        neo4jClient
            .query(
                "CREATE INDEX loop_tool_execution_available IF NOT EXISTS " +
                    "FOR (x:LoopToolExecution) ON (x.status, x.availableAt)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index loop_tool_execution_available created" }

        neo4jClient
            .query(
                "CREATE INDEX case_namespace_id IF NOT EXISTS FOR (c:Case) ON (c.namespaceId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index case_namespace_id created" }

        neo4jClient
            .query(
                "CREATE INDEX case_parent_case_id IF NOT EXISTS FOR (c:Case) ON (c.parentCaseId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index case_parent_case_id created" }

        // The (externalThreadId, createdBy) index exists only on databases that ran earlier commits of this branch; remove once those are cleaned.
        neo4jClient.query("DROP INDEX case_external_thread_creator IF EXISTS").run()
        logger.info { "[Neo4jSchemaInitializer] Legacy index case_external_thread_creator dropped if present" }

        // Chat bridge: creator first, as the channel key is shared by every user: a key prefix then seeks inside one user's cases.
        neo4jClient
            .query(
                "CREATE INDEX case_creator_external_thread IF NOT EXISTS " +
                    "FOR (c:Case) ON (c.createdBy, c.externalThreadId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index case_creator_external_thread created" }

        // Chat bridge: the case a reply under a bot message continues.
        neo4jClient
            .query(
                "CREATE INDEX case_external_reply_thread_creator IF NOT EXISTS " +
                    "FOR (c:Case) ON (c.externalReplyThreadId, c.createdBy)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index case_external_reply_thread_creator created" }

        neo4jClient
            .query(
                "CREATE INDEX agent_config_namespace_id IF NOT EXISTS FOR (a:AgentConfig) ON (a.namespaceId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index agent_config_namespace_id created" }

        neo4jClient
            .query(
                "CREATE INDEX user_group_namespace_id IF NOT EXISTS FOR (g:UserGroup) ON (g.namespaceId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index user_group_namespace_id created" }

        neo4jClient
            .query(
                "CREATE INDEX feedback_case_id IF NOT EXISTS FOR (f:Feedback) ON (f.caseId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index feedback_case_id created" }

        neo4jClient
            .query(
                "CREATE INDEX feedback_case_event_id IF NOT EXISTS FOR (f:Feedback) ON (f.caseEventId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index feedback_case_event_id created" }

        // ── Per-node id uniqueness constraints ──────────────────────────────
        // Every node label that carries an `id` property gets a UNIQUE
        // constraint so Neo4j enforces identity at the storage level and
        // can resolve MATCH (n {id: $x}) with an O(log n) index seek.

        val idConstraints =
            listOf(
                // Root / namespace-scoped entities
                "namespace_id_unique" to "Namespace",
                "user_id_unique" to "User",
                "case_id_unique" to "Case",
                "agent_config_id_unique" to "AgentConfig",
                "ai_provider_id_unique" to "AiProvider",
                "ai_model_id_unique" to "AiModel",
                "integration_config_id_unique" to "IntegrationConfig",
                "user_group_id_unique" to "UserGroup",
                "feedback_id_unique" to "Feedback",
                "prompt_id_unique" to "Prompt",
                "usage_record_id_unique" to "UsageRecord",
                "skill_id_unique" to "Skill",
            )

        // CaseEvent base label + one entry per subtype derived from the canonical enum.
        // CaseEventType.value is the exact Neo4j label string, so this stays in sync
        // automatically whenever a new event subtype is added to the sealed hierarchy.
        val caseEventIdConstraints =
            listOf("case_event_id_unique" to "CaseEvent") +
                CaseEventType.entries.map { type ->
                    val constraintName =
                        type.value
                            .replace(Regex("([A-Z])")) { "_${it.value}" }
                            .trimStart('_')
                            .lowercase() + "_id_unique"
                    constraintName to type.value
                }

        (idConstraints + caseEventIdConstraints).forEach { (constraintName, label) ->
            neo4jClient
                .query(
                    "CREATE CONSTRAINT $constraintName IF NOT EXISTS " +
                        "FOR (n:$label) REQUIRE n.id IS UNIQUE",
                ).run()
            logger.info { "[Neo4jSchemaInitializer] Constraint $constraintName ensured" }
        }

        // Skill doubleKey uniqueness constraint: enforces uniqueness on (namespaceId, lowercased name)
        // while allowing soft-deleted entities via tombstoned doubleKeys.
        neo4jClient
            .query(
                "CREATE CONSTRAINT skill_double_key_unique IF NOT EXISTS " +
                    "FOR (s:Skill) REQUIRE s.doubleKey IS UNIQUE",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Constraint skill_double_key_unique ensured" }

        // Index on Skill.namespaceId: accelerates property-based lookup for namespace-scoped and platform skills.
        neo4jClient
            .query(
                "CREATE INDEX skill_namespace_id IF NOT EXISTS FOR (s:Skill) ON (s.namespaceId)",
            ).run()
        logger.info { "[Neo4jSchemaInitializer] Index skill_namespace_id created" }

        // Backfill @Version on AgentConfig nodes created before the version field was introduced.
        // Spring Data Neo4j's optimistic-locking check generates MATCH WHERE version = ?
        // which fails if the property is absent. Setting version = 0 makes existing nodes
        // compatible without affecting any application logic.
        val backfilled =
            neo4jClient
                .query(
                    "MATCH (a:AgentConfig) WHERE a.version IS NULL SET a.version = 0 RETURN count(a) AS count",
                ).fetchAs(Long::class.java)
                .mappedBy { _, record -> record["count"].asLong() }
                .one()
                .orElse(0L) ?: 0L
        if (backfilled > 0L) {
            logger.info { "[Neo4jSchemaInitializer] Backfilled version=0 on $backfilled AgentConfig node(s)" }
        }

        // Backfill enabled=false on AgentConfig nodes created before the enabled field was introduced.
        // Once all nodes have the property set, Cypher queries can use a.enabled directly
        // without COALESCE(a.enabled, false).
        val backfilledEnabled =
            neo4jClient
                .query(
                    "MATCH (a:AgentConfig) WHERE a.enabled IS NULL SET a.enabled = false RETURN count(a) AS count",
                ).fetchAs(Long::class.java)
                .mappedBy { _, record -> record["count"].asLong() }
                .one()
                .orElse(0L) ?: 0L
        if (backfilledEnabled > 0L) {
            logger.info { "[Neo4jSchemaInitializer] Backfilled enabled=false on $backfilledEnabled AgentConfig node(s)" }
        }
    }

    companion object : KLogging()
}
