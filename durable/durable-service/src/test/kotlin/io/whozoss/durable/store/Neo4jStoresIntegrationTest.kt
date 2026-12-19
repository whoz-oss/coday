package io.whozoss.durable.store

import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import io.whozoss.durable.config.DurableSchemaInitializer
import io.whozoss.durable.domain.DashboardTarget
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.JudgeCall
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SupervisorCaseState
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.WorkItem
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
        origin = WatchOrigin(SourceKind.DATADOG_LOGS, "abc-def-ghi", "API errors"),
        sources = listOf(WatchSource("1", SourceKind.DATADOG_LOGS, "errors", "env:prod", mapOf("widgetId" to "1"), cursor = now.toString())),
        createdAt = now, updatedAt = now,
    )

    @Test
    fun `watches round-trip with their nested document`() {
        val repo = Neo4jWatchRepository(client, mapper)
        repo.save(watch)
        repo.save(watch.copy(name = "Prod API v2"))
        assertEquals(listOf("Prod API v2"), repo.findAll().map { it.name })
        assertEquals(now, repo.findById("w1")!!.sources.single().cursorInstant)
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
        fun incident(id: String, fp: String, status: IncidentStatus) = WorkItem(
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
    fun `documents stored before the generalisation are still read from Neo4j`() {
        // Written by the previous version: `dashboard`, source without kind, widgetId at the top level, Instant cursor,
        // incident with log fields only (and the label DurableIncident, which did not change).
        driver.session().use {
            it.run(
                "CREATE (:DurableWatch {id: 'old', name: 'Old', status: 'PAUSED', namespaceId: 'ns', doc: \$doc})",
                mapOf("doc" to LegacyDocuments.WATCH),
            )
            it.run(
                "CREATE (:DurableIncident {id: 'oi', watchId: 'old', fingerprint: 'fp', status: 'DETECTED', doc: \$doc})",
                mapOf("doc" to LegacyDocuments.INCIDENT),
            )
        }

        val oldWatch = Neo4jWatchRepository(client, mapper).findById("old")!!
        assertEquals(SourceKind.DATADOG_LOGS, oldWatch.sources.single().kind)
        assertEquals("abc-def-ghi", oldWatch.origin?.ref)
        val oldItem = Neo4jIncidentRepository(client, mapper).findByFingerprint("old", "fp")!!
        assertEquals("api", oldItem.service)
        assertEquals(SourceKind.DATADOG_LOGS, oldItem.sourceKind)
    }

    @Test
    fun `the supervisor case pointer is compare-and-set`() {
        val repo = Neo4jSupervisorCaseRepository(client, mapper)
        assertNull(repo.find("base"))
        val first = repo.save(SupervisorCaseState(baseCaseId = "base", caseId = "base"))!!
        assertEquals(1L, first.version)
        // A second creation (version 0) and a stale write both lose.
        assertNull(repo.save(SupervisorCaseState(baseCaseId = "base", caseId = "other")))
        val second = repo.save(first.copy(generation = 1, caseId = "g1", previousCaseIds = listOf("base")))!!
        assertNull(repo.save(first.copy(caseId = "stale")))
        assertEquals("g1", repo.find("base")!!.caseId)
        assertEquals(2L, repo.find("base")!!.version)
        assertEquals(second.version, repo.find("base")!!.version)
    }

    @Test
    fun `a run record is written once, replaced on purpose, and found by the end of its run`() {
        val repo = Neo4jRunRecordRepository(client, mapper)
        val record = io.whozoss.durable.domain.RunRecord(
            key = "wf-1", outcome = io.whozoss.durable.domain.RunOutcome.PULL_REQUEST, costUsd = 1.5, runEndedAt = now, recordedAt = now,
        )
        assertTrue(repo.insert(record))
        assertTrue(!repo.insert(record.copy(costUsd = 9.0)), "a second insert changes nothing")
        assertEquals(1.5, repo.find("wf-1")!!.costUsd)
        repo.replace(record.copy(jiraKey = "CS-1"))
        assertEquals("CS-1", repo.find("wf-1")!!.jiraKey)
        assertEquals(listOf("wf-1"), repo.findEndedBetween(now.minusSeconds(1), now.plusSeconds(1), 10).map { it.key })
        assertTrue(repo.findEndedBetween(now.plusSeconds(1), now.plusSeconds(60), 10).isEmpty())
    }

    @Test
    fun `judge ledger and checkpoints`() {
        val ledger = Neo4jJudgeLedger(client, mapper)
        ledger.record(JudgeCall("c1", "s1", "fp", "criticality", "1", "m", 100, 20, 0.001, true, "{}", at = now))
        assertEquals(1, ledger.findBySweep("s1").size)
        assertEquals(1, ledger.countSince(now.minusSeconds(1)))
        ledger.record(JudgeCall("c2", "s1", "fp", "criticality", "1", "m", 100, 20, 0.002, true, "{}", at = now.minusSeconds(3600)))
        val usage = ledger.usageBetween(now.minusSeconds(60), now.plusSeconds(60))
        assertEquals(1, usage.calls, "an older call is outside the period")
        assertEquals(0.001, usage.usd, 1e-12)

        val checkpoints = Neo4jCheckpointRepository(client)
        checkpoints.save("s1", "GATHER", "[1]")
        checkpoints.save("s1", "GATHER", "[2]")
        assertEquals("[2]", checkpoints.find("s1", "GATHER"))
        assertTrue(checkpoints.find("s1", "GATE") == null)
    }
}
