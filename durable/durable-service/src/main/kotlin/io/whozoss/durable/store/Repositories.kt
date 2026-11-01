package io.whozoss.durable.store

import io.whozoss.durable.domain.Incident
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.JudgeCall
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.Watch
import java.time.Instant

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

interface IncidentRepository {
    fun save(incident: Incident): Incident
    fun findById(id: String): Incident?
    fun findByFingerprint(watchId: String, fingerprint: String): Incident?

    /** The most recently seen incident carrying this Jira key (the key a Factory workflow runs for). */
    fun findByJiraKey(jiraKey: String): Incident?
    fun findByWatch(watchId: String, statuses: Set<IncidentStatus>? = null): List<Incident>
    /** Links the incident to a sweep that saw it (graph edge `SEEN_IN`). */
    fun linkToSweep(incidentId: String, sweepId: String)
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
