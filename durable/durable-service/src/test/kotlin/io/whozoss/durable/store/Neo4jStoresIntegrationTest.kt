package io.whozoss.durable.store

import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import io.whozoss.durable.config.DurableSchemaInitializer
import io.whozoss.durable.domain.DashboardTarget
import io.whozoss.durable.domain.Incident
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.JudgeCall
import io.whozoss.durable.domain.LogSource
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.Watch
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import org.neo4j.driver.AuthTokens
import org.neo4j.driver.Driver
import org.neo4j.driver.GraphDatabase
import org.neo4j.harness.Neo4j
import org.neo4j.harness.Neo4jBuilders
import org.springframework.data.neo4j.core.Neo4jClient
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Cypher of every store against a real (in-process) Neo4j, constraints included. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class Neo4jStoresIntegrationTest {
    private lateinit var neo4j: Neo4j
    private lateinit var driver: Driver
    private lateinit var client: Neo4jClient
    private val mapper = jacksonObjectMapper().registerModule(JavaTimeModule()).disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
    private val now = Instant.parse("2026-01-01T10:00:00Z")

    @BeforeAll
    fun startNeo4j() {
        neo4j = Neo4jBuilders.newInProcessBuilder().withDisabledServer().build()
        driver = GraphDatabase.driver(neo4j.boltURI(), AuthTokens.none())
        client = Neo4jClient.create(driver)
        DurableSchemaInitializer(client).createSchema()
    }

    @AfterAll
    fun stopNeo4j() {
        driver.close()
        neo4j.close()
    }

    @BeforeEach
    fun clean() {
        driver.session().use { it.run("MATCH (n) DETACH DELETE n") }
    }

    private val watch = Watch(
        id = "w1", name = "Prod API", namespaceId = "ns",
        dashboard = DashboardTarget("abc-def-ghi", "API errors"),
        sources = listOf(LogSource("1", "1", "errors", "env:prod", cursor = now)),
        createdAt = now, updatedAt = now,
    )

    @Test
    fun `watches round-trip with their nested document`() {
        val repo = Neo4jWatchRepository(client, mapper)
        repo.save(watch)
        repo.save(watch.copy(name = "Prod API v2"))
        assertEquals(listOf("Prod API v2"), repo.findAll().map { it.name })
        assertEquals(now, repo.findById("w1")!!.sources.single().cursor)
        repo.delete("w1")
        assertNull(repo.findById("w1"))
    }

    @Test
    fun `sweeps are unique per watch and slot, newest first`() {
        Neo4jWatchRepository(client, mapper).save(watch)
        val repo = Neo4jSweepRepository(client, mapper)
        repo.save(Sweep(id = "s1", watchId = "w1", slot = "20260101T1000", createdAt = now, updatedAt = now))
        repo.save(Sweep(id = "s2", watchId = "w1", slot = "20260101T1015", createdAt = now.plusSeconds(900), updatedAt = now))
        assertEquals("s1", repo.findBySlot("w1", "20260101T1000")!!.id)
        assertEquals(listOf("s2", "s1"), repo.findByWatch("w1", 10).map { it.id })
        assertFailsWith<Exception> {
            repo.save(Sweep(id = "s3", watchId = "w1", slot = "20260101T1000", createdAt = now, updatedAt = now))
        }
        val edges = driver.session().use {
            it.run("MATCH (:DurableSweep)-[r:OF_WATCH]->(:DurableWatch {id: 'w1'}) RETURN count(r) AS n").single()["n"].asInt()
        }
        assertEquals(2, edges)
    }

    @Test
    fun `incidents are found by fingerprint and status, and linked to sweeps`() {
        Neo4jWatchRepository(client, mapper).save(watch)
        Neo4jSweepRepository(client, mapper).save(Sweep(id = "s1", watchId = "w1", slot = "x", createdAt = now, updatedAt = now))
        val repo = Neo4jIncidentRepository(client, mapper)
        fun incident(id: String, fp: String, status: IncidentStatus) = Incident(
            id = id, watchId = "w1", fingerprint = fp, service = "api", errorType = "E", pattern = "p", sourceId = "1",
            status = status, firstSeen = now, lastSeen = now, createdAt = now, updatedAt = now,
        )
        repo.save(incident("i1", "fp1", IncidentStatus.DETECTED))
        repo.save(incident("i2", "fp2", IncidentStatus.RESOLVED))
        assertEquals("i1", repo.findByFingerprint("w1", "fp1")!!.id)
        assertEquals(listOf("i1"), repo.findByWatch("w1", setOf(IncidentStatus.DETECTED)).map { it.id })
        assertEquals(2, repo.findByWatch("w1", null).size)
        assertEquals(null, repo.findByJiraKey("BUG-1"))
        repo.save(repo.findById("i2")!!.copy(jiraKey = "BUG-1"))
        assertEquals("i2", repo.findByJiraKey("BUG-1")!!.id)
        repo.linkToSweep("i1", "s1")
        repo.linkToSweep("i1", "s1")
        val seen = driver.session().use {
            it.run("MATCH (:DurableIncident {id: 'i1'})-[r:SEEN_IN]->(:DurableSweep {id: 's1'}) RETURN count(r) AS n").single()["n"].asInt()
        }
        assertEquals(1, seen)
    }

    @Test
    fun `judge ledger and checkpoints`() {
        val ledger = Neo4jJudgeLedger(client, mapper)
        ledger.record(JudgeCall("c1", "s1", "fp", "criticality", "1", "m", 100, 20, 0.001, true, "{}", at = now))
        assertEquals(1, ledger.findBySweep("s1").size)
        assertEquals(1, ledger.countSince(now.minusSeconds(1)))

        val checkpoints = Neo4jCheckpointRepository(client)
        checkpoints.save("s1", "GATHER", "[1]")
        checkpoints.save("s1", "GATHER", "[2]")
        assertEquals("[2]", checkpoints.find("s1", "GATHER"))
        assertTrue(checkpoints.find("s1", "GATE") == null)
    }
}
