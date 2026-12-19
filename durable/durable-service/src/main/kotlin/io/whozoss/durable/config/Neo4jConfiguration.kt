package io.whozoss.durable.config

import mu.KLogging
import org.neo4j.driver.Driver
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.event.EventListener
import org.springframework.data.neo4j.core.Neo4jClient
import java.time.Clock

/**
 * Neo4j wiring for coday-durable's dedicated database: a [Neo4jClient] on the [Driver] (embedded
 * engine from [EmbeddedNeo4jConfiguration], or Spring Boot's auto-configured driver in `neo4j`
 * mode) and the uniqueness constraints, created idempotently at startup.
 */
@Configuration
class Neo4jConfiguration {
    @Bean
    fun neo4jClient(driver: Driver): Neo4jClient = Neo4jClient.create(driver)

    @Bean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    fun durableSchemaInitializer(client: Neo4jClient) = DurableSchemaInitializer(client)

    companion object : KLogging()
}

class DurableSchemaInitializer(private val client: Neo4jClient) {
    @EventListener(ApplicationReadyEvent::class)
    fun createSchema() {
        STATEMENTS.forEach { client.query(it).run() }
        Neo4jConfiguration.logger.info { "[Durable] Neo4j schema ready (${STATEMENTS.size} statements)" }
    }

    companion object {
        val STATEMENTS = listOf(
            "CREATE CONSTRAINT durable_watch_id IF NOT EXISTS FOR (w:DurableWatch) REQUIRE w.id IS UNIQUE",
            "CREATE CONSTRAINT durable_sweep_id IF NOT EXISTS FOR (s:DurableSweep) REQUIRE s.id IS UNIQUE",
            // A slot is swept once per watch: the at-least-once scheduler cannot create a second sweep.
            "CREATE CONSTRAINT durable_sweep_slot IF NOT EXISTS FOR (s:DurableSweep) REQUIRE (s.watchId, s.slot) IS UNIQUE",
            "CREATE CONSTRAINT durable_incident_id IF NOT EXISTS FOR (i:DurableIncident) REQUIRE i.id IS UNIQUE",
            "CREATE CONSTRAINT durable_incident_fp IF NOT EXISTS FOR (i:DurableIncident) REQUIRE (i.watchId, i.fingerprint) IS UNIQUE",
            "CREATE CONSTRAINT durable_judge_call_id IF NOT EXISTS FOR (c:DurableJudgeCall) REQUIRE c.id IS UNIQUE",
            "CREATE CONSTRAINT durable_checkpoint IF NOT EXISTS FOR (c:DurableCheckpoint) REQUIRE (c.sweepId, c.phase) IS UNIQUE",
            "CREATE CONSTRAINT durable_supervisor_case_key IF NOT EXISTS FOR (c:DurableSupervisorCase) REQUIRE c.key IS UNIQUE",
            "CREATE CONSTRAINT durable_run_record_key IF NOT EXISTS FOR (r:DurableRunRecord) REQUIRE r.key IS UNIQUE",
            "CREATE INDEX durable_run_record_ended IF NOT EXISTS FOR (r:DurableRunRecord) ON (r.endedAt)",
        )
    }
}
