package io.whozoss.durable.support

import io.whozoss.durable.domain.DurableSettings
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.JudgeCall
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SupervisorCaseState
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.store.CheckpointRepository
import io.whozoss.durable.store.IncidentRepository
import io.whozoss.durable.store.JudgeLedger
import io.whozoss.durable.store.SweepRepository
import io.whozoss.durable.store.WatchRepository
import io.whozoss.durable.store.SettingsRepository
import io.whozoss.durable.store.SupervisorCaseRepository
import java.time.Instant

class InMemorySettingsRepository : SettingsRepository {
    var settings: DurableSettings? = null
    override fun load(): DurableSettings? = settings
    override fun save(settings: DurableSettings): DurableSettings = settings.also { this.settings = it }
}

class InMemoryWatchRepository : WatchRepository {
    val items = linkedMapOf<String, Watch>()
    override fun save(watch: Watch): Watch = watch.also { items[it.id] = it }
    override fun findById(id: String): Watch? = items[id]
    override fun findAll(): List<Watch> = items.values.sortedBy { it.name }
    override fun delete(id: String) {
        items.remove(id)
    }
}

class InMemorySweepRepository : SweepRepository {
    val items = linkedMapOf<String, Sweep>()
    override fun save(sweep: Sweep): Sweep {
        val clash = items.values.firstOrNull { it.id != sweep.id && it.watchId == sweep.watchId && it.slot == sweep.slot }
        check(clash == null) { "slot uniqueness violated" }
        items[sweep.id] = sweep
        return sweep
    }
    override fun findById(id: String): Sweep? = items[id]
    override fun findBySlot(watchId: String, slot: String): Sweep? = items.values.firstOrNull { it.watchId == watchId && it.slot == slot }
    override fun findByWatch(watchId: String, limit: Int): List<Sweep> =
        items.values.filter { it.watchId == watchId }.sortedByDescending { it.createdAt }.take(limit)
}

class InMemoryIncidentRepository : IncidentRepository {
    val items = linkedMapOf<String, WorkItem>()
    val links = mutableSetOf<Pair<String, String>>()
    override fun save(incident: WorkItem): WorkItem = incident.also { items[it.id] = it }
    override fun findById(id: String): WorkItem? = items[id]
    override fun findByFingerprint(watchId: String, fingerprint: String): WorkItem? =
        items.values.firstOrNull { it.watchId == watchId && it.fingerprint == fingerprint }
    override fun findByJiraKey(jiraKey: String): WorkItem? =
        items.values.filter { it.jiraKey == jiraKey }.maxByOrNull { it.lastSeen }
    override fun findByWatch(watchId: String, statuses: Set<IncidentStatus>?): List<WorkItem> =
        items.values.filter { it.watchId == watchId && (statuses == null || it.status in statuses) }.sortedByDescending { it.lastSeen }
    override fun linkToSweep(incidentId: String, sweepId: String) {
        links += incidentId to sweepId
    }
}

class InMemoryJudgeLedger : JudgeLedger {
    val calls = mutableListOf<JudgeCall>()
    override fun record(call: JudgeCall) {
        calls += call
    }
    override fun findBySweep(sweepId: String): List<JudgeCall> = calls.filter { it.sweepId == sweepId }
    override fun countSince(since: Instant): Int = calls.count { it.at >= since }
    override fun usageBetween(from: Instant, to: Instant): io.whozoss.durable.store.JudgeUsage =
        calls.filter { it.at >= from && it.at < to }.let { io.whozoss.durable.store.JudgeUsage(it.size, it.sumOf { c -> c.usd }) }
}

/** Same write-once contract as the Neo4j store. */
class InMemoryRunRecordRepository : io.whozoss.durable.store.RunRecordRepository {
    val items = linkedMapOf<String, io.whozoss.durable.domain.RunRecord>()
    override fun find(key: String) = items[key]
    override fun insert(record: io.whozoss.durable.domain.RunRecord): Boolean =
        if (record.key in items) false else { items[record.key] = record; true }
    override fun replace(record: io.whozoss.durable.domain.RunRecord) { items[record.key] = record }
    override fun findEndedBetween(from: Instant, to: Instant, limit: Int) =
        items.values.filter { (it.runEndedAt ?: it.recordedAt).let { at -> at >= from && at < to } }
            .sortedBy { it.runEndedAt ?: it.recordedAt }.take(limit)
}

/** Same compare-and-set contract as the Neo4j store. */
class InMemorySupervisorCaseRepository : SupervisorCaseRepository {
    val items = mutableMapOf<String, SupervisorCaseState>()
    override fun find(baseCaseId: String): SupervisorCaseState? = synchronized(items) { items[baseCaseId] }
    override fun save(state: SupervisorCaseState): SupervisorCaseState? = synchronized(items) {
        if ((items[state.baseCaseId]?.version ?: 0L) != state.version) {
            null
        } else {
            state.copy(version = state.version + 1).also { items[state.baseCaseId] = it }
        }
    }
}

class InMemoryCheckpointRepository : CheckpointRepository {
    val items = mutableMapOf<Pair<String, String>, String>()
    override fun save(sweepId: String, phase: String, payloadJson: String) {
        items[sweepId to phase] = payloadJson
    }
    override fun find(sweepId: String, phase: String): String? = items[sweepId to phase]
}
