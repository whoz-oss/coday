package io.whozoss.durable.pipeline

import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.datadog.DatadogAccess
import io.whozoss.durable.datadog.DatadogClient
import io.whozoss.durable.domain.ActionExecutor
import io.whozoss.durable.domain.ActionKind
import io.whozoss.durable.domain.Incident
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.JudgeVerdict
import io.whozoss.durable.domain.LogSample
import io.whozoss.durable.domain.PhaseState
import io.whozoss.durable.domain.PhaseStatus
import io.whozoss.durable.domain.RequiredAction
import io.whozoss.durable.domain.StatusChange
import io.whozoss.durable.domain.Sweep
import io.whozoss.durable.domain.SweepCost
import io.whozoss.durable.domain.SweepPhase
import io.whozoss.durable.domain.SweepStatus
import io.whozoss.durable.domain.SweepTrigger
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.factory.FactoryWorkflows
import io.whozoss.durable.judge.Judge
import io.whozoss.durable.judge.JudgeScope
import io.whozoss.durable.notify.Notifier
import io.whozoss.durable.store.CheckpointRepository
import io.whozoss.durable.store.IncidentRepository
import io.whozoss.durable.store.JudgeLedger
import io.whozoss.durable.store.SweepRepository
import io.whozoss.durable.store.WatchRepository
import io.whozoss.durable.tracker.TicketOutcome
import io.whozoss.durable.tracker.TicketTracker
import mu.KLogging
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/** One action as handed to the agent, with everything it needs to perform it. */
data class ActionBrief(
    val incidentId: String,
    val kind: ActionKind,
    val title: String,
    val service: String?,
    val category: IncidentCategory,
    val criticality: Double?,
    val occurrences: Long,
    val jiraProjectKey: String?,
    /** Set once the ticket exists (always set for START_WORKFLOW when the ticket came first). */
    val jiraKey: String?,
    /** Markdown body of the Jira ticket (CREATE_TICKET). */
    val ticketBody: String?,
    val workflowType: String?,
    /** Idempotency-Key for FACTORY_WORKSTREAM start_workflow (stable per incident occurrence). */
    val idempotencyKey: String?,
    val datadogUrl: String?,
)

/** Result of run_log_sweep. */
data class SweepRun(
    val sweep: Sweep,
    val alreadySwept: Boolean,
    val message: String,
    val actions: List<ActionBrief>,
)

class NotFoundException(message: String) : RuntimeException(message)

/**
 * The durable, checkpointed sweep (pi-durable's run_news_sweep, for logs):
 *
 * RECONCILE (Factory workflows → PR, stalled sweeps, resolved incidents) → GATHER (dashboard log
 * queries since each source cursor, grouped by fingerprint) → GATE (rules, then judge criticality)
 * → DEDUPE (exact fingerprint, then judge for near-duplicates) → RANK (impact, in code) → TRIAGE
 * (judge fixability, incident upsert) → PLAN (required agent actions, in code) → NOTIFY (Slack).
 *
 * Each phase stores its output as a checkpoint; a sweep interrupted mid-way resumes after the last
 * completed phase. One sweep per (watch, slot).
 */
@Service
class SweepService(
    private val watches: WatchRepository,
    private val sweeps: SweepRepository,
    private val incidents: IncidentRepository,
    private val checkpoints: CheckpointRepository,
    private val ledger: JudgeLedger,
    private val datadog: DatadogClient,
    private val judge: Judge,
    private val notifier: Notifier,
    private val factory: FactoryWorkflows,
    private val tickets: TicketTracker,
    private val mapper: ObjectMapper,
    private val clock: Clock,
    properties: DurableProperties,
) {
    private val sweepProps = properties.sweep
    private val executor = if (properties.actions.direct) ActionExecutor.DIRECT else ActionExecutor.AGENT

    // ---------------------------------------------------------------------------------------
    // run_log_sweep
    // ---------------------------------------------------------------------------------------

    fun run(watchId: String, trigger: SweepTrigger): SweepRun {
        val watch = watches.findById(watchId) ?: throw NotFoundException("Watch $watchId not found")
        if (trigger == SweepTrigger.AGENT && watch.status != WatchStatus.ACTIVE) {
            return SweepRun(
                sweep = placeholder(watch),
                alreadySwept = true,
                message = "Watch ${watch.name} is paused: nothing to do, do not call complete_sweep.",
                actions = emptyList(),
            )
        }
        val now = clock.instant()
        markStalledSweeps(watch, now)

        val slot = SlotCalculator.slot(now, watch.schedule.everyMinutes)
        val existing = sweeps.findBySlot(watch.id, slot)
        if (existing != null) return replay(watch, existing, now)

        val sweep = try {
            sweeps.save(
                Sweep(
                    id = UUID.randomUUID().toString(),
                    watchId = watch.id,
                    slot = slot,
                    trigger = trigger,
                    executor = executor,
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
                emptyList(),
            )
            // Direct sweeps close themselves; undone actions are planned again by the next slot.
            phasesDone && !sweep.closedByAgent -> SweepRun(
                sweep, true,
                "Sweep ${sweep.slot} already ran (${sweep.status.name.lowercase()}): nothing to do, do not call complete_sweep.",
                emptyList(),
            )
            phasesDone && sweep.actions.any { !it.settled } -> SweepRun(
                sweep, false,
                "Sweep ${sweep.slot} is waiting for its actions: perform them, then call complete_sweep.",
                briefs(watch, sweep),
            )
            phasesDone -> SweepRun(sweep, false, "Sweep ${sweep.slot} is analysed: call complete_sweep.", emptyList())
            sweep.status == SweepStatus.RUNNING && !dead -> SweepRun(
                sweep, true,
                "Sweep ${sweep.slot} is already running: nothing to do, do not call complete_sweep.",
                emptyList(),
            )
            else -> execute(watch, sweep.copy(status = SweepStatus.RUNNING, error = null))
        }
    }

    private fun execute(initialWatch: Watch, initial: Sweep): SweepRun {
        var watch = initialWatch
        var sweep = initial
        val scope = JudgeScope(sweep.id)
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
            return SweepRun(sweep, false, "Sweep failed: ${sweep.error}. Do not call complete_sweep.", emptyList())
        } finally {
            judge.forget(sweep.id)
        }

        watches.save(watch.copy(lastSweepAt = clock.instant()))
        if (!sweep.closedByAgent) {
            val undone = sweep.actions.filterNot { it.settled }
            // Agent executor + manual trigger: nobody performs actions, they wait for the next agent sweep.
            val waiting = sweep.executor == ActionExecutor.AGENT && undone.isNotEmpty()
            if (!waiting) {
                sweep = finish(
                    watch, sweep,
                    if (undone.isEmpty()) SweepStatus.COMPLETED else SweepStatus.STALLED,
                    undone.takeIf { it.isNotEmpty() }?.joinToString("; ") { "${it.kind.name.lowercase()}:${it.incidentId}: ${it.error}" },
                )
            }
            if (sweep.executor == ActionExecutor.DIRECT) {
                return SweepRun(sweep, false, "Sweep done by coday-durable (${sweep.summary}): nothing else to do, do not call complete_sweep.", emptyList())
            }
        }
        val briefs = briefs(watch, sweep)
        val message = when {
            briefs.isNotEmpty() -> "${briefs.size} action(s) required: perform each one, report it, then call complete_sweep."
            else -> "Nothing to act on (${sweep.summary}). Call complete_sweep."
        }
        return SweepRun(sweep, false, message, briefs)
    }

    // ---------------------------------------------------------------------------------------
    // Phases
    // ---------------------------------------------------------------------------------------

    /** Factory workflows → PR / failure, IN_REVIEW incidents quiet for a day → RESOLVED. */
    private fun reconcile(watch: Watch, sweep: Sweep): String {
        val now = clock.instant()
        var prs = 0
        var failed = 0
        var resolved = 0
        incidents.findByWatch(watch.id, setOf(IncidentStatus.FIXING, IncidentStatus.IN_REVIEW)).forEach { incident ->
            if (incident.status == IncidentStatus.FIXING && incident.workflowId != null) {
                val state = runCatching { factory.get(watch.namespaceId, incident.workflowId) }
                    .onFailure { logger.warn { "[Sweep] Factory unreachable for ${incident.workflowId}: ${it.message}" } }
                    .getOrNull() ?: return@forEach
                when {
                    state.pullRequestUrl != null -> {
                        incidents.save(
                            incident.copy(pullRequestUrl = state.pullRequestUrl, pullRequestNumber = state.pullRequestNumber)
                                .withStatus(IncidentStatus.IN_REVIEW, now, "PR ${state.pullRequestUrl}"),
                        )
                        notifier.send(watch.actions.slackChannel, SlackMessages.pullRequest(watch, incident, state))
                        prs++
                    }
                    state.status in setOf("failed", "cancelled") -> {
                        incidents.save(incident.withStatus(IncidentStatus.FAILED, now, "workflow ${state.status}"))
                        notifier.send(watch.actions.slackChannel, SlackMessages.workflowFailed(watch, incident, state.status))
                        failed++
                    }
                }
            } else if (incident.status == IncidentStatus.IN_REVIEW &&
                Duration.between(incident.lastSeen, now) > RESOLVE_AFTER_QUIET
            ) {
                incidents.save(incident.withStatus(IncidentStatus.RESOLVED, now, "no occurrence for ${RESOLVE_AFTER_QUIET.toHours()}h"))
                resolved++
            }
        }
        return "$prs PR, $failed failed workflow, $resolved resolved"
    }

    private fun gather(watch: Watch, sweep: Sweep): Triple<Watch, Sweep, String> {
        val to = sweep.windowTo ?: clock.instant()
        val maxLookback = to.minus(MAX_LOOKBACK)
        var from = to
        var events = 0
        var truncated = 0
        val groups = linkedMapOf<String, LogGroup>()
        val sources = watch.sources.filter { it.enabled }
        require(sources.isNotEmpty()) { "Watch ${watch.name} has no enabled log source" }

        for (source in sources) {
            val sourceFrom = maxOf(source.cursor ?: to.minus(Duration.ofMinutes(sweepProps.firstLookbackMinutes)), maxLookback)
            if (sourceFrom < from) from = sourceFrom
            if (!sourceFrom.isBefore(to)) continue
            val query = withStatusFilter(source.query, watch.rules.statuses)
            val page = datadog.searchLogs(query, sourceFrom, to, sweepProps.maxEventsPerSource, DatadogAccess(watch.namespaceId, watch.owner))
            events += page.events.size
            if (page.truncated) truncated++
            for (event in page.events) {
                val fp = Fingerprinter.of(event)
                val sample = LogSample(
                    timestamp = event.timestamp,
                    service = event.service,
                    status = event.status,
                    message = Scrubber.scrub(listOfNotNull(event.message, event.errorStack).joinToString("\n").take(4000)),
                    host = event.host,
                    logId = event.id,
                )
                val current = groups[fp.value]
                groups[fp.value] = if (current == null) {
                    LogGroup(
                        fingerprint = fp.value, service = fp.service, errorType = fp.errorType, pattern = fp.pattern,
                        frames = fp.frames, sourceId = source.id, sourceQuery = source.query, status = event.status,
                        count = 1, firstSeen = event.timestamp, lastSeen = event.timestamp, samples = listOf(sample),
                    )
                } else {
                    current.copy(
                        count = current.count + 1,
                        firstSeen = minOf(current.firstSeen, event.timestamp),
                        lastSeen = maxOf(current.lastSeen, event.timestamp),
                        // Keep the most recent samples.
                        samples = (current.samples + sample).sortedByDescending { it.timestamp }.take(sweepProps.samplesPerIncident),
                    )
                }
            }
        }

        val result = GatherResult(events, truncated, from, to, groups.values.toList())
        checkpoints.save(sweep.id, SweepPhase.GATHER.name, mapper.writeValueAsString(result))
        // The groups are checkpointed: the cursors can move now, a resumed sweep never re-reads the window.
        val updatedWatch = watches.save(watch.copy(sources = watch.sources.map { if (it.enabled) it.copy(cursor = to) else it }))
        val updatedSweep = sweep.copy(
            windowFrom = from,
            windowTo = to,
            counts = sweep.counts.copy(events = events, groups = groups.size, truncatedSources = truncated),
        )
        val note = "$events events → ${groups.size} groups from ${sources.size} source(s)" +
            if (truncated > 0) " ($truncated truncated at ${sweepProps.maxEventsPerSource})" else ""
        return Triple(updatedWatch, updatedSweep, note)
    }

    private fun gate(watch: Watch, sweep: Sweep, scope: JudgeScope): Pair<Sweep, String> {
        val gathered = load<GatherResult>(sweep, SweepPhase.GATHER)
        val rules = RuleGate.apply(gathered.groups, watch.rules)
        val judged = rules.kept.map { group ->
            // Known incident already judged: reuse its score instead of paying for a new verdict.
            val known = incidents.findByFingerprint(watch.id, group.fingerprint)
            if (known?.criticality != null) {
                group.copy(criticality = known.criticality, critical = known.criticality >= watch.rules.criticalScore)
            } else {
                val verdict = judge.criticality(group, scope)
                val score = verdict.value
                val critical = score?.let { it >= watch.rules.criticalScore } ?: rulesOnlyCritical(group, watch)
                group.copy(
                    criticality = score,
                    criticalityReason = verdict.verdict?.reason ?: if (score == null) "rules only (judge unavailable)" else null,
                    critical = critical,
                )
            }
        }
        save(sweep, SweepPhase.GATE, judged)
        val critical = judged.count { it.critical }
        return sweep.copy(counts = sweep.counts.copy(gated = judged.size, critical = critical)) to
            "rules kept ${judged.size}/${gathered.groups.size}, $critical critical"
    }

    private fun dedupe(watch: Watch, sweep: Sweep, scope: JudgeScope): Pair<Sweep, String> {
        val groups = loadList(sweep, SweepPhase.GATE)
        val open = incidents.findByWatch(watch.id, IncidentStatus.entries.filter { it.open }.toSet())
        var duplicates = 0
        val deduped = groups.map { group ->
            val exact = incidents.findByFingerprint(watch.id, group.fingerprint)
            if (exact != null) {
                return@map group.copy(
                    incidentId = exact.id,
                    isNew = false,
                    reopened = exact.status == IncidentStatus.RESOLVED,
                )
            }
            // Near-duplicates: same service and error type, different fingerprint. Judge a few only.
            val candidates = open.filter {
                it.service == group.service && it.errorType == group.errorType && it.fingerprint != group.fingerprint
            }.take(MAX_SAME_INCIDENT_CANDIDATES)
            val match = candidates.firstOrNull { candidate ->
                val other = (listOf(candidate.pattern) + candidate.samples.take(1).map { it.message.take(600) }).joinToString("\n")
                judge.sameIncident(group, other, scope).value
            }
            if (match != null) {
                duplicates++
                group.copy(incidentId = match.id, isNew = false)
            } else {
                group
            }
        }
        save(sweep, SweepPhase.DEDUPE, deduped)
        return sweep.copy(counts = sweep.counts.copy(duplicates = duplicates)) to
            "${deduped.count { it.isNew }} new, ${deduped.count { !it.isNew }} known ($duplicates near-duplicates)"
    }

    private fun rank(watch: Watch, sweep: Sweep): String {
        val ranked = Ranker.rank(loadList(sweep, SweepPhase.DEDUPE), watch.rules)
        save(sweep, SweepPhase.RANK, ranked)
        return ranked.firstOrNull()?.let { "top: ${it.service ?: "?"} ${it.errorType ?: it.pattern.take(40)} (%.2f)".format(it.impact) }
            ?: "no group"
    }

    private fun triage(watch: Watch, sweep: Sweep, scope: JudgeScope): Pair<Sweep, String> {
        val now = clock.instant()
        val ranked = loadList(sweep, SweepPhase.RANK)
        val touched = mutableListOf<String>()
        var created = 0
        for (group in ranked) {
            val existing = group.incidentId?.let { incidents.findById(it) }
            val newVerdicts = mutableListOf<JudgeVerdict>()
            if (group.criticality != null && existing?.criticality == null) {
                newVerdicts += JudgeVerdict(
                    command = "criticality", version = "1", value = "%.2f".format(group.criticality),
                    score = group.criticality, reason = group.criticalityReason, at = now,
                )
            }
            val category = when {
                existing != null && existing.category != IncidentCategory.UNKNOWN -> existing.category
                // Fixability is only worth a judge call for critical groups.
                group.critical -> judge.fixability(group, scope).also { judged -> judged.verdict?.let(newVerdicts::add) }.value
                else -> IncidentCategory.UNKNOWN
            }
            val incident = upsertIncident(watch, group, existing, category, newVerdicts, now)
            incidents.linkToSweep(incident.id, sweep.id)
            touched += incident.id
            if (existing == null) created++
        }
        return sweep.copy(incidentIds = touched, counts = sweep.counts.copy(newIncidents = created)) to
            "$created new incident(s), ${touched.size - created} updated"
    }

    private fun upsertIncident(
        watch: Watch,
        group: LogGroup,
        existing: Incident?,
        category: IncidentCategory,
        verdicts: List<JudgeVerdict>,
        now: Instant,
    ): Incident {
        val link = datadog.logExplorerUrl(group.sourceQuery, group.firstSeen.minusSeconds(60), group.lastSeen.plusSeconds(60))
        if (existing == null) {
            val initialStatus = statusFor(category)
            return incidents.save(
                Incident(
                    id = UUID.randomUUID().toString(),
                    watchId = watch.id,
                    fingerprint = group.fingerprint,
                    service = group.service,
                    errorType = group.errorType,
                    pattern = group.pattern,
                    sourceId = group.sourceId,
                    category = category,
                    criticality = group.criticality,
                    critical = group.critical,
                    impact = group.impact,
                    status = initialStatus,
                    occurrences = group.count,
                    lastWindowOccurrences = group.count,
                    firstSeen = group.firstSeen,
                    lastSeen = group.lastSeen,
                    samples = group.samples,
                    verdicts = verdicts,
                    history = listOf(StatusChange(initialStatus, now, "detected")),
                    datadogUrl = link,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        var updated = existing.copy(
            occurrences = existing.occurrences + group.count,
            lastWindowOccurrences = group.count,
            lastSeen = maxOf(existing.lastSeen, group.lastSeen),
            samples = (group.samples + existing.samples).distinctBy { it.logId ?: it.message }.take(sweepProps.samplesPerIncident),
            verdicts = existing.verdicts + verdicts,
            criticality = existing.criticality ?: group.criticality,
            critical = existing.critical || group.critical,
            impact = group.impact,
            category = if (existing.category == IncidentCategory.UNKNOWN) category else existing.category,
            datadogUrl = link,
            updatedAt = now,
        )
        if (group.reopened) {
            // Regression after a fix: back to DETECTED, a new ticket / workflow is planned.
            updated = updated.copy(reopenCount = existing.reopenCount + 1, jiraKey = null, workflowId = null)
                .withStatus(IncidentStatus.DETECTED, now, REOPENED_NOTE)
        } else if (existing.category == IncidentCategory.UNKNOWN && category != IncidentCategory.UNKNOWN &&
            existing.status == IncidentStatus.DETECTED
        ) {
            updated = updated.withStatus(statusFor(category), now, "triaged $category")
        }
        return incidents.save(updated)
    }

    private fun statusFor(category: IncidentCategory): IncidentStatus = when (category) {
        IncidentCategory.INFRA, IncidentCategory.THIRD_PARTY -> IncidentStatus.NOT_CODE
        IncidentCategory.NOISE -> IncidentStatus.MUTED
        else -> IncidentStatus.DETECTED
    }

    private fun plan(watch: Watch, sweep: Sweep): Pair<Sweep, String> {
        val all = incidents.findByWatch(watch.id)
        val touched = sweep.incidentIds.toSet()
        val criticalThisSweep = all.count {
            it.id in touched && it.critical && (it.createdAt >= sweep.createdAt || it.reopenCount > 0 && it.updatedAt >= sweep.createdAt)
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
     * Direct executor: performs the planned actions in code, in plan order (a ticket before its
     * workflow). A failed action keeps its error and stays unsettled: the sweep ends STALLED and the
     * next one plans it again from the incident's state. Agent executor: nothing to do here.
     */
    private fun act(watch: Watch, sweep: Sweep): Pair<Sweep, String> {
        if (sweep.executor == ActionExecutor.AGENT) {
            return sweep to if (sweep.actions.isEmpty()) "no action" else "${sweep.actions.size} action(s) handed to the agent"
        }
        val done = sweep.actions.map { action -> if (action.settled) action else perform(watch, action) }
        val failed = done.filter { !it.settled }
        val note = "${done.count { it.doneRef != null }} done, ${failed.size} failed" +
            failed.firstOrNull()?.error?.let { " (first: ${it.take(120)})" }.orEmpty()
        return sweep.copy(actions = done) to note
    }

    private fun perform(watch: Watch, action: RequiredAction): RequiredAction {
        val incident = incidents.findById(action.incidentId) ?: return action.copy(skippedReason = "incident deleted")
        val now = clock.instant()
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
                val ticket = incident.jiraKey ?: return action.copy(error = "no Jira ticket yet")
                val started = factory.start(
                    watch.namespaceId, watch.actions.workflowType, EvidenceBrief.title(incident), ticket, idempotencyKey(incident),
                )
                started.workflowId?.let { id ->
                    incidents.save(withWorkflow(incident, id, now))
                    action.copy(doneRef = id, error = null)
                } ?: action.copy(error = started.error)
            }
        }
    }

    private fun withTicket(incident: Incident, jiraKey: String, now: Instant): Incident =
        incident.copy(jiraKey = jiraKey).let {
            if (it.status == IncidentStatus.DETECTED) it.withStatus(IncidentStatus.TICKETED, now, jiraKey) else it
        }

    private fun withWorkflow(incident: Incident, workflowId: String, now: Instant): Incident =
        incident.copy(workflowId = workflowId).withStatus(IncidentStatus.FIXING, now, "workflow $workflowId")

    private fun idempotencyKey(incident: Incident) = "durable-${incident.fingerprint}-${incident.reopenCount}"

    private fun notifyDetected(watch: Watch, sweep: Sweep): String {
        val fresh = sweep.incidentIds.mapNotNull { incidents.findById(it) }.filter { incident ->
            incident.critical && incident.status.open && incident.updatedAt >= sweep.createdAt &&
                (incident.createdAt >= sweep.createdAt || incident.history.lastOrNull()?.note == REOPENED_NOTE)
        }
        if (fresh.isEmpty()) return "nothing new to report"
        val sent = notifier.send(watch.actions.slackChannel, SlackMessages.detected(watch, sweep, fresh))
        return "${fresh.size} critical incident(s) reported${if (sent) "" else " (Slack failed)"}"
    }

    // ---------------------------------------------------------------------------------------
    // Agent reports and complete_sweep
    // ---------------------------------------------------------------------------------------

    fun recordTicket(incidentId: String, jiraKey: String): Incident {
        val incident = incidents.findById(incidentId) ?: throw NotFoundException("Incident $incidentId not found")
        val updated = incidents.save(withTicket(incident, jiraKey, clock.instant()))
        settle(incident.watchId, incidentId, ActionKind.CREATE_TICKET, doneRef = jiraKey)
        return updated
    }

    fun recordWorkflow(incidentId: String, workflowId: String): Incident {
        val incident = incidents.findById(incidentId) ?: throw NotFoundException("Incident $incidentId not found")
        val updated = incidents.save(withWorkflow(incident, workflowId, clock.instant()))
        settle(incident.watchId, incidentId, ActionKind.START_WORKFLOW, doneRef = workflowId)
        return updated
    }

    fun recordPullRequest(incidentId: String, url: String, number: Int?): Incident {
        val incident = incidents.findById(incidentId) ?: throw NotFoundException("Incident $incidentId not found")
        return incidents.save(
            incident.copy(pullRequestUrl = url, pullRequestNumber = number)
                .withStatus(IncidentStatus.IN_REVIEW, clock.instant(), "PR $url"),
        )
    }

    /**
     * The PR author (the Factory bug-fix workflow's PR step) declares the PR for the ticket the
     * workflow runs for. Idempotent: the same URL again changes nothing and sends no second message.
     */
    fun recordPullRequestForTicket(jiraKey: String, url: String, number: Int?, summary: String?): Incident {
        val incident = incidents.findByJiraKey(jiraKey) ?: throw NotFoundException("No incident with ticket $jiraKey")
        if (incident.pullRequestUrl == url) return incident
        val updated = recordPullRequest(incident.id, url, number)
        watches.findById(incident.watchId)?.let { watch ->
            notifier.send(watch.actions.slackChannel, SlackMessages.pullRequest(watch, updated, url, number, summary))
        }
        return updated
    }

    fun skipAction(incidentId: String, kind: ActionKind, reason: String) {
        val incident = incidents.findById(incidentId) ?: throw NotFoundException("Incident $incidentId not found")
        settle(incident.watchId, incidentId, kind, skippedReason = reason)
    }

    fun complete(sweepId: String, note: String?): Sweep {
        val sweep = sweeps.findById(sweepId) ?: throw NotFoundException("Sweep $sweepId not found")
        if (sweep.status != SweepStatus.RUNNING) return sweep
        val watch = watches.findById(sweep.watchId) ?: throw NotFoundException("Watch ${sweep.watchId} not found")
        val pending = sweep.actions.filterNot { it.settled }
        val status = if (pending.isEmpty() && sweep.phases.all { it.status == PhaseStatus.DONE }) SweepStatus.COMPLETED else SweepStatus.STALLED
        val error = if (status == SweepStatus.STALLED) {
            "complete_sweep called with ${pending.size} unsettled action(s): " +
                pending.joinToString { "${it.kind.name.lowercase()}:${it.incidentId}" }
        } else {
            null
        }
        return finish(watch, sweep.copy(summary = listOfNotNull(sweep.summary, note).joinToString(" — ")), status, error)
    }

    private fun finish(watch: Watch, sweep: Sweep, status: SweepStatus, error: String?): Sweep {
        val now = clock.instant()
        val done = sweeps.save(sweep.copy(status = status, error = error, endedAt = now, updatedAt = now, cost = costOf(sweep.id)))
        val settled = done.actions.filter { it.doneRef != null }
        if (settled.isNotEmpty() || status == SweepStatus.STALLED) {
            notifier.send(watch.actions.slackChannel, SlackMessages.completed(watch, done, settled.mapNotNull { incidents.findById(it.incidentId) }))
        }
        return done
    }

    /**
     * pi-durable's "the agent's run ended before complete_sweep": an analysed sweep of an earlier
     * slot still RUNNING is marked STALLED; its unsettled actions are planned again from state.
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
                        error = "The agent's run ended before complete_sweep (missing: ${missing.joinToString()})",
                        endedAt = now,
                        updatedAt = now,
                    ),
                )
            }
    }

    private fun settle(watchId: String, incidentId: String, kind: ActionKind, doneRef: String? = null, skippedReason: String? = null) {
        val sweep = sweeps.findByWatch(watchId, 10).firstOrNull { s ->
            s.status == SweepStatus.RUNNING && s.actions.any { it.incidentId == incidentId && it.kind == kind && !it.settled }
        } ?: return
        sweeps.save(
            sweep.copy(
                actions = sweep.actions.map {
                    if (it.incidentId == incidentId && it.kind == kind) it.copy(doneRef = doneRef, skippedReason = skippedReason) else it
                },
                updatedAt = clock.instant(),
            ),
        )
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    fun briefs(watch: Watch, sweep: Sweep): List<ActionBrief> = sweep.actions.filterNot { it.settled }.mapNotNull { action ->
        val incident = incidents.findById(action.incidentId) ?: return@mapNotNull null
        ActionBrief(
            incidentId = incident.id,
            kind = action.kind,
            title = EvidenceBrief.title(incident),
            service = incident.service,
            category = incident.category,
            criticality = incident.criticality,
            occurrences = incident.occurrences,
            jiraProjectKey = watch.actions.jiraProjectKey,
            jiraKey = incident.jiraKey,
            ticketBody = if (action.kind == ActionKind.CREATE_TICKET) EvidenceBrief.body(incident, watch) else null,
            workflowType = if (action.kind == ActionKind.START_WORKFLOW) watch.actions.workflowType else null,
            idempotencyKey = if (action.kind == ActionKind.START_WORKFLOW) idempotencyKey(incident) else null,
            datadogUrl = incident.datadogUrl,
        )
    }

    private fun rulesOnlyCritical(group: LogGroup, watch: Watch): Boolean =
        group.service?.lowercase() in watch.rules.criticalServices.map { it.lowercase() } ||
            group.count >= watch.rules.minOccurrences * RULES_ONLY_VOLUME_FACTOR

    private fun withStatusFilter(query: String, statuses: List<String>): String =
        if (statuses.isEmpty()) query else "($query) status:(${statuses.joinToString(" OR ")})"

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

    private fun save(sweep: Sweep, phase: SweepPhase, groups: List<LogGroup>) =
        checkpoints.save(sweep.id, phase.name, mapper.writeValueAsString(groups))

    private inline fun <reified T> load(sweep: Sweep, phase: SweepPhase): T =
        mapper.readValue(checkpoints.find(sweep.id, phase.name) ?: error("Missing ${phase.name} checkpoint for sweep ${sweep.id}"))

    private fun loadList(sweep: Sweep, phase: SweepPhase): List<LogGroup> = load(sweep, phase)

    private fun placeholder(watch: Watch): Sweep {
        val now = clock.instant()
        return Sweep(id = "", watchId = watch.id, slot = "", status = SweepStatus.COMPLETED, createdAt = now, updatedAt = now)
    }

    companion object : KLogging() {
        private val MAX_LOOKBACK: Duration = Duration.ofHours(24)
        private val RESOLVE_AFTER_QUIET: Duration = Duration.ofHours(24)
        private const val MAX_SAME_INCIDENT_CANDIDATES = 3
        private const val RULES_ONLY_VOLUME_FACTOR = 10
        const val REOPENED_NOTE = "reopened: seen again after resolution"
    }
}
