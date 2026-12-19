package io.whozoss.durable.store

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.whozoss.durable.domain.RunRecord
import io.whozoss.durable.domain.DurableSettings
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.JudgeCall
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SupervisorCaseState
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import org.springframework.data.neo4j.core.Neo4jClient
import org.springframework.stereotype.Repository
import java.time.Instant

/*
 * Storage model: every aggregate is one node carrying its full JSON document (`doc`) plus the
 * scalar properties needed for lookups, and the graph edges that make the history queryable:
 *
 *   (:DurableSweep)-[:OF_WATCH]->(:DurableWatch)
 *   (:DurableIncident)-[:OF_WATCH]->(:DurableWatch)
 *   (:DurableIncident)-[:SEEN_IN]->(:DurableSweep)
 *   (:DurableJudgeCall)-[:IN_SWEEP]->(:DurableSweep)
 *
 * The document keeps nested value lists (sources, phases, samples, verdicts) without one node per
 * value; the edges carry the relations worth traversing.
 */

@Repository
class Neo4jSettingsRepository(
    private val client: Neo4jClient,
    private val mapper: ObjectMapper,
) : SettingsRepository {
    override fun load(): DurableSettings? =
        client.query("MATCH (s:DurableSettings {id: 'global'}) RETURN s.doc AS doc")
            .fetchAs(String::class.java).one().map { mapper.readValue<DurableSettings>(it) }.orElse(null)

    override fun save(settings: DurableSettings): DurableSettings {
        client.query("MERGE (s:DurableSettings {id: 'global'}) SET s.doc = ${'$'}doc")
            .bind(mapper.writeValueAsString(settings)).to("doc").run()
        return settings
    }
}

@Repository
class Neo4jWatchRepository(
    private val client: Neo4jClient,
    private val mapper: ObjectMapper,
) : WatchRepository {
    override fun save(watch: Watch): Watch {
        client.query(
            """
            MERGE (w:DurableWatch {id: ${'$'}id})
            SET w.doc = ${'$'}doc, w.name = ${'$'}name, w.status = ${'$'}status, w.namespaceId = ${'$'}namespaceId
            """.trimIndent(),
        ).bindAll(
            mapOf(
                "id" to watch.id,
                "doc" to mapper.writeValueAsString(watch),
                "name" to watch.name,
                "status" to watch.status.name,
                "namespaceId" to watch.namespaceId,
            ),
        ).run()
        return watch
    }

    override fun findById(id: String): Watch? =
        client.query("MATCH (w:DurableWatch {id: ${'$'}id}) RETURN w.doc AS doc")
            .bind(id).to("id")
            .fetchAs(String::class.java).one().map { mapper.readValue<Watch>(it) }.orElse(null)

    override fun findAll(): List<Watch> =
        client.query("MATCH (w:DurableWatch) RETURN w.doc AS doc ORDER BY w.name")
            .fetchAs(String::class.java).all().map { mapper.readValue<Watch>(it) }

    override fun delete(id: String) {
        // Sweeps, incidents and judge calls stay: they are the history and can be purged separately.
        client.query("MATCH (w:DurableWatch {id: ${'$'}id}) DETACH DELETE w").bind(id).to("id").run()
    }
}

@Repository
class Neo4jSweepRepository(
    private val client: Neo4jClient,
    private val mapper: ObjectMapper,
) : SweepRepository {
    override fun save(sweep: Sweep): Sweep {
        client.query(
            """
            MERGE (s:DurableSweep {id: ${'$'}id})
            SET s.doc = ${'$'}doc, s.watchId = ${'$'}watchId, s.slot = ${'$'}slot, s.status = ${'$'}status,
                s.createdAt = ${'$'}createdAt
            WITH s
            OPTIONAL MATCH (w:DurableWatch {id: ${'$'}watchId})
            FOREACH (_ IN CASE WHEN w IS NULL THEN [] ELSE [1] END | MERGE (s)-[:OF_WATCH]->(w))
            """.trimIndent(),
        ).bindAll(
            mapOf(
                "id" to sweep.id,
                "doc" to mapper.writeValueAsString(sweep),
                "watchId" to sweep.watchId,
                "slot" to sweep.slot,
                "status" to sweep.status.name,
                "createdAt" to sweep.createdAt.toString(),
            ),
        ).run()
        return sweep
    }

    override fun findById(id: String): Sweep? =
        client.query("MATCH (s:DurableSweep {id: ${'$'}id}) RETURN s.doc AS doc")
            .bind(id).to("id")
            .fetchAs(String::class.java).one().map { mapper.readValue<Sweep>(it) }.orElse(null)

    override fun findBySlot(watchId: String, slot: String): Sweep? =
        client.query("MATCH (s:DurableSweep {watchId: ${'$'}watchId, slot: ${'$'}slot}) RETURN s.doc AS doc")
            .bindAll(mapOf("watchId" to watchId, "slot" to slot))
            .fetchAs(String::class.java).one().map { mapper.readValue<Sweep>(it) }.orElse(null)

    override fun findByWatch(watchId: String, limit: Int): List<Sweep> =
        client.query(
            "MATCH (s:DurableSweep {watchId: ${'$'}watchId}) RETURN s.doc AS doc ORDER BY s.createdAt DESC LIMIT ${'$'}limit",
        ).bindAll(mapOf("watchId" to watchId, "limit" to limit.toLong()))
            .fetchAs(String::class.java).all().map { mapper.readValue<Sweep>(it) }
}

@Repository
class Neo4jIncidentRepository(
    private val client: Neo4jClient,
    private val mapper: ObjectMapper,
) : IncidentRepository {
    override fun save(incident: WorkItem): WorkItem {
        client.query(
            """
            MERGE (i:DurableIncident {id: ${'$'}id})
            SET i.doc = ${'$'}doc, i.watchId = ${'$'}watchId, i.fingerprint = ${'$'}fingerprint,
                i.status = ${'$'}status, i.category = ${'$'}category, i.lastSeen = ${'$'}lastSeen,
                i.jiraKey = ${'$'}jiraKey
            WITH i
            OPTIONAL MATCH (w:DurableWatch {id: ${'$'}watchId})
            FOREACH (_ IN CASE WHEN w IS NULL THEN [] ELSE [1] END | MERGE (i)-[:OF_WATCH]->(w))
            """.trimIndent(),
        ).bindAll(
            mapOf(
                "id" to incident.id,
                "doc" to mapper.writeValueAsString(incident),
                "watchId" to incident.watchId,
                "fingerprint" to incident.fingerprint,
                "status" to incident.status.name,
                "category" to incident.category.name,
                "lastSeen" to incident.lastSeen.toString(),
                "jiraKey" to incident.jiraKey,
            ),
        ).run()
        return incident
    }

    override fun findById(id: String): WorkItem? =
        client.query("MATCH (i:DurableIncident {id: ${'$'}id}) RETURN i.doc AS doc")
            .bind(id).to("id")
            .fetchAs(String::class.java).one().map { mapper.readValue<WorkItem>(it) }.orElse(null)

    override fun findByFingerprint(watchId: String, fingerprint: String): WorkItem? =
        client.query(
            "MATCH (i:DurableIncident {watchId: ${'$'}watchId, fingerprint: ${'$'}fingerprint}) RETURN i.doc AS doc",
        ).bindAll(mapOf("watchId" to watchId, "fingerprint" to fingerprint))
            .fetchAs(String::class.java).one().map { mapper.readValue<WorkItem>(it) }.orElse(null)

    override fun findByJiraKey(jiraKey: String): WorkItem? =
        client.query(
            "MATCH (i:DurableIncident {jiraKey: ${'$'}jiraKey}) RETURN i.doc AS doc ORDER BY i.lastSeen DESC LIMIT 1",
        ).bind(jiraKey).to("jiraKey")
            .fetchAs(String::class.java).one().map { mapper.readValue<WorkItem>(it) }.orElse(null)

    override fun findByWatch(watchId: String, statuses: Set<IncidentStatus>?): List<WorkItem> =
        client.query(
            """
            MATCH (i:DurableIncident {watchId: ${'$'}watchId})
            WHERE ${'$'}statuses IS NULL OR i.status IN ${'$'}statuses
            RETURN i.doc AS doc ORDER BY i.lastSeen DESC
            """.trimIndent(),
        ).bindAll(mapOf("watchId" to watchId, "statuses" to statuses?.map { it.name }))
            .fetchAs(String::class.java).all().map { mapper.readValue<WorkItem>(it) }

    override fun linkToSweep(incidentId: String, sweepId: String) {
        client.query(
            """
            MATCH (i:DurableIncident {id: ${'$'}incidentId}), (s:DurableSweep {id: ${'$'}sweepId})
            MERGE (i)-[:SEEN_IN]->(s)
            """.trimIndent(),
        ).bindAll(mapOf("incidentId" to incidentId, "sweepId" to sweepId)).run()
    }
}

@Repository
class Neo4jSupervisorCaseRepository(
    private val client: Neo4jClient,
    private val mapper: ObjectMapper,
) : SupervisorCaseRepository {
    override fun find(baseCaseId: String): SupervisorCaseState? =
        client.query("MATCH (c:DurableSupervisorCase {key: ${'$'}key}) RETURN c.doc AS doc")
            .bind(baseCaseId).to("key")
            .fetchAs(String::class.java).one().map { mapper.readValue<SupervisorCaseState>(it) }.orElse(null)

    override fun save(state: SupervisorCaseState): SupervisorCaseState? {
        val next = state.copy(version = state.version + 1)
        val params = mapOf("key" to state.baseCaseId, "expected" to state.version, "next" to next.version, "doc" to mapper.writeValueAsString(next))
        val query = if (state.version == 0L) {
            // A node created by this very MERGE has no version yet; an existing one has: it is filtered out.
            """
            MERGE (c:DurableSupervisorCase {key: ${'$'}key})
            WITH c WHERE c.version IS NULL
            SET c.version = ${'$'}next, c.doc = ${'$'}doc
            RETURN count(c) AS n
            """.trimIndent()
        } else {
            """
            MATCH (c:DurableSupervisorCase {key: ${'$'}key, version: ${'$'}expected})
            SET c.version = ${'$'}next, c.doc = ${'$'}doc
            RETURN count(c) AS n
            """.trimIndent()
        }
        val written = client.query(query).bindAll(params).fetchAs(Long::class.java).one().orElse(0L)
        return if (written > 0) next else null
    }
}

@Repository
class Neo4jRunRecordRepository(
    private val client: Neo4jClient,
    private val mapper: ObjectMapper,
) : RunRecordRepository {
    override fun find(key: String): RunRecord? =
        client.query("MATCH (r:DurableRunRecord {key: ${'$'}key}) RETURN r.doc AS doc")
            .bind(key).to("key")
            .fetchAs(String::class.java).one().map { mapper.readValue<RunRecord>(it) }.orElse(null)

    override fun insert(record: RunRecord): Boolean {
        // A node created by this very MERGE has no doc yet; an existing record is left untouched.
        val written = client.query(
            """
            MERGE (r:DurableRunRecord {key: ${'$'}key})
            WITH r WHERE r.doc IS NULL
            SET r.doc = ${'$'}doc, r.endedAt = ${'$'}endedAt
            RETURN count(r) AS n
            """.trimIndent(),
        ).bindAll(params(record)).fetchAs(Long::class.java).one().orElse(0L)
        return written > 0
    }

    override fun replace(record: RunRecord) {
        client.query(
            """
            MERGE (r:DurableRunRecord {key: ${'$'}key})
            SET r.doc = ${'$'}doc, r.endedAt = ${'$'}endedAt
            """.trimIndent(),
        ).bindAll(params(record)).run()
    }

    override fun findEndedBetween(from: Instant, to: Instant, limit: Int): List<RunRecord> =
        client.query(
            """
            MATCH (r:DurableRunRecord) WHERE r.endedAt >= ${'$'}from AND r.endedAt < ${'$'}to
            RETURN r.doc AS doc ORDER BY r.endedAt LIMIT ${'$'}limit
            """.trimIndent(),
        ).bindAll(mapOf("from" to from.toString(), "to" to to.toString(), "limit" to limit.toLong()))
            .fetchAs(String::class.java).all().map { mapper.readValue<RunRecord>(it) }

    /** The end of the run, or the record date when Factory gave none: ISO text, which sorts like the instant. */
    private fun params(record: RunRecord) = mapOf(
        "key" to record.key,
        "doc" to mapper.writeValueAsString(record),
        "endedAt" to (record.runEndedAt ?: record.recordedAt).toString(),
    )
}

@Repository
class Neo4jJudgeLedger(
    private val client: Neo4jClient,
    private val mapper: ObjectMapper,
) : JudgeLedger {
    override fun record(call: JudgeCall) {
        client.query(
            """
            CREATE (c:DurableJudgeCall {id: ${'$'}id, doc: ${'$'}doc, sweepId: ${'$'}sweepId, at: ${'$'}at})
            WITH c
            OPTIONAL MATCH (s:DurableSweep {id: ${'$'}sweepId})
            FOREACH (_ IN CASE WHEN s IS NULL THEN [] ELSE [1] END | MERGE (c)-[:IN_SWEEP]->(s))
            """.trimIndent(),
        ).bindAll(
            mapOf(
                "id" to call.id,
                "doc" to mapper.writeValueAsString(call),
                "sweepId" to call.sweepId,
                "at" to call.at.toString(),
            ),
        ).run()
    }

    override fun findBySweep(sweepId: String): List<JudgeCall> =
        client.query("MATCH (c:DurableJudgeCall {sweepId: ${'$'}sweepId}) RETURN c.doc AS doc ORDER BY c.at")
            .bind(sweepId).to("sweepId")
            .fetchAs(String::class.java).all().map { mapper.readValue<JudgeCall>(it) }

    override fun countSince(since: Instant): Int =
        client.query("MATCH (c:DurableJudgeCall) WHERE c.at >= ${'$'}since RETURN count(c) AS n")
            .bind(since.toString()).to("since")
            .fetchAs(Long::class.java).one().orElse(0L).toInt()

    override fun usageBetween(from: Instant, to: Instant): JudgeUsage {
        // `at` is an ISO instant: compared again on the parsed value, the string bound only narrows the read.
        val calls = client.query("MATCH (c:DurableJudgeCall) WHERE c.at >= ${'$'}from AND c.at <= ${'$'}to RETURN c.doc AS doc")
            .bindAll(mapOf("from" to from.toString(), "to" to to.toString()))
            .fetchAs(String::class.java).all().map { mapper.readValue<JudgeCall>(it) }
            .filter { it.at >= from && it.at < to }
        return JudgeUsage(calls.size, calls.sumOf { it.usd })
    }
}

@Repository
class Neo4jCheckpointRepository(
    private val client: Neo4jClient,
) : CheckpointRepository {
    override fun save(sweepId: String, phase: String, payloadJson: String) {
        client.query(
            "MERGE (c:DurableCheckpoint {sweepId: ${'$'}sweepId, phase: ${'$'}phase}) SET c.payload = ${'$'}payload",
        ).bindAll(mapOf("sweepId" to sweepId, "phase" to phase, "payload" to payloadJson)).run()
    }

    override fun find(sweepId: String, phase: String): String? =
        client.query("MATCH (c:DurableCheckpoint {sweepId: ${'$'}sweepId, phase: ${'$'}phase}) RETURN c.payload AS p")
            .bindAll(mapOf("sweepId" to sweepId, "phase" to phase))
            .fetchAs(String::class.java).one().orElse(null)
}
