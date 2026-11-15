package io.whozoss.durable.factory

import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.domain.EvidenceSample
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchOrigin
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.domain.factoryNamespaceId
import io.whozoss.durable.pipeline.Candidate
import io.whozoss.durable.pipeline.FactoryRunState
import io.whozoss.durable.pipeline.FactoryWait
import io.whozoss.durable.pipeline.GatherPage
import io.whozoss.durable.pipeline.InspectResult
import io.whozoss.durable.pipeline.RunState
import io.whozoss.durable.pipeline.Scrubber
import io.whozoss.durable.pipeline.SourceAdapter
import io.whozoss.durable.pipeline.SourceOption
import io.whozoss.durable.store.IncidentRepository
import org.springframework.stereotype.Component
import java.time.Instant

/**
 * The Factory executions source: every execution of the Factory workstream of the watch's Factory namespace, whoever launched it
 * (a parent Run of any selector, a workflow started from AgentOS, by durable, by hand...). Read only, on the configured Factory URL and
 * credential, with the existing routes (no new aggregate API): `GET /api/factory/runs`, `GET /api/factory/workstream-service/workflows`
 * (the facade of the configured workstream: `limit` is always sent, because its default is 50 and its maximum 200; it answers `truncated`)
 * and, for what is waiting or failed, the attempts, the open human actions and the unanswered AgentOS questions of ONE workflow.
 *
 * Known limit: the aggregate `status` of a workflow (or of a parent Run) can say `running` while one parallel branch waits for a human, and the
 * workflow list carries no step statuses. A parent Run shows its fragments' statuses and its active escalation in the list, so a waiting
 * fragment or escalation is seen even under a `running` Run. A standalone workflow under a `running` status is NOT seen waiting until its status
 * says so; one that is already tracked as waiting is read again (never cleared on the aggregate status alone), so a still-open question keeps it
 * blocked. Nothing here claims that every open question of every workflow is reported.
 *
 * What is tracked, and alerted on Slack only (nothing is ever started, retried, answered, repaired or cancelled):
 * - a failed execution, once;
 * - a human wait that lasted `waitDelayMinutes` (5, 10 or 15, default 10): see [FactoryRunState] for the date used and the dedupe.
 *
 * One execution is one item: a parent Run (`factory-run:<ns>:<runId>`) or a standalone workflow (`factory-workflow:<ns>:<id>`). A fragment
 * of a parent Run (a workflow whose id is listed in a Run, or has the `<runId>__f<n>` shape of Factory) is NEVER an item of its own: the
 * parent carries its failure and its waits, so a parent and its child never alert twice, and a step blocked behind a failed or waiting step is
 * not a wait of its own (only attempts waiting for a human, interactions and questions count).
 *
 * Reads are bounded (`durable.factory.max-*`) and honest. The two lists FAIL the sweep when unreadable (nothing advances). Factory has no
 * pagination: what it or the bound cut off is reported (`truncated`, and a warning), and the executions past the cap are left for the
 * next sweep. An execution whose details cannot be read (error, budget) is not emitted at all: it keeps its stored state, a wait is neither
 * raised nor cleared from a read that did not complete. A known active execution that no list returned is read again by id; a 404 or an
 * `absent` answer is ambiguous (deleted, or the mapping or the access changed) and never closes it, only `removed` / `purged` does. This
 * source is never a snapshot: no item is ever "gone" because a list did not contain it.
 */
@Component
class FactoryRunsAdapter(
    properties: DurableProperties,
    private val factory: FactorySupervision,
    private val incidents: IncidentRepository,
) : SourceAdapter {
    private val props = properties.factory

    override val kind = SourceKind.FACTORY_RUNS
    override val label = "Factory executions"
    override val inspectHint =
        "Factory executions: type `factory` (every run and workflow of the Factory namespace of the watch, whoever launched it). " +
            "Failures and human waits are reported on Slack; nothing is started, retried or answered."
    override val options = listOf(
        SourceOption(WAIT_DELAY, "Minutes a human wait lasts before it is reported (5, 10 or 15)", "choice", "10", ALLOWED_DELAYS.map { it.toString() }),
    )
    override val examples = listOf("factory")

    override fun recognizes(input: String): Boolean = FACTORY_TEXT.matches(input.trim())

    override fun inspect(namespaceId: String, owner: String?, url: String): InspectResult {
        val input = url.trim()
        require(FACTORY_TEXT.matches(input)) {
            "A Factory executions watch takes the word `factory`: the namespace is the Factory namespace of the watch, never an address read from data"
        }
        // A real read of both lists, in the Factory namespace given (the watch's Factory destination): an unmapped workstream, a refused
        // credential or an unreachable Factory fails HERE with what happened.
        val runs = factory.listRuns(namespaceId, 1)
        val workflows = factory.listWorkflows(namespaceId, 1)
        val source = WatchSource(
            id = SOURCE_ID,
            kind = kind,
            title = "Factory executions",
            query = "factory",
            config = mapOf(WAIT_DELAY to FactoryRunState.DEFAULT_DELAY_MINUTES),
        )
        val seen = (if (runs.truncated) "more than 1 run" else "${runs.items.size} run(s)") + ", " +
            (if (workflows.truncated) "more than 1 workflow" else "${workflows.items.size} workflow(s)")
        return InspectResult(WatchOrigin(kind, "factory", "Factory executions ($seen)", null), listOf(source))
    }

    override fun validate(source: WatchSource) {
        val unknown = source.config.keys - setOf(WAIT_DELAY)
        require(unknown.isEmpty()) { "Unknown option(s) for Factory executions: ${unknown.joinToString()} (allowed: $WAIT_DELAY)" }
        delayOf(source)
    }

    override fun gather(watch: Watch, source: WatchSource, until: Instant): GatherPage {
        val ns = watch.factoryNamespaceId
        val delay = delayOf(source)
        val warnings = mutableListOf<String>()
        var truncated = false

        // The two lists: a failure here fails the sweep (an empty answer must never be mistaken for "nothing to see").
        val runsRead = factory.listRuns(ns, props.maxRunsRead.coerceIn(1, MAX_READ))
        val workflowsRead = factory.listWorkflows(ns, props.maxWorkflows.coerceIn(1, MAX_READ))
        if (runsRead.truncated) {
            truncated = true
            warnings += "Factory has more runs than the ${runsRead.items.size} read: the others are not seen this sweep"
        }
        if (workflowsRead.truncated) {
            truncated = true
            warnings += "Factory lists more workflows than the ${workflowsRead.items.size} read (no pagination): the others are not seen this sweep"
        }

        val known = incidents.findByWatch(watch.id).filter { it.sourceId == source.id }.associateBy { it.fingerprint }
        val firstSweep = watch.rules.baselineEnabled && watch.lastSweepAt == null && incidents.findByWatch(watch.id).isEmpty()

        // Executions: parent Runs, and the workflows that are not the fragment of one.
        val fragmentIds = runsRead.items.flatMap { run -> run.fragments.map { it.fragmentId } }.toSet()
        val executions = ArrayList<Execution>()
        runsRead.items.forEach { executions += runOf(it) }
        workflowsRead.items
            .filter { it.workflowId !in fragmentIds && !FRAGMENT_ID.containsMatchIn(it.workflowId) }
            .forEach { executions += workflowOf(it) }
        val listed = executions.map { fingerprintOf(ns, it) }.toSet() + fragmentIds.map { fingerprintOf(ns, "workflow", it) }

        // What is worth a candidate: a human wait, a running execution already tracked (to clear it or close it), a failure not recorded yet,
        // a finished one an open item still waits for. A running execution nobody waits on is not tracked (nothing to tell), and the finished
        // and already recorded are left alone (a sealed execution never changes): neither is a truncation.
        val relevant = executions.filter { e ->
            val item = known[fingerprintOf(ns, e)]
            when (FactoryRunState.stateOf(e.status)) {
                RunState.Kind.RUNNING -> isWaiting(e) || item != null
                RunState.Kind.FAILURE -> item == null || item.status.open
                else -> item != null && item.status.open
            }
        }.sortedBy { e ->
            // Fair under the caps: what was never read first, then the least recently read (a read saves the item, which moves it to the back),
            // so that the executions already known cannot starve the others of the detail budget, sweep after sweep.
            known[fingerprintOf(ns, e)]?.updatedAt ?: Instant.MIN
        }
        val cap = props.maxRuns.coerceAtLeast(1)
        if (relevant.size > cap) {
            truncated = true
            warnings += "${relevant.size - cap} execution(s) beyond the cap of $cap are not tracked this sweep"
        }

        val budget = Budget(props.maxDetailReads.coerceAtLeast(0))
        val candidates = ArrayList<Candidate>()

        fun emit(e: Execution) {
            val item = known[fingerprintOf(ns, e)]
            val candidate = candidateOf(ns, source, e, item, delay, firstSweep, until, budget, warnings)
            if (candidate == null) truncated = true else candidates += candidate
        }
        relevant.take(cap).forEach(::emit)

        // Known active executions that no list returned (past a bound, or just not listed): read by id, never closed on absence.
        val missing = known.values.filter { it.status.open && it.fingerprint !in listed }
        val followUps = missing.take(props.maxFollowUps.coerceAtLeast(0))
        if (missing.size > followUps.size) {
            truncated = true
            warnings += "${missing.size - followUps.size} known active execution(s) are not checked again this sweep (cap ${props.maxFollowUps})"
        }
        for (item in followUps) {
            val parts = item.fingerprint.split(':', limit = 3)
            if (parts.size != 3 || parts[1] != ns.lowercase()) {
                warnings += "${item.fingerprint}: not an execution of namespace $ns, kept as it was"
                truncated = true
                continue
            }
            val id = parts[2]
            val found = try {
                if (parts[0] == "factory-run") {
                    runOf(factory.getRun(ns, id))
                } else {
                    val read = factory.getWorkflow(ns, id)
                    when (read.state) {
                        "existing" -> workflowOf(read.workflow!!)
                        // Only these two are definite: the execution was deleted in Factory.
                        "removed", "purged" -> Execution("workflow", id, null, item.title.orEmpty(), "removed", null, emptyList(), null)
                        else -> {
                            warnings += "$id: Factory answered \"${read.state}\" (it may be deleted, or the mapping or the access changed): kept as it was"
                            null
                        }
                    }
                }
            } catch (e: FactoryReadException) {
                warnings += "$id: ${e.message?.take(160)}${if (e.notFound) " (a 404 is never taken for a deletion)" else ""}: kept as it was"
                null
            }
            if (found == null) truncated = true else emit(found)
        }

        return GatherPage(candidates, truncated, nextCursor = null, warnings = warnings)
    }

    override fun link(source: WatchSource, candidate: Candidate): String? = null

    // ---------------------------------------------------------------------------------------------

    /** A parent Run or a workflow, as the lists and follow-ups describe them. [fragments] and [escalation] only exist for a Run. */
    private class Execution(
        val kind: String,
        val id: String,
        val type: String?,
        val title: String,
        val status: String,
        val escalation: FactoryEscalation?,
        val fragments: List<FactoryFragment>,
        val ticket: String?,
    )

    private class Budget(var left: Int) {
        fun take(): Boolean = if (left > 0) { left--; true } else false
    }

    private fun runOf(r: FactoryRun) = Execution("run", r.runId, r.runType, r.title, r.status, r.escalation, r.fragments, r.ticket)

    private fun workflowOf(w: FactoryWorkflow) = Execution("workflow", w.workflowId, w.workflowType, w.title.orEmpty(), w.status, null, emptyList(), null)

    private fun fingerprintOf(ns: String, e: Execution) = fingerprintOf(ns, e.kind, e.id)

    private fun fingerprintOf(ns: String, kind: String, id: String) = "factory-$kind:${ns.lowercase()}:$id"

    /**
     * Whether the list itself says the execution waits for a human: its status, or (a parent Run) an active escalation or a waiting fragment,
     * which the Run list carries even when the Run's aggregate status says `running`.
     */
    private fun isWaiting(e: Execution) =
        e.status.equals("waiting_human", true) || e.status.equals("waiting_human_escalation", true) ||
            e.kind == "run" && (e.escalation != null || e.fragments.any { it.status.equals("waiting_human", true) })

    private fun delayOf(source: WatchSource): Int = Companion.delayOf(source)

    /**
     * The candidate of one execution, or null when what it needs could not be read (the item then keeps its state and the sweep says so).
     * A finished baseline execution and a settled one need no detail; a failure only reads the attempts (best effort, for its note);
     * a human wait reads the attempts, the open interactions and, when an attempt waits, its questions.
     */
    private fun candidateOf(
        ns: String,
        source: WatchSource,
        e: Execution,
        item: WorkItem?,
        delay: Int,
        firstSweep: Boolean,
        until: Instant,
        budget: Budget,
        warnings: MutableList<String>,
    ): Candidate? {
        val state = FactoryRunState.stateOf(e.status)
        var waits: List<FactoryWait> = emptyList()
        var failure: String? = null
        when {
            // An execution already tracked as waiting is read again even when its aggregate status now says `running`: another branch may
            // run while a question is still open, so only the details can clear it.
            state == RunState.Kind.RUNNING && (isWaiting(e) || item?.status == IncidentStatus.BLOCKED) -> {
                waits = waitsOf(ns, e, budget, warnings, statusSaysWaiting = isWaiting(e)) ?: return null
            }
            state == RunState.Kind.FAILURE -> failure = failureNote(ns, e, item, firstSweep, budget)
        }
        val waitsText = waits.joinToString("; ") { w -> "${w.kind} ${w.id}${w.stepId?.let { " (step $it)" }.orEmpty()}" }
        val message = "${if (e.kind == "run") "Run" else "Workflow"} ${e.id} (${e.type ?: "?"}): status ${e.status}" +
            (if (waitsText.isEmpty()) "" else ". Waiting: $waitsText") + (failure?.let { ". $it" }.orEmpty())
        return Candidate(
            fingerprint = fingerprintOf(ns, e),
            sourceId = source.id,
            sourceKind = kind,
            title = Scrubber.scrub(e.title.ifBlank { e.type ?: e.id }).take(200),
            count = 1,
            firstSeen = until,
            lastSeen = until,
            evidence = listOf(EvidenceSample(timestamp = until, service = null, status = e.status, message = Scrubber.scrub(message).take(EVIDENCE_MAX))),
            attributes = buildMap<String, Any?> {
                put(RunState.STATE, state.name)
                put(RunState.STATUS, e.status)
                put("status", e.status)
                put(FactoryRunState.KIND, e.kind)
                put(FactoryRunState.FACTORY_ID, e.id)
                e.type?.let { put(FactoryRunState.TYPE, it) }
                put("namespace", ns)
                e.ticket?.let { put("ticket", Scrubber.scrub(it)) }
                if (e.fragments.isNotEmpty()) put("fragments", e.fragments.size)
                put(FactoryRunState.WAITS, FactoryRunState.encode(waits))
                put(FactoryRunState.DELAY, delay)
                failure?.let { put(FactoryRunState.FAILURE_NOTE, Scrubber.scrub(it).take(300)) }
            },
            externalKey = e.id,
        )
    }

    /**
     * The human waits of an execution; null when they could not be read completely (nothing is then decided, the item keeps its state).
     * [statusSaysWaiting]: the list says it waits; only then is a wait of the status itself kept when no open question is found.
     */
    private fun waitsOf(ns: String, e: Execution, budget: Budget, warnings: MutableList<String>, statusSaysWaiting: Boolean): List<FactoryWait>? {
        val waits = ArrayList<FactoryWait>()
        if (e.kind == "run" && (e.status.equals("waiting_human_escalation", true) || e.escalation != null)) {
            val esc = e.escalation
            val id = esc?.escalationId?.let { "e:$it" } ?: "s:${e.id}"
            waits += FactoryWait(id, "escalation", null, esc?.openedAt, esc?.question ?: "the run waits for a human decision")
        }
        // A Run waits through its fragment(s); a workflow through itself.
        val targets = if (e.kind == "run") e.fragments.filter { it.status.equals("waiting_human", true) }.map { it.fragmentId } else listOf(e.id)
        // More waiting fragments than are read per execution: deciding from the first ones would clear the markers of the unseen ones.
        if (targets.size > MAX_WAITING_FRAGMENTS) {
            warnings += "${e.id}: ${targets.size} fragments wait for a human, more than the $MAX_WAITING_FRAGMENTS read per execution: its waits are not decided this sweep"
            return null
        }
        for (id in targets) {
            if (!budget.take()) {
                warnings += "${e.id}: details not read, at most ${props.maxDetailReads} execution(s) per sweep: its waits are not decided this sweep"
                return null
            }
            waits += detailsOf(ns, id, warnings) ?: return null
        }
        // Factory says it waits but nothing open was found: never silently clear it, keep a wait of the status itself.
        if (waits.isEmpty() && statusSaysWaiting) waits += FactoryWait("s:${e.id}", "status", null, null, "Factory reports it waits for a human, no open question was found")
        return waits
    }

    private fun detailsOf(ns: String, workflowId: String, warnings: MutableList<String>): List<FactoryWait>? = try {
        val attempts = factory.attempts(ns, workflowId)
        val interactions = factory.openInteractions(ns, workflowId)
        val waiting = attempts.items.filter { it.status.equals("waiting_human", true) }
        val questions = if (waiting.isEmpty()) FactoryRead<FactoryQuestion>(emptyList()) else factory.agentQuestions(ns, workflowId)
        // A partial snapshot is never used, whether or not it shows a wait: a wait missing from it would lose its first-observed date and its
        // "told" marker, and a wait found in it would be dated and told from an incomplete picture.
        val cut = listOfNotNull(
            "attempts".takeIf { attempts.truncated },
            "open human actions".takeIf { interactions.truncated },
            "AgentOS questions".takeIf { questions.truncated },
        )
        if (cut.isNotEmpty()) {
            warnings += "$workflowId: Factory cut the list of its ${cut.joinToString(" and ")}: its waits are not decided this sweep"
            null
        } else {
            waitsFrom(attempts.items, interactions.items, questions.items)
        }
    } catch (e: FactoryReadException) {
        warnings += "$workflowId: ${e.message?.take(160)}: its waits are not decided this sweep"
        null
    }

    private fun waitsFrom(attempts: List<FactoryAttempt>, interactions: List<FactoryQuestion>, questions: List<FactoryQuestion>): List<FactoryWait> {
        val waiting = attempts.filter { it.status.equals("waiting_human", true) }
        val byAttempt = attempts.associateBy { it.attemptId }
        val waits = LinkedHashMap<String, FactoryWait>()
        // An AgentOS question: its own id; its date is the one of the attempt that waits for the answer.
        questions.forEach { q ->
            waits["q:${q.id}"] = FactoryWait("q:${q.id}", q.kind, q.stepId, q.attemptId?.let { byAttempt[it] }?.waitingSince, q.prompt)
        }
        interactions.forEach { i ->
            waits["i:${i.id}"] = FactoryWait("i:${i.id}", i.kind, i.stepId, waiting.firstOrNull { it.stepId == i.stepId }?.waitingSince, i.prompt)
        }
        // An attempt that waits with no question nor interaction found: its own wait. A step blocked behind another is never one.
        val coveredAttempts = questions.mapNotNull { it.attemptId }.toSet()
        val coveredSteps = interactions.mapNotNull { it.stepId }.toSet()
        waiting.filter { it.attemptId !in coveredAttempts && it.stepId !in coveredSteps }.forEach { a ->
            // The id carries Factory's own waiting date: a new waiting interval of the same attempt is a new wait, not the one already told.
            val id = "a:${a.attemptId}" + (a.waitingSince?.let { "@$it" } ?: "")
            waits[id] = FactoryWait(id, "attempt", a.stepId, a.waitingSince, "step ${a.stepId} waits for a human")
        }
        return waits.values.toList()
    }

    /** Why an execution failed, as far as Factory says; best effort, the alert never depends on it. */
    private fun failureNote(ns: String, e: Execution, item: WorkItem?, firstSweep: Boolean, budget: Budget): String? {
        if (e.kind == "run") {
            val failed = e.fragments.lastOrNull { it.status.equals("failed", true) }
            return failed?.let { "Fragment ${it.flowType} (${it.fragmentId}) failed" }
                ?: "Factory's run API does not say why a run failed (selector or loop bound)"
        }
        if (firstSweep || RunState.notifiedOf(item?.attributes.orEmpty()).isNotEmpty() && item?.status?.open == false) return null
        if (!budget.take()) return "failure detail not read: at most ${props.maxDetailReads} execution(s) per sweep"
        return try {
            val failed = factory.attempts(ns, e.id).items.filter { it.status.equals("failed", true) || it.status.equals("indeterminate", true) }
                .maxByOrNull { it.attemptNumber }
            failed?.let { "Step ${it.stepId} failed${it.failureCode?.let { c -> " ($c)" }.orEmpty()}" }
        } catch (ex: FactoryReadException) {
            "failure detail not read: ${ex.message?.take(120)}"
        }
    }

    companion object {
        const val WAIT_DELAY = FactoryRunState.DELAY
        const val SOURCE_ID = "factory-executions"
        private val ALLOWED_DELAYS = FactoryRunState.ALLOWED_DELAYS
        private const val MAX_READ = 1000
        private const val MAX_WAITING_FRAGMENTS = 3
        private const val EVIDENCE_MAX = 2000

        /** The minutes a human wait lasts before it is reported: 5, 10 (default) or 15; anything else is refused, never rounded. */
        fun delayOf(source: WatchSource): Int {
            val raw = source.config[WAIT_DELAY] ?: return FactoryRunState.DEFAULT_DELAY_MINUTES
            val value = when (raw) {
                is Number -> raw.toInt().takeIf { raw.toDouble() == it.toDouble() }
                is String -> raw.trim().toIntOrNull()
                else -> null
            }
            require(value in ALLOWED_DELAYS) { "$WAIT_DELAY must be 5, 10 or 15 minutes, got: $raw" }
            return value!!
        }

        /** The only text a Factory executions source is inspected from: no address, nothing taken from data. */
        private val FACTORY_TEXT = Regex("^factory(\\s+(runs?|workflows?|executions?))?$", RegexOption.IGNORE_CASE)

        /** Fragment ids of a parent Run, as Factory names them: `<runId>__f<ordinal>`. */
        private val FRAGMENT_ID = Regex("__f\\d+$")
    }
}
