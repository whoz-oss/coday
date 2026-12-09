package io.whozoss.durable.store

import io.whozoss.durable.domain.DurableSettings
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.JudgeCall
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SupervisorCaseState
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WorkItem
import java.time.Instant

interface SettingsRepository {
    fun load(): DurableSettings?
    fun save(settings: DurableSettings): DurableSettings
}

interface WatchRepository {
    fun save(watch: Watch): Watch
    fun findById(id: String): Watch?
    fun findAll(): List<Watch>
    fun delete(id: String)
}

interface SweepRepository {
    fun save(sweep: Sweep): Sweep
    fun findById(id: String): Sweep?
    fun findBySlot(watchId: String, slot: String): Sweep?
    /** Most recent first. */
    fun findByWatch(watchId: String, limit: Int = 50): List<Sweep>
}

/** The tracked items (stored under the Neo4j label `DurableIncident`). */
interface IncidentRepository {
    fun save(incident: WorkItem): WorkItem
    fun findById(id: String): WorkItem?
    fun findByFingerprint(watchId: String, fingerprint: String): WorkItem?

    /** The most recently seen item carrying this Jira key (the key a Factory workflow runs for). */
    fun findByJiraKey(jiraKey: String): WorkItem?
    fun findByWatch(watchId: String, statuses: Set<IncidentStatus>? = null): List<WorkItem>
    /** Links the item to a sweep that saw it (graph edge `SEEN_IN`). */
    fun linkToSweep(incidentId: String, sweepId: String)
}

/** Which AgentOS case is the supervisor's current one (see [SupervisorCaseState]). */
interface SupervisorCaseRepository {
    fun find(baseCaseId: String): SupervisorCaseState?

    /**
     * Compare-and-set: stores [state] only if the stored version equals `state.version` (0 = nothing stored). Returns the stored state (version + 1),
     * or null when somebody else wrote meanwhile.
     */
    fun save(state: SupervisorCaseState): SupervisorCaseState?
}

interface JudgeLedger {
    fun record(call: JudgeCall)
    fun findBySweep(sweepId: String): List<JudgeCall>
    fun countSince(since: Instant): Int
}

/** Per-phase checkpoint payloads, so a sweep resumes after the last completed phase. */
interface CheckpointRepository {
    fun save(sweepId: String, phase: String, payloadJson: String)
    fun find(sweepId: String, phase: String): String?
}
