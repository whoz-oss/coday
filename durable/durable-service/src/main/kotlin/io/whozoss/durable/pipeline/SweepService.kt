package io.whozoss.durable.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.FailureResponse
import io.whozoss.durable.domain.FeedbackRoutingMode
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.PhaseState
import io.whozoss.durable.domain.PhaseStatus
import io.whozoss.durable.domain.ReadinessVerdict
import io.whozoss.durable.domain.RequiredAction
import io.whozoss.durable.domain.StatusChange
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SweepCost
import io.whozoss.durable.domain.SweepPhase
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.domain.TriageProfile
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.domain.factoryNamespaceId
import io.whozoss.durable.factory.FactoryWorkflows
import io.whozoss.durable.judge.JudgeScope
import io.whozoss.durable.notify.Notifier
import io.whozoss.durable.store.CheckpointRepository
import io.whozoss.durable.store.IncidentRepository
import io.whozoss.durable.store.JudgeLedger
import io.whozoss.durable.store.SweepRepository
import io.whozoss.durable.store.WatchRepository
import io.whozoss.durable.tracker.CommentOutcome
import io.whozoss.durable.tracker.TicketOutcome
import io.whozoss.durable.tracker.TicketTracker
import io.whozoss.durable.tracker.TransitionOutcome
import mu.KLogging
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** Result of run_log_sweep: the sweep, and a one-line message about it. */
data class SweepRun(
    val sweep: Sweep,
    val alreadySwept: Boolean,
    val message: String,
)

class NotFoundException(message: String) : RuntimeException(message)

/**
 * The durable, checkpointed sweep (pi-durable's run_news_sweep), independent of what it watches:
 *
 * RECONCILE (Factory workflows → PR, stalled sweeps, resolved items) → GATHER (each source's
 * [SourceAdapter] reads since its cursor) → GATE (the [TriagePolicy] of the watch's profile)
 * → DEDUPE (policy) → RANK (impact, in code) → TRIAGE (policy, item upsert) → PLAN (required
 * actions, in code) → ACT (the actions, in code, no LLM) → NOTIFY (Slack). The sweep closes itself (COMPLETED, or STALLED when an action failed).
 *
 * Each phase stores its output as a checkpoint; a sweep interrupted mid-way resumes after the last
 * completed phase. One sweep per (watch, slot). A source kind without adapter fails the sweep with a
 * clear message (STALLED/FAILED sweep in the cockpit), the service itself keeps running.
 */
@Service
class SweepService(
    private val watches: WatchRepository,
    private val sweeps: SweepRepository,
    private val incidents: IncidentRepository,
    private val checkpoints: CheckpointRepository,
    private val ledger: JudgeLedger,
    private val adapters: SourceAdapters,
    private val policies: TriagePolicies,
    private val notifier: Notifier,
    private val factory: FactoryWorkflows,
    private val tickets: TicketTracker,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    properties: DurableProperties,
    /** The architect analysis of a failed Factory execution; null in fixtures that never analyse (a DIAGNOSE_FAILURE action is then refused, never swallowed). */
    private val diagnosis: FailureDiagnosisService? = null,
    /** Decides which ready items wait for the merge of another one (see [RunSequencingService]); null in fixtures that never sequence. */
    private val sequencing: RunSequencingService? = null,
    /** Writes the activity records of finished Factory executions; null in fixtures that never record. */
    private val runRecorder: RunRecorder? = null,
    /** Hands the triaged Slack feedback messages over and answers them; null in fixtures that never route (the action is then refused). */
    private val feedbackRouting: FeedbackRoutingService? = null,
    /** Reads the triagers' corrections of the Slack feedback messages; null in fixtures that never correct. */
    private val feedbackReread: FeedbackRereadService? = null,
) {
    private val sweepProps = properties.sweep

    // ---------------------------------------------------------------------------------------
    // run_log_sweep
    // ---------------------------------------------------------------------------------------

    fun run(watchId: String, trigger: SweepTrigger): SweepRun {
        val watch = watches.findById(watchId) ?: throw NotFoundException("Watch $watchId not found")
        if (trigger == SweepTrigger.AGENT && watch.status != WatchStatus.ACTIVE) {
            return SweepRun(
                sweep = placeholder(watch),
                alreadySwept = true,
                message = "Watch ${watch.name} is paused: nothing to do.",
            )
        }
        val now = clock.instant()
        markStalledSweeps(watch, now)

        val slot = SlotCalculator.slot(now, watch.schedule.everyMinutes)
        val existing = sweeps.findBySlot(watch.id, slot)
        if (existing != null) return replay(watch, existing, now)

        // A Factory baseline is a one-time snapshot. Finish persisting its history before a later slot can treat the same executions as new failures.
        // Replay uses the original checkpoint, never a fresh Factory read. This does not resume unrelated failed sweeps or repeat their actions.
        val interruptedBaseline = if (watch.sources.any { it.kind == SourceKind.FACTORY_RUNS }) sweeps.findByWatch(watch.id).firstOrNull { previous ->
            previous.status in setOf(SweepStatus.FAILED, SweepStatus.STALLED) &&
                previous.phase(SweepPhase.TRIAGE).status != PhaseStatus.DONE &&
                checkpoints.find(previous.id, SweepPhase.GATHER.name)?.let { saved ->
                    mapper.readValue<GatherResult>(saved).candidates.any { it.sourceKind == SourceKind.FACTORY_RUNS && it.baseline }
                } == true
        } else null
        if (interruptedBaseline != null) return replay(watch, interruptedBaseline, now)

        val sweep = try {
            sweeps.save(
                Sweep(
                    id = UUID.randomUUID().toString(),
                    watchId = watch.id,
                    slot = slot,
                    trigger = trigger,
                    windowTo = now,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        } catch (e: Exception) {
            // Lost the (watchId, slot) uniqueness race against a concurrent run: replay the winner.
            val winner = sweeps.findBySlot(watch.id, slot) ?: throw e
            return replay(watch, winner, now)
        }
        return execute(watch, sweep)
    }

    /** A second call for a slot: finished → "already swept"; dead or stalled → resume; alive → wait. */
    private fun replay(watch: Watch, sweep: Sweep, now: Instant): SweepRun {
        val dead = sweep.status == SweepStatus.RUNNING &&
            Duration.between(sweep.updatedAt, now) > Duration.ofMinutes(sweepProps.staleRunningMinutes)
        val phasesDone = sweep.phases.all { it.status == PhaseStatus.DONE }
        return when {
            sweep.status == SweepStatus.COMPLETED -> SweepRun(
                sweep, true,
                "Already swept this ${watch.schedule.everyMinutes} minute slot (${sweep.slot}): nothing to do.",
            )
            // A sweep closes itself; the actions it could not do are planned again by the next slot.
            phasesDone -> SweepRun(
                sweep, true,
                "Sweep ${sweep.slot} already ran (${sweep.status.name.lowercase()}): nothing to do.",
            )
            sweep.status == SweepStatus.RUNNING && !dead -> SweepRun(
                sweep, true,
                "Sweep ${sweep.slot} is already running: nothing to do.",
            )
            else -> execute(watch, sweep.copy(status = SweepStatus.RUNNING, error = null))
        }
    }

    private fun execute(initialWatch: Watch, initial: Sweep): SweepRun {
        var watch = initialWatch
        var sweep = initial
        val scope = JudgeScope(sweep.id, watch.namespaceId, watch.owner, watch.id)
        try {
            for (phase in SweepPhase.entries) {
                if (sweep.phase(phase).status == PhaseStatus.DONE) continue
                sweep = sweeps.save(sweep.withPhase(phase, PhaseStatus.RUNNING))
                val note = when (phase) {
                    SweepPhase.RECONCILE -> reconcile(watch, sweep)
                    SweepPhase.GATHER -> gather(watch, sweep).also { (w, s, _) -> watch = w; sweep = s }.third
                    SweepPhase.GATE -> gate(watch, sweep, scope).also { sweep = it.first }.second
                    SweepPhase.DEDUPE -> dedupe(watch, sweep, scope).also { sweep = it.first }.second
                    SweepPhase.RANK -> rank(watch, sweep)
                    SweepPhase.TRIAGE -> triage(watch, sweep, scope).also { sweep = it.first }.second
                    SweepPhase.PLAN -> plan(watch, sweep).also { sweep = it.first }.second
                    SweepPhase.ACT -> act(watch, sweep).also { sweep = it.first }.second
                    SweepPhase.NOTIFY -> notifyDetected(watch, sweep)
                }
                sweep = sweeps.save(sweep.withPhase(phase, PhaseStatus.DONE, note).copy(cost = costOf(sweep.id)))
            }
        } catch (e: Exception) {
            logger.error(e) { "[Sweep] ${sweep.id} failed" }
            val failedPhase = sweep.phases.firstOrNull { it.status == PhaseStatus.RUNNING }?.phase
            sweep = sweeps.save(
                (failedPhase?.let { sweep.withPhase(it, PhaseStatus.FAILED, e.message?.take(300)) } ?: sweep)
                    .copy(status = SweepStatus.FAILED, error = e.message?.take(500), updatedAt = clock.instant()),
            )
            return SweepRun(sweep, false, "Sweep failed: ${sweep.error}.")
        } finally {
            policies.release(sweep.id)
        }

        updateOwnedFields(watch.id) { it.copy(lastSweepAt = clock.instant()) }
        val undone = sweep.actions.filterNot { it.settled }
        sweep = finish(
            watch, sweep,
            if (undone.isEmpty()) SweepStatus.COMPLETED else SweepStatus.STALLED,
            undone.takeIf { it.isNotEmpty() }?.joinToString("; ") { "${it.kind.name.lowercase()}:${it.incidentId}: ${it.error}" },
        )
        return SweepRun(sweep, false, "Sweep ${sweep.slot} ${sweep.status.name.lowercase()}: ${sweep.summary}.")
    }

    // ---------------------------------------------------------------------------------------
    // Phases
    // ---------------------------------------------------------------------------------------

    /**
     * Factory workflows → PR / failure, IN_REVIEW log incidents quiet for a day → RESOLVED. (A ticket is not
     * resolved by silence: its `lastSeen` is the ticket's own update date. The pull request of a ticket moves
     * the ticket in PLAN / ACT of the same sweep, planned from the item's state.)
     */
    private fun reconcile(watch: Watch, sweep: Sweep): String {
        val now = clock.instant()
        var prs = 0
        var failed = 0
        var resolved = 0
        incidents.findByWatch(
            watch.id,
            setOf(IncidentStatus.FIXING, IncidentStatus.IN_REVIEW, IncidentStatus.TICKETED, IncidentStatus.DETECTED, IncidentStatus.FAILED),
        ).forEach { incident ->
            val ticketKey = incident.jiraKey ?: incident.externalKey
            // Check Factory for FIXING / TICKETED / DETECTED, and also for FAILED so that a run manually relaunched in Factory
            // for the same ticket is automatically adopted instead of leaving the item stuck on the old failed run.
            // A Slack feedback message without its ticket yet has no Factory run of its own: its `<channel>/<ts>` key is not a ticket.
            val feedbackWithoutTicket = incident.sourceKind == SourceKind.SLACK_CHANNEL && incident.jiraKey == null
            if (!feedbackWithoutTicket && incident.status in setOf(IncidentStatus.FIXING, IncidentStatus.TICKETED, IncidentStatus.DETECTED, IncidentStatus.FAILED) && (incident.workflowId != null || ticketKey != null)) {
                val initialState = if (incident.status == IncidentStatus.FAILED) {
                    null
                } else {
                    incident.workflowId?.let { wfId ->
                        runCatching { factory.get(watch.factoryNamespaceId, wfId, watch.owner) }
                            .onFailure { logger.warn { "[Sweep] Factory unreachable for $wfId: ${it.message}" } }
                            .getOrNull()
                    }
                }
                // Adopt a newer workflow for this ticket when:
                // - the item is FAILED (only adopt a DIFFERENT workflow that is not itself failed/cancelled), or
                // - the tracked workflow is missing / stuck in ready or pending.
                val latestMatch = if (
                    ticketKey != null &&
                    (incident.status == IncidentStatus.FAILED || initialState == null || !initialState.exists || initialState.status in setOf("ready", "pending"))
                ) {
                    runCatching { factory.findLatestForTicket(watch.factoryNamespaceId, ticketKey, incident.workflowId, watch.owner) }
                        .getOrNull()
                        ?.takeUnless { match ->
                            incident.status == IncidentStatus.FAILED &&
                                (match.workflowId == incident.workflowId ||
                                    (match.pullRequestUrl == null && match.status?.lowercase() in DEAD_WORKFLOW_STATUSES))
                        }
                } else {
                    null
                }
                val effectiveWorkflowId = latestMatch?.workflowId ?: incident.workflowId ?: return@forEach
                val state = if (latestMatch != null) {
                    io.whozoss.durable.factory.WorkflowState(
                        exists = true,
                        status = latestMatch.status,
                        pullRequestUrl = latestMatch.pullRequestUrl,
                        pullRequestNumber = latestMatch.pullRequestNumber,
                        failureReason = latestMatch.failureReason,
                    )
                } else {
                    initialState ?: return@forEach
                }
                if (!state.exists) return@forEach
                val baseIncident = if (effectiveWorkflowId != incident.workflowId) {
                    incident.copy(workflowId = effectiveWorkflowId)
                } else {
                    incident
                }
                when {
                    state.pullRequestUrl != null -> {
                        incidents.save(
                            baseIncident.copy(pullRequestUrl = state.pullRequestUrl, pullRequestNumber = state.pullRequestNumber)
                                .withStatus(IncidentStatus.IN_REVIEW, now, "PR ${state.pullRequestUrl}"),
                        )
                        notifier.send(watch.actions.slackChannel, SlackMessages.pullRequest(watch, baseIncident, state), watch.namespaceId, watch.owner)
                        prs++
                    }
                    state.status?.lowercase() in DEAD_WORKFLOW_STATUSES -> {
                        val note = listOfNotNull("workflow ${state.status}", state.failureReason).joinToString(": ")
                        val failedItem = incidents.save(
                            baseIncident.copy(
                                attributes = state.failureReason?.let { baseIncident.attributes + ("workflowFailureReason" to it) } ?: baseIncident.attributes,
                            ).withStatus(IncidentStatus.FAILED, now, note),
                        )
                        notifier.send(
                            watch.actions.slackChannel,
                            SlackMessages.workflowFailed(watch, failedItem, state.status, state.failureReason),
                            watch.namespaceId,
                            watch.owner,
                        )
                        sequencing?.onWorkflowFailed(watch, failedItem, state.failureReason)
                        failed++
                    }
                    baseIncident.status != IncidentStatus.FIXING && state.status?.lowercase() in setOf("running", "waiting_human", "waiting", "ready", "pending") -> {
                        incidents.save(baseIncident.withStatus(IncidentStatus.FIXING, now, "workflow $effectiveWorkflowId"))
                    }
                    effectiveWorkflowId != incident.workflowId -> {
                        incidents.save(baseIncident.copy(updatedAt = now))
                    }
                }
            } else if (incident.status == IncidentStatus.IN_REVIEW &&
                incident.sourceKind.profile == TriageProfile.LOG &&
                Duration.between(incident.lastSeen, now) > RESOLVE_AFTER_QUIET
            ) {
                incidents.save(incident.withStatus(IncidentStatus.RESOLVED, now, "no occurrence for ${RESOLVE_AFTER_QUIET.toHours()}h"))
                resolved++
            }
        }
        val corrections = feedbackReread?.reconcile(watch)
        return "$prs PR, $failed failed workflow, $resolved resolved" + corrections?.let { ", $it" }.orEmpty()
    }

    private fun gather(watch: Watch, sweep: Sweep): Triple<Watch, Sweep, String> {
        val sources = watch.sources.filter { it.enabled }
        // A GATHER checkpoint of THIS sweep is the read it already made, whatever stopped it afterwards (the cursors moved or not, the phase marked done or not): it is
        // replayed as it is, the sources are not read again. What a resumed sweep treats is exactly what the first attempt gathered, never a wider or a newer read.
        checkpoints.find(sweep.id, SweepPhase.GATHER.name)?.let { saved ->
            return applyGathered(watch, sweep, mapper.readValue<GatherResult>(saved), sources.size, replayed = true)
        }
        val to = sweep.windowTo ?: clock.instant()
        var from = to
        var events = 0
        var truncated = 0
        val candidates = linkedMapOf<String, Candidate>()
        val cursors = mutableMapOf<String, String?>()
        require(sources.isNotEmpty()) { "Watch ${watch.name} has no enabled source" }
        // Known open items, read only when a source hands over its whole content (a snapshot).
        val openItems by lazy { incidents.findByWatch(watch.id, IncidentStatus.entries.filter { it.open }.toSet()) }
        val goneFingerprints = linkedSetOf<String>()
        val warnings = linkedSetOf<String>()

        for (source in sources) {
            val page = adapters.require(source.kind).gather(watch, source, to)
            warnings += page.warnings
            page.windowFrom?.let { if (it < from) from = it }
            events += page.candidates.sumOf { it.count }.toInt()
            if (page.truncated) truncated++
            cursors[source.id] = page.nextCursor
            goneFingerprints += page.gone
            if (page.snapshot) {
                // A complete read: the known open items of this source it no longer lists have left it.
                val listed = page.candidates.map { it.fingerprint }.toSet()
                openItems.filter { it.sourceId == source.id && it.sourceKind == source.kind && it.fingerprint !in listed }
                    .forEach { goneFingerprints += it.fingerprint }
            }
            for (candidate in page.candidates) {
                val current = candidates[candidate.fingerprint]
                candidates[candidate.fingerprint] = if (current == null) {
                    candidate
                } else {
                    current.copy(
                        count = current.count + candidate.count,
                        firstSeen = minOf(current.firstSeen, candidate.firstSeen),
                        lastSeen = maxOf(current.lastSeen, candidate.lastSeen),
                        // Keep the most recent samples.
                        evidence = (current.evidence + candidate.evidence).sortedByDescending { it.timestamp }.take(sweepProps.samplesPerIncident),
                    )
                }
            }
        }

        // Listed by another source of the watch: not gone.
        // The checkpoint holds the cursors too, and is saved BEFORE they move: a sweep that stops anywhere after this line replays it (see above).
        val result = GatherResult(
            events, truncated, from, to, candidates.values.toList(), (goneFingerprints - candidates.keys).toList(),
            sourceCursors = cursors.filterValues { it != null }, warnings = warnings.toList(),
        )
        checkpoints.save(sweep.id, SweepPhase.GATHER.name, mapper.writeValueAsString(result))
        return applyGathered(watch, sweep, result, sources.size, replayed = false)
    }

    /**
     * What follows a gathered [result], fresh or replayed from its checkpoint: the cursors it carries move (idempotent: the same value again changes nothing), the
     * sweep takes its window and counts, and the note says what was read, with the warnings of the sources. A checkpoint saved before it carried cursors moves none.
     */
    private fun applyGathered(watch: Watch, sweep: Sweep, result: GatherResult, sourceCount: Int, replayed: Boolean): Triple<Watch, Sweep, String> {
        // The candidates are checkpointed: the cursors can move now, a resumed sweep never re-reads the window.
        val updatedWatch = updateOwnedFields(watch.id) { fresh ->
            fresh.copy(sources = fresh.sources.map { source -> result.sourceCursors[source.id]?.let { source.copy(cursor = it) } ?: source })
        } ?: watch
        val updatedSweep = sweep.copy(
            windowFrom = result.windowFrom,
            windowTo = result.windowTo,
            counts = sweep.counts.copy(events = result.events, groups = result.candidates.size, truncatedSources = result.truncatedSources),
        )
        val note = "${result.events} events → ${result.candidates.size} groups from $sourceCount source(s)" +
            (if (replayed) " (replayed from the read this sweep already made)" else "") +
            (if (result.truncatedSources > 0) " (${result.truncatedSources} truncated at ${sweepProps.maxEventsPerSource})" else "") +
            (if (result.warnings.isEmpty()) "" else " — warning: ${result.warnings.joinToString("; ")}")
        if (result.warnings.isNotEmpty()) logger.warn { "[Sweep] ${sweep.id}: ${result.warnings.joinToString("; ")}" }
        return Triple(updatedWatch, updatedSweep, note)
    }

    /**
     * The only way the sweep writes a watch. A sweep owns two fields of it, the cursors of its sources and `lastSweepAt`;
     * everything else (status, scheduledPromptId, schedule, edits...) belongs to whoever changed it meanwhile. A sweep can
     * last long (Jira, Factory) and a Start / Stop / edit may land during it: saving the watch read at the start would
     * silently revert them. So the watch is read again right before the write and only [change] is applied to it.
     * Returns the stored watch, or null when it was deleted in the meantime (nothing is written then).
     */
    private fun updateOwnedFields(watchId: String, change: (Watch) -> Watch): Watch? =
        watches.findById(watchId)?.let { watches.save(change(it)) }

    private fun gate(watch: Watch, sweep: Sweep, scope: JudgeScope): Pair<Sweep, String> {
        val gathered = load<GatherResult>(sweep, SweepPhase.GATHER)
        val judged = policies.forWatch(watch).gate(gathered.candidates, watch, scope)
        save(sweep, SweepPhase.GATE, judged)
        val critical = judged.count { it.critical }
        return sweep.copy(counts = sweep.counts.copy(gated = judged.size, critical = critical)) to
            "rules kept ${judged.size}/${gathered.candidates.size}, $critical critical"
    }

    private fun dedupe(watch: Watch, sweep: Sweep, scope: JudgeScope): Pair<Sweep, String> {
        val outcome = policies.forWatch(watch).dedupe(loadList(sweep, SweepPhase.GATE), watch, scope)
        save(sweep, SweepPhase.DEDUPE, outcome.candidates)
        return sweep.copy(counts = sweep.counts.copy(duplicates = outcome.duplicates)) to
            "${outcome.candidates.count { it.isNew }} new, ${outcome.candidates.count { !it.isNew }} known (${outcome.duplicates} near-duplicates)"
    }

    private fun rank(watch: Watch, sweep: Sweep): String {
        val ranked = Ranker.rank(loadList(sweep, SweepPhase.DEDUPE), watch.rules)
        save(sweep, SweepPhase.RANK, ranked)
        return ranked.firstOrNull()?.let {
            if (it.sourceKind.profile == TriageProfile.LOG) {
                "top: ${it.service ?: "?"} ${it.errorType ?: it.pattern.take(40)} (%.2f)".format(it.impact)
            } else {
                "top: ${it.title.take(60)} (%.2f)".format(it.impact)
            }
        } ?: "no group"
    }

    private fun triage(watch: Watch, sweep: Sweep, scope: JudgeScope): Pair<Sweep, String> {
        val now = clock.instant()
        val policy = policies.forWatch(watch)
        val ranked = loadList(sweep, SweepPhase.RANK)
        val touched = mutableListOf<String>()
        var created = 0
        for (candidate in ranked) {
            // A baseline may have been partially persisted before TRIAGE was interrupted; DEDUPE's checkpoint predates those writes.
            val existing = candidate.incidentId?.let { incidents.findById(it) }
                ?: if (candidate.baseline && candidate.sourceKind == SourceKind.FACTORY_RUNS) {
                    incidents.findByFingerprint(watch.id, candidate.fingerprint)
                } else null
            val outcome = policy.triage(candidate, existing, scope, now)
            val item = upsertIncident(watch, candidate, existing, outcome, now)
            incidents.linkToSweep(item.id, sweep.id)
            touched += item.id
            if (existing == null) created++
        }
        // Open items the source no longer lists (a ticket reassigned or closed): the policy decides what to do.
        var left = 0
        for (fingerprint in load<GatherResult>(sweep, SweepPhase.GATHER).gone) {
            val item = incidents.findByFingerprint(watch.id, fingerprint)?.takeIf { it.status.open } ?: continue
            policy.gone(item, watch, now)?.let {
                incidents.save(it)
                left++
            }
        }
        return sweep.copy(incidentIds = touched, counts = sweep.counts.copy(newIncidents = created)) to
            "$created new incident(s), ${touched.size - created} updated" + if (left > 0) ", $left left the source" else ""
    }

    private fun upsertIncident(
        watch: Watch,
        group: Candidate,
        existing: WorkItem?,
        outcome: TriageOutcome,
        now: Instant,
    ): WorkItem {
        val category = outcome.category
        val verdicts = outcome.verdicts
        val link = linkOf(watch, group)
        // A ticket read from its source (Jira) already IS the item's ticket: nothing is ever created for it.
        val sourceTicket = group.externalKey.takeIf { group.sourceKind.profile == TriageProfile.TICKET }
        if (existing == null) {
            // The policy may decide the status of a new item (BASELINE, NEEDS_INFO, MUTED); else the engine does.
            val initialStatus = outcome.status
                ?: statusFor(category).let { if (sourceTicket != null && it == IncidentStatus.DETECTED) IncidentStatus.TICKETED else it }
            return incidents.save(
                WorkItem(
                    id = UUID.randomUUID().toString(),
                    watchId = watch.id,
                    fingerprint = group.fingerprint,
                    sourceKind = group.sourceKind,
                    sourceId = group.sourceId,
                    title = group.title,
                    externalKey = group.externalKey,
                    service = group.service,
                    errorType = group.errorType,
                    pattern = group.pattern,
                    attributes = group.attributes + outcome.attributes,
                    category = category,
                    criticality = group.criticality,
                    critical = group.critical,
                    impact = group.impact,
                    status = initialStatus,
                    occurrences = group.count,
                    lastWindowOccurrences = group.count,
                    firstSeen = group.firstSeen,
                    lastSeen = group.lastSeen,
                    samples = group.evidence,
                    verdicts = verdicts,
                    history = listOf(StatusChange(initialStatus, now, outcome.note ?: "detected")),
                    jiraKey = sourceTicket,
                    datadogUrl = link,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        var updated = existing.copy(
            title = existing.title ?: group.title,
            externalKey = existing.externalKey ?: group.externalKey,
            // Logs: what the first sighting said. Other kinds: what the source says now (a ticket's status moves).
            attributes = if (group.sourceKind.profile == TriageProfile.LOG) {
                existing.attributes.ifEmpty { group.attributes }
            } else {
                existing.attributes + group.attributes + outcome.attributes
            },
            jiraKey = existing.jiraKey ?: sourceTicket,
            occurrences = if (group.sourceKind.profile == TriageProfile.LOG) existing.occurrences + group.count else group.count,
            lastWindowOccurrences = group.count,
            lastSeen = maxOf(existing.lastSeen, group.lastSeen),
            samples = (group.evidence + existing.samples).distinctBy { it.logId ?: it.message }.take(sweepProps.samplesPerIncident),
            verdicts = existing.verdicts + verdicts,
            criticality = existing.criticality ?: group.criticality,
            critical = existing.critical || group.critical,
            impact = group.impact,
            category = if (existing.category == IncidentCategory.UNKNOWN) category else existing.category,
            datadogUrl = link ?: existing.datadogUrl,
            updatedAt = now,
        )
        if (group.reopened) {
            // Regression after a fix: back to DETECTED, a new ticket / workflow is planned.
            updated = updated.copy(reopenCount = existing.reopenCount + 1, jiraKey = null, workflowId = null, appliedTransitions = emptyList())
                .withStatus(IncidentStatus.DETECTED, now, REOPENED_NOTE)
        } else if (outcome.status != null) {
            // The policy has a say on the item's life (readiness: NEEDS_INFO, back to TICKETED once completed, MUTED).
            updated = updated.withStatus(outcome.status, now, outcome.note)
        } else if (existing.category == IncidentCategory.UNKNOWN && category != IncidentCategory.UNKNOWN &&
            existing.status == IncidentStatus.DETECTED
        ) {
            // A ticket of a source is TICKETED, like a new one (it already has its ticket): a reopened baseline one included.
            val target = statusFor(category).let { if (sourceTicket != null && it == IncidentStatus.DETECTED) IncidentStatus.TICKETED else it }
            updated = updated.withStatus(target, now, "triaged $category")
        }
        return incidents.save(updated)
    }

    /** Deep link of a candidate through the adapter of its source kind (null when the kind has none). */
    private fun linkOf(watch: Watch, candidate: Candidate): String? {
        val adapter = adapters.find(candidate.sourceKind) ?: return null
        val source = watch.sources.firstOrNull { it.id == candidate.sourceId }
            ?: WatchSource(
                id = candidate.sourceId, kind = candidate.sourceKind, title = candidate.title, query = candidate.sourceQuery.orEmpty(),
            )
        return adapter.link(source, candidate)
    }

    private fun statusFor(category: IncidentCategory): IncidentStatus = when (category) {
        IncidentCategory.INFRA, IncidentCategory.THIRD_PARTY -> IncidentStatus.NOT_CODE
        IncidentCategory.NOISE -> IncidentStatus.MUTED
        else -> IncidentStatus.DETECTED
    }

    private fun plan(watch: Watch, sweep: Sweep): Pair<Sweep, String> {
        // The supervisor decides first, in code: what it stores is read back by the planner (RunSequencing.gate).
        val found = incidents.findByWatch(watch.id)
        val all = sequencing?.let { runCatching { it.supervise(watch, found) }.onFailure { e -> logger.warn { "[Sweep] sequencing skipped: ${e.message}" } }.getOrNull() } ?: found
        val touched = sweep.incidentIds.toSet()
        val criticalThisSweep = all.count {
            it.id in touched && it.critical && (it.createdAt >= sweep.createdAt || (it.reopenCount > 0 || completedIn(it, sweep)) && it.updatedAt >= sweep.createdAt)
        }
        val startOfDay = clock.instant().atZone(ZoneOffset.UTC).toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant()
        val workflowsToday = all.count { incident ->
            incident.history.any { it.status == IncidentStatus.FIXING && it.at >= startOfDay }
        }
        val plan = ActionPlanner.plan(all, watch.actions, criticalThisSweep, workflowsToday)
        val summary = "${sweep.counts.events} events, ${sweep.counts.groups} groups, ${sweep.counts.critical} critical, " +
            "${sweep.counts.newIncidents} new, ${plan.actions.size} action(s)"
        val notes = (listOf("${plan.actions.size} action(s)") + plan.notes).joinToString("; ")
        return sweep.copy(actions = plan.actions, summary = summary) to notes
    }

    /**
     * Performs the planned actions in code, in plan order (a ticket before its workflow). A failed action keeps its
     * error and stays unsettled: the sweep ends STALLED and the next one plans it again from the incident's state.
     */
    private fun act(watch: Watch, sweep: Sweep): Pair<Sweep, String> {
        // What the architect analyses may still START in this sweep: one budget for the whole ACT, built only if an analysis is planned.
        val diagnosisBudget by lazy { diagnosis?.budget(watch) }
        val routingBudget by lazy { feedbackRouting?.budget(watch) }
        val done = sweep.actions.map { action ->
            when {
                action.settled -> action
                action.kind == ActionKind.ROUTE_FEEDBACK -> route(watch, action) { routingBudget }
                else -> perform(watch, action) { diagnosisBudget }
            }
        }
        val failed = done.filter { !it.settled }
        val note = "${done.count { it.doneRef != null }} done, ${failed.size} failed" +
            failed.firstOrNull()?.error?.let { " (first: ${it.take(120)})" }.orEmpty()
        return sweep.copy(actions = done) to note
    }

    /**
     * A triaged Slack feedback message, handed over and answered by [FeedbackRoutingService] (the one action a SLACK_CHANNEL item may carry,
     * checked on the watch as it is now). Waiting is settled: the routing goes on at the next sweep.
     */
    private fun route(watch: Watch, action: RequiredAction, budget: () -> DiagnosisBudget?): RequiredAction {
        val incident = incidents.findById(action.incidentId) ?: return action.copy(skippedReason = "incident deleted")
        if (incident.sourceKind != SourceKind.SLACK_CHANNEL) return action.copy(skippedReason = "${action.kind} is only for Slack feedback")
        if (watch.actions.feedbackRouting.mode == FeedbackRoutingMode.OFF) return action.copy(skippedReason = "feedback routing is off for this watch")
        val service = feedbackRouting ?: return action.copy(error = "feedback routing is not available in this service")
        val allowed = budget() ?: return action.copy(error = "feedback routing is not available in this service")
        return when (val step = runCatching { service.advance(watch, incident, allowed) }.getOrElse { DiagnosisStep.Failed("feedback routing: ${it.message}") }) {
            is DiagnosisStep.Done -> action.copy(doneRef = step.ref, error = null)
            is DiagnosisStep.Waiting -> action.copy(doneRef = "waiting: ${step.ref}", error = null)
            is DiagnosisStep.Failed -> action.copy(error = step.error)
        }
    }

    private fun perform(watch: Watch, action: RequiredAction, diagnosisBudget: () -> DiagnosisBudget? = { null }): RequiredAction {
        val incident = incidents.findById(action.incidentId) ?: return action.copy(skippedReason = "incident deleted")
        val now = clock.instant()
        // The failure analysis is the one thing an alert-only kind may do, and ONLY for a Factory execution of a watch that explicitly asked for it
        // (checked on the watch as it is now, not on what a stored plan says). Everything else of an alert-only kind stays refused below.
        if (action.kind == ActionKind.DIAGNOSE_FAILURE) {
            if (incident.sourceKind != SourceKind.FACTORY_RUNS) {
                return action.copy(skippedReason = "${action.kind} is not supported for ${incident.sourceKind}: alert only")
            }
            if (watch.actions.failureAnalysis.response == FailureResponse.ALERT_ONLY) {
                return action.copy(skippedReason = "the failure analysis is not enabled on this watch: the plain alert is sent instead")
            }
            val service = diagnosis ?: return action.copy(error = "the failure analysis is not available in this service")
            val budget = diagnosisBudget() ?: return action.copy(error = "the failure analysis is not available in this service")
            return when (val step = runCatching { service.advance(watch, incident, budget) }.getOrElse { DiagnosisStep.Failed("failure analysis: ${it.message}") }) {
                is DiagnosisStep.Done -> action.copy(doneRef = step.ref, error = null)
                // Nothing is wrong: the analysis goes on at the next sweep (settled here so the sweep is not reported STALLED for it).
                is DiagnosisStep.Waiting -> action.copy(doneRef = "waiting: ${step.ref}", error = null)
                is DiagnosisStep.Failed -> action.copy(error = step.error)
            }
        }
        // The Jira / Factory actions of an item of a kind that is alert-only (GitHub Actions): never, whatever a stored plan says.
        if (incident.sourceKind.alertOnly && action.kind != ActionKind.NOTIFY) {
            return action.copy(skippedReason = "${action.kind} is not supported for ${incident.sourceKind}: alert only")
        }
        // A GitHub issue never gets a Jira ticket, comment or transition, whatever a stored plan says.
        if (incident.sourceKind.profile == TriageProfile.ISSUE &&
            action.kind in setOf(ActionKind.CREATE_TICKET, ActionKind.COMMENT_TICKET, ActionKind.TRANSITION_TICKET)
        ) {
            return action.copy(skippedReason = "${action.kind} is not supported for ${incident.sourceKind}: nothing is written to Jira for a GitHub issue")
        }
        return when (action.kind) {
            ActionKind.CREATE_TICKET -> {
                if (incident.jiraKey != null) return action.copy(doneRef = incident.jiraKey, error = null)
                val outcome = runCatching { tickets.ensureTicket(watch, incident) }
                    .getOrElse { TicketOutcome(null, "Jira: ${it.message}") }
                outcome.key?.let { key ->
                    incidents.save(withTicket(incident, key, now))
                    action.copy(doneRef = key, error = null)
                } ?: action.copy(error = outcome.error)
            }
            ActionKind.START_WORKFLOW -> {
                if (incident.workflowId != null) return action.copy(doneRef = incident.workflowId, error = null)
                val ticket = incident.jiraKey
                    ?: incident.externalKey?.takeIf { incident.sourceKind == SourceKind.GITHUB_ISSUES }?.let(EvidenceBrief::factoryTicketKey)
                    ?: return action.copy(error = "no ticket key yet")
                val started = factory.start(
                    watch.factoryNamespaceId, watch.actions.workflowType, EvidenceBrief.title(incident), ticket, idempotencyKey(incident), watch.owner,
                )
                started.workflowId?.let { id ->
                    incidents.save(withWorkflow(incident, id, now))
                    action.copy(doneRef = id, error = null)
                } ?: action.copy(error = started.error)
            }
            // Moves the ticket; the workflow does not wait for it (see ActionPlanner): a transition Jira refuses
            // stalls the sweep with its reason and is planned again, the run goes on.
            ActionKind.TRANSITION_TICKET -> {
                val target = action.target?.takeIf { it.isNotBlank() } ?: return action.copy(skippedReason = "no transition target")
                val done = ActionPlanner.transitionKey(target)
                if (done in incident.appliedTransitions) return action.copy(doneRef = "already done: $target", error = null)
                val outcome = runCatching { tickets.transition(watch, incident, target) }
                    .getOrElse { TransitionOutcome(null, "Jira: ${it.message}") }
                outcome.ref?.let { ref ->
                    incidents.save(
                        incident.copy(
                            appliedTransitions = incident.appliedTransitions + done,
                            // The status the source will report from now on (the next gather refreshes it anyway).
                            attributes = if (incident.sourceKind == SourceKind.JIRA && outcome.status != null) {
                                incident.attributes + ("status" to outcome.status)
                            } else {
                                incident.attributes
                            },
                            updatedAt = now,
                        ),
                    )
                    action.copy(doneRef = ref, error = null)
                } ?: action.copy(error = outcome.error)
            }
            // Asks the author of an incomplete ticket for what it lacks, once per content hash (remembered on the item,
            // so a comment Jira refused is planned again from state, a comment posted never is).
            ActionKind.COMMENT_TICKET -> {
                val hash = Readiness.hashOf(incident)
                if (incident.attributes[Readiness.COMMENTED_HASH] == hash) return action.copy(doneRef = "already commented", error = null)
                if (incident.status != IncidentStatus.NEEDS_INFO) return action.copy(skippedReason = "no longer waiting for information")
                val outcome = runCatching { tickets.comment(watch, incident, Readiness.comment(watch, incident)) }
                    .getOrElse { CommentOutcome(null, "Jira: ${it.message}") }
                outcome.ref?.let { ref ->
                    incidents.save(incident.copy(attributes = incident.attributes + (Readiness.COMMENTED_HASH to hash), updatedAt = now))
                    action.copy(doneRef = ref, error = null)
                } ?: action.copy(error = outcome.error)
            }
            // The Slack message of the readiness verdict (incomplete ticket, ticket that is not a bug), once per content hash.
            ActionKind.NOTIFY -> {
                // A CI run: the message of its event, once per event (`runNotified`), whatever restarts happen.
                if (incident.sourceKind.profile == TriageProfile.RUN) return notifyRun(watch, incident, action, now)
                val hash = Readiness.hashOf(incident)
                if (incident.attributes[Readiness.NOTIFIED_HASH] == hash) return action.copy(doneRef = "already notified", error = null)
                val text = when {
                    incident.status == IncidentStatus.NEEDS_INFO ->
                        SlackMessages.needsInfo(watch, incident, Readiness.missingDescriptions(watch, incident))
                    incident.status == IncidentStatus.MUTED && incident.attributes[Readiness.VERDICT] == ReadinessVerdict.NOT_A_BUG.name ->
                        SlackMessages.notABug(watch, incident, incident.attributes[Readiness.REASON] as? String)
                    // A GitHub issue that is ready (or simply new, when readiness is off): there is no Factory run to start for it,
                    // so the message IS the outcome. Sent again until Slack accepted it (at-least-once, see Readiness.NOTIFIED_HASH).
                    incident.sourceKind.profile == TriageProfile.ISSUE && incident.status == IncidentStatus.DETECTED && incident.critical ->
                        SlackMessages.issueReady(watch, incident)
                    else -> return action.copy(skippedReason = "nothing to tell about this item anymore")
                }
                if (notifier.send(watch.actions.slackChannel, text, watch.namespaceId, watch.owner)) {
                    incidents.save(incident.copy(attributes = incident.attributes + (Readiness.NOTIFIED_HASH to hash), updatedAt = now))
                    action.copy(doneRef = "slack", error = null)
                } else {
                    action.copy(error = "Slack refused the message")
                }
            }
            // Declared for the next steps of the generalisation; the planner never plans it yet.
            ActionKind.REQUEST_RETRY ->
                action.copy(skippedReason = "${action.kind} is not supported yet")
            // Handled before the guards above (it is the one action an alert-only Factory kind may carry): never reached.
            ActionKind.DIAGNOSE_FAILURE, ActionKind.ROUTE_FEEDBACK ->
                action.copy(skippedReason = "${action.kind} is handled before this point")
        }
    }

    /**
     * A CI run that reached an event worth telling. Sent, THEN remembered: a message Slack refuses is planned again, one Slack accepted is not.
     * That is at-least-once, not exactly-once: if the service dies between Slack's answer and the save of `runNotified`, the message goes
     * out a second time at the next sweep. There is no cooldown: one message per (run, attempt, conclusion), as long as this save succeeds.
     */
    private fun notifyRun(watch: Watch, run: WorkItem, action: RequiredAction, now: Instant): RequiredAction {
        val event = RunState.eventOf(run.attributes)
        if (event.isEmpty()) return action.copy(skippedReason = "nothing to tell about this run anymore")
        if (RunState.notifiedOf(run.attributes) == event) return action.copy(doneRef = "already notified", error = null)
        return if (notifier.send(watch.actions.slackChannel, if (run.sourceKind == SourceKind.FACTORY_RUNS) SlackMessages.factoryEvent(watch, run) else SlackMessages.runEvent(watch, run), watch.namespaceId, watch.owner)) {
            incidents.save(run.copy(attributes = run.attributes + (RunState.NOTIFIED to event), updatedAt = now))
            action.copy(doneRef = "slack", error = null)
        } else {
            action.copy(error = "Slack refused the message")
        }
    }

    /** A ticket that was waiting for information and was completed: it counts as new for the storm threshold. */
    private fun completedIn(item: WorkItem, sweep: Sweep) =
        item.history.any {
            (it.note == TicketTriagePolicy.COMPLETED_NOTE || it.note == TicketTriagePolicy.TRIAGED_NOTE || it.note == TicketTriagePolicy.LEFT_BASELINE_NOTE) &&
                it.at >= sweep.createdAt
        }

    private fun withTicket(incident: WorkItem, jiraKey: String, now: Instant): WorkItem =
        incident.copy(jiraKey = jiraKey).let {
            if (it.status == IncidentStatus.DETECTED) it.withStatus(IncidentStatus.TICKETED, now, jiraKey) else it
        }

    private fun withWorkflow(incident: WorkItem, workflowId: String, now: Instant): WorkItem =
        incident.copy(workflowId = workflowId).withStatus(IncidentStatus.FIXING, now, "workflow $workflowId")

    /**
     * Factory's `Idempotency-Key` is `[A-Za-z0-9][A-Za-z0-9._:@-]{0,127}`: the fingerprint of a GitHub issue (`github-issue:owner/repo#12`)
     * is mapped to it (`/` becomes `@`, `#` becomes `:`, neither can be in a repository name, so two issues never share a key).
     * The other kinds keep the key they always had.
     */
    private fun idempotencyKey(incident: WorkItem): String {
        val key = "durable-${incident.fingerprint}-${incident.reopenCount}"
        return if (incident.sourceKind == SourceKind.GITHUB_ISSUES) {
            key.replace('/', '@').replace('#', ':').replace(Regex("[^A-Za-z0-9._:@-]"), "_").take(128)
        } else {
            key
        }
    }

    private fun notifyDetected(watch: Watch, sweep: Sweep): String {
        val fresh = sweep.incidentIds.mapNotNull { incidents.findById(it) }.filter { incident ->
            incident.critical && incident.status.open && incident.updatedAt >= sweep.createdAt &&
                // A GitHub issue is announced by its own NOTIFY action (retried until Slack accepts it), never by this one-shot message.
                incident.sourceKind.profile != TriageProfile.ISSUE &&
                (incident.createdAt >= sweep.createdAt || incident.history.lastOrNull()?.note == REOPENED_NOTE || completedIn(incident, sweep))
        }
        if (fresh.isEmpty()) return "nothing new to report"
        val sent = notifier.send(watch.actions.slackChannel, SlackMessages.detected(watch, sweep, fresh), watch.namespaceId, watch.owner)
        return "${fresh.size} critical incident(s) reported${if (sent) "" else " (Slack failed)"}"
    }

    // ---------------------------------------------------------------------------------------
    // Reports from the outside (cockpit, Factory) and closing
    // ---------------------------------------------------------------------------------------

    /**
     * Reopen from the cockpit: the item goes back to DETECTED and the next sweep plans it again.
     *
     * A FAILED item that still carries its dead [WorkItem.workflowId] gets a NEW ATTEMPT, as a regression does in
     * [upsertIncident]: the dead workflow id is dropped (the planner and START_WORKFLOW both refuse an item that has one),
     * [WorkItem.reopenCount] is incremented (it is part of [idempotencyKey]: with the same key Factory would replay the
     * failed run instead of creating another) and [WorkItem.appliedTransitions] is emptied (the new cycle moves the ticket
     * again). [WorkItem.jiraKey] is kept: for a source ticket it IS the ticket, not something created for the occurrence.
     * The dead workflow id stays in the history (the `workflow <id>` note of its FIXING entry, and the note written here).
     *
     * The same repair applies to an item reopened by an earlier version, which only moved the status: it is DETECTED and still
     * carries the id of a dead workflow, so the planner can never start it again. Its workflow is read in Factory (the client
     * the sweep already uses, synchronous) and the item is only re-armed when Factory itself says that run is over
     * (`failed` / `cancelled`, see [DEAD_WORKFLOW_STATUSES]) and no pull request was opened for it. A run that is active, completed,
     * unknown to Factory, or that Factory cannot be asked about, resets nothing: the id is kept, the status only changes.
     *
     * Every other reopen keeps its former meaning (status only): an item that has no workflow, or whose run is still active
     * (FIXING / IN_REVIEW), keeps its workflow id and so never gets a second run. A second reopen of an item already re-armed
     * has no workflow id left: the counter is not incremented twice.
     */
    fun reopen(incidentId: String): WorkItem {
        val incident = incidents.findById(incidentId) ?: throw NotFoundException("Incident $incidentId not found")
        val deadWorkflow = deadWorkflowOf(incident)
        val prepared = if (deadWorkflow == null) {
            incident
        } else {
            incident.copy(workflowId = null, reopenCount = incident.reopenCount + 1, appliedTransitions = emptyList())
        }
        val note = if (deadWorkflow == null) REOPENED_BY_USER_NOTE else "$REOPENED_BY_USER_NOTE: new attempt, workflow $deadWorkflow had failed"
        return incidents.save(prepared.withStatus(IncidentStatus.DETECTED, clock.instant(), note))
    }

    /**
     * The workflow id a reopen may forget, or null. A FAILED item (the sweep itself saw the run fail) is trusted; a DETECTED one
     * (reopened by an earlier version) is only believed after Factory confirms its run is over. Any other status is left alone.
     */
    private fun deadWorkflowOf(incident: WorkItem): String? {
        val workflowId = incident.workflowId ?: return null
        return when (incident.status) {
            IncidentStatus.FAILED -> workflowId
            IncidentStatus.DETECTED -> workflowId.takeIf { endedInFactory(incident, it) }
            else -> null
        }
    }

    /**
     * True when the item's run may be forgotten for a new attempt: it has no run, the sweep saw its run fail, or Factory confirms the run
     * is over (failed / cancelled, no pull request). Any doubt (Factory unreachable, run still going) is false, so a reset never starts a
     * second run next to one that is still alive.
     */
    fun runIsOver(incident: WorkItem): Boolean {
        val workflowId = incident.workflowId ?: return true
        return incident.status == IncidentStatus.FAILED || endedInFactory(incident, workflowId)
    }

    /** True only when Factory answers that the run exists, ended failed / cancelled and opened no pull request. Any doubt is false. */
    private fun endedInFactory(incident: WorkItem, workflowId: String): Boolean {
        val watch = watches.findById(incident.watchId) ?: return false
        val state = runCatching { factory.get(watch.factoryNamespaceId, workflowId, watch.owner) }
            .onFailure { logger.warn { "[Reopen] Factory unreachable for $workflowId: ${it.message}" } }
            .getOrNull() ?: return false
        return state.exists && state.pullRequestUrl == null && state.status in DEAD_WORKFLOW_STATUSES
    }

    fun recordPullRequest(incidentId: String, url: String, number: Int?): WorkItem {
        val incident = incidents.findById(incidentId) ?: throw NotFoundException("Incident $incidentId not found")
        return incidents.save(
            incident.copy(pullRequestUrl = url, pullRequestNumber = number)
                .withStatus(IncidentStatus.IN_REVIEW, clock.instant(), "PR $url"),
        )
    }

    /**
     * Attaches [incidentId] to an existing Factory [workflowId] ("adopts" the run) and immediately reconciles its
     * status (`IN_REVIEW` if a PR already exists — with Slack alert if it is a new PR URL —, `FAILED`, or `FIXING`).
     */
    fun attachRun(incidentId: String, workflowId: String, note: String? = null): WorkItem {
        val cleanWf = workflowId.trim()
        require(cleanWf.isNotEmpty()) { "workflowId is required" }
        val incident = incidents.findById(incidentId) ?: throw NotFoundException("Incident $incidentId not found")
        val watch = watches.findById(incident.watchId) ?: throw NotFoundException("Watch ${incident.watchId} not found")
        val now = clock.instant()
        val state = runCatching { factory.get(watch.factoryNamespaceId, cleanWf, watch.owner) }
            .onFailure { logger.warn { "[AttachRun] Factory unreachable for $cleanWf: ${it.message}" } }
            .getOrNull()
        val prUrl = state?.pullRequestUrl
        val prNumber = state?.pullRequestNumber
        val nextStatus = when {
            prUrl != null -> IncidentStatus.IN_REVIEW
            state?.status?.lowercase() in DEAD_WORKFLOW_STATUSES -> IncidentStatus.FAILED
            else -> IncidentStatus.FIXING
        }
        val reason = note?.trim()?.takeIf { it.isNotEmpty() }
            ?: ("attached to workflow $cleanWf" + (state?.status?.let { " ($it)" } ?: ""))
        val updated = incidents.save(
            incident.copy(
                workflowId = cleanWf,
                pullRequestUrl = prUrl ?: incident.pullRequestUrl,
                pullRequestNumber = prNumber ?: incident.pullRequestNumber,
                attributes = state?.failureReason?.let { incident.attributes + ("workflowFailureReason" to it) } ?: incident.attributes,
            ).withStatus(nextStatus, now, reason),
        )
        if (prUrl != null && prUrl != incident.pullRequestUrl) {
            notifier.send(watch.actions.slackChannel, SlackMessages.pullRequest(watch, updated, state), watch.namespaceId, watch.owner)
        }
        return updated
    }

    /**
     * The PR author (the Factory bug-fix workflow's PR step) declares the PR for the ticket the
     * workflow runs for. Idempotent: the same URL again changes nothing and sends no second message.
     */
    fun recordPullRequestForTicket(jiraKey: String, url: String, number: Int?, summary: String?): WorkItem {
        val incident = incidents.findByJiraKey(jiraKey) ?: throw NotFoundException("No incident with ticket $jiraKey")
        if (incident.pullRequestUrl == url) return incident
        val updated = recordPullRequest(incident.id, url, number)
        watches.findById(incident.watchId)?.let { watch ->
            notifier.send(watch.actions.slackChannel, SlackMessages.pullRequest(watch, updated, url, number, summary), watch.namespaceId, watch.owner)
        }
        return updated
    }

    private fun finish(watch: Watch, sweep: Sweep, status: SweepStatus, error: String?): Sweep {
        val now = clock.instant()
        val done = sweeps.save(sweep.copy(status = status, error = error, endedAt = now, updatedAt = now, cost = costOf(sweep.id)))
        // Moving a ticket, commenting it, telling Slack about it: not worth a Slack message of their own; a stalled
        // sweep (a failed one included) still is.
        val settled = done.actions.filter { it.doneRef != null && !it.kind.performedInCode }
        if (settled.isNotEmpty() || status == SweepStatus.STALLED) {
            notifier.send(
                watch.actions.slackChannel,
                SlackMessages.completed(watch, done, settled.map { it.incidentId }.distinct().mapNotNull { incidents.findById(it) }),
                watch.namespaceId,
                watch.owner,
            )
        }
        sequencing?.let { sup ->
            runCatching { sup.onSweepCompleted(watch, done, incidents.findByWatch(watch.id)) }
                .onFailure { logger.warn { "[Sweep] supervisor wakeup skipped for ${done.id}: ${it.message}" } }
        }
        // Activity records: never fail or delay the sweep's own outcome.
        runRecorder?.let { recorder ->
            runCatching { recorder.recordFinished(watch, incidents.findByWatch(watch.id)) }
                .onFailure { logger.warn { "[Sweep] activity records skipped for ${done.id}: ${it.message}" } }
        }
        return done
    }

    /**
     * A sweep of an earlier slot still RUNNING (the service died while it ran) is marked STALLED;
     * its unsettled actions are planned again from state.
     */
    private fun markStalledSweeps(watch: Watch, now: Instant) {
        val currentSlot = SlotCalculator.slot(now, watch.schedule.everyMinutes)
        sweeps.findByWatch(watch.id, 10)
            .filter { it.status == SweepStatus.RUNNING && it.slot != currentSlot }
            .forEach { stale ->
                val missing = stale.audit.missing
                sweeps.save(
                    stale.copy(
                        status = SweepStatus.STALLED,
                        error = "The sweep was interrupted before it ended (missing: ${missing.joinToString()})",
                        endedAt = now,
                        updatedAt = now,
                    ),
                )
            }
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private fun costOf(sweepId: String): SweepCost = ledger.findBySweep(sweepId).fold(SweepCost()) { acc, call ->
        acc + SweepCost(judgeCalls = 1, tokensIn = call.tokensIn, tokensOut = call.tokensOut, judgeUsd = call.usd)
    }

    private fun Sweep.withPhase(phase: SweepPhase, status: PhaseStatus, note: String? = null): Sweep {
        val now = clock.instant()
        return copy(
            // Built from the enum so a sweep stored before a phase existed gains it.
            phases = SweepPhase.entries.map { phase(it) }.map {
                if (it.phase != phase) {
                    it
                } else {
                    PhaseState(
                        phase = phase,
                        status = status,
                        startedAt = if (status == PhaseStatus.RUNNING) now else it.startedAt,
                        endedAt = if (status == PhaseStatus.DONE || status == PhaseStatus.FAILED) now else null,
                        note = note ?: it.note,
                    )
                }
            },
            updatedAt = now,
        )
    }

    private fun save(sweep: Sweep, phase: SweepPhase, groups: List<Candidate>) =
        checkpoints.save(sweep.id, phase.name, mapper.writeValueAsString(groups))

    private inline fun <reified T> load(sweep: Sweep, phase: SweepPhase): T =
        mapper.readValue(checkpoints.find(sweep.id, phase.name) ?: error("Missing ${phase.name} checkpoint for sweep ${sweep.id}"))

    private fun loadList(sweep: Sweep, phase: SweepPhase): List<Candidate> = load(sweep, phase)

    private fun placeholder(watch: Watch): Sweep {
        val now = clock.instant()
        return Sweep(id = "", watchId = watch.id, slot = "", status = SweepStatus.COMPLETED, createdAt = now, updatedAt = now)
    }

    companion object : KLogging() {
        private val RESOLVE_AFTER_QUIET: Duration = Duration.ofHours(24)
        const val REOPENED_NOTE = "reopened: seen again after resolution"
        const val REOPENED_BY_USER_NOTE = "reopened from the cockpit"

        /** Factory workflow statuses of a run that is over without a result: reconcile marks the item FAILED, reopen may re-arm it. */
        private val DEAD_WORKFLOW_STATUSES = setOf("failed", "cancelled")
    }
}
