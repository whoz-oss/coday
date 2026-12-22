package io.whozoss.durable.pipeline

import com.fasterxml.jackson.annotation.JsonAlias
import io.whozoss.durable.agentos.AgentOsScheduler
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.datadog.DashboardInspection
import io.whozoss.durable.datadog.DatadogAccess
import io.whozoss.durable.datadog.DatadogLogsAdapter
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.FactoryScope
import io.whozoss.durable.domain.FailureAnalysis
import io.whozoss.durable.domain.FailureResponse
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchActions
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.domain.WatchRules
import io.whozoss.durable.domain.WatchSchedule
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.WatchStatus
import io.whozoss.durable.store.WatchRepository
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** What the cockpit sends to create or edit a watch. */
data class WatchInput(
    val name: String,
    val namespaceId: String,
    /** Kind of the sources: what [dashboard] is (and which adapter inspects it). */
    val kind: SourceKind = SourceKind.DATADOG_LOGS,
    /**
     * What was pasted: a Datadog dashboard id or URL; for Jira a filter URL, a dashboard URL or a JQL.
     * (Named `dashboard` since the first cockpit; `url` is accepted too.)
     */
    @param:JsonAlias("url") val dashboard: String = "",
    /** Source ids to watch; empty = every source of the pasted URL. Ignored when [sources] is given. */
    val sourceIds: List<String> = emptyList(),
    /**
     * The sources as edited in the cockpit (enabled, config such as `onlyMine`), usually the ones the inspect
     * returned. Empty = the inspected ones (create) or the current ones (update), filtered by [sourceIds].
     */
    val sources: List<WatchSource> = emptyList(),
    val schedule: WatchSchedule = WatchSchedule(),
    val rules: WatchRules = WatchRules(),
    val actions: WatchActions = WatchActions(),
    val agentConfigId: String? = null,
)

/**
 * Watches CRUD plus start / stop, which only drive the watch's AgentOS ScheduledPrompt
 * (coday-durable has no scheduler of its own). The sources of a pasted URL come from the adapter of the
 * watch's [SourceKind].
 */
@Service
class WatchService(
    private val watches: WatchRepository,
    private val adapters: SourceAdapters,
    private val scheduler: AgentOsScheduler,
    private val clock: Clock,
    properties: DurableProperties = DurableProperties(),
    private val settings: DurableSettingsService = DurableSettingsService(properties),
) {
    private fun inspectResult(kind: SourceKind?, url: String, namespaceId: String, owner: String?): InspectResult =
        adapters.resolve(kind, url).inspect(namespaceId, owner, url)

    /**
     * The namespace a source is READ in. Every kind reads with the connections of the watch's namespace, except a Factory executions
     * watch, which reads the Factory namespace it watches ([Watch.factoryNamespaceId]).
     */
    private fun readNamespace(kind: SourceKind?, namespaceId: String, factoryNamespaceId: String?): String =
        if (kind == SourceKind.FACTORY_RUNS) factoryNamespaceId?.trim()?.takeIf { it.isNotEmpty() } ?: namespaceId else namespaceId

    /**
     * Generic inspect: the pasted URL of any kind with an adapter. A null [kind] is detected from the URL; the
     * result's `origin.kind` is the kind actually used.
     */
    fun inspect(kind: SourceKind?, url: String, namespaceId: String, owner: String?): InspectResult =
        inspectResult(kind, url, namespaceId, owner)

    /** The kind a pasted text is of ([kind] when forced, else detected, else null), without reading anything. */
    fun kindOf(kind: SourceKind?, text: String): SourceKind? = kind ?: adapters.detect(text)?.kind

    /**
     * Old clients never sent a kind and so got the default DATADOG_LOGS: when the pasted text is not a Datadog one but
     * is recognised as another kind, that kind is used instead.
     */
    private fun withDetectedKind(input: WatchInput): WatchInput {
        // A Factory executions watch has nothing to paste: the configured Factory is read, the scope says which workstreams. Its stored text is only
        // the historical word, kept so that the origin of every Factory watch looks the same.
        if (input.kind == SourceKind.FACTORY_RUNS) return if (input.dashboard.isBlank()) input.copy(dashboard = FACTORY_WORD) else input
        if (input.kind != SourceKind.DATADOG_LOGS || adapters.find(SourceKind.DATADOG_LOGS)?.recognizes(input.dashboard) == true) return input
        val detected = adapters.detect(input.dashboard)?.kind ?: return input
        return input.copy(kind = detected)
    }

    /** The Datadog-only inspect of the first cockpit (`/datadog/inspect`), kept as it was. */
    fun inspect(dashboard: String, access: DatadogAccess): DashboardInspection {
        val result = inspectResult(SourceKind.DATADOG_LOGS, dashboard, access.namespaceId, access.owner)
        return DashboardInspection(
            dashboardId = result.origin.ref.orEmpty(),
            title = result.origin.title.orEmpty(),
            url = result.origin.url,
            sources = result.sources,
            ignoredWidgets = result.ignored,
        )
    }

    /**
     * The sources of a watch: the provided ones (enabled flag and config laid over what the inspection proposed for
     * the same id, whose title and query stay authoritative; an id the inspection does not know is kept as given),
     * else the inspected ones filtered by id. The kind is the watch's, the cursor the one already stored.
     */
    private fun sourcesOf(input: WatchInput, proposed: List<WatchSource>, known: Map<String, WatchSource> = emptyMap()): List<WatchSource> {
        val byId = proposed.associateBy { it.id } + known
        val chosen = if (input.sources.isNotEmpty()) {
            input.sources.map { given ->
                byId[given.id]?.let { base -> base.copy(enabled = given.enabled, config = base.config + given.config) }
                    ?: given.copy(kind = input.kind)
            }
        } else {
            proposed.map { it.copy(enabled = input.sourceIds.isEmpty() || it.id in input.sourceIds) }
        }
        return chosen.map { it.copy(kind = input.kind, cursor = known[it.id]?.cursor) }
    }

    /**
     * The watch [create] would store, built but NOT stored (id is blank): nothing is written, no ScheduledPrompt is
     * touched. [inspection] is the already-read source of the pasted URL (the agent preview reads it once and reuses it).
     */
    fun draft(request: WatchInput, owner: String?, inspection: InspectResult? = null): Watch {
        val input = withDetectedKind(request)
        validate(input)
        require(input.dashboard.isNotBlank()) { "dashboard (the pasted URL) is required" }
        val inspected = inspection ?: inspectResult(
            input.kind, input.dashboard, readNamespace(input.kind, input.namespaceId, input.actions.factoryNamespaceId), owner,
        )
        val now = clock.instant()
        val draft = draftOf(input, owner, inspected, now)
        // What the watch may read (a Factory workstream, a namespace of its owner) is checked now, not at the first sweep.
        verifyReadable(draft)
        return draft
    }

    fun create(request: WatchInput, owner: String?, inspection: InspectResult? = null): Watch =
        watches.save(draft(request, owner, inspection).copy(id = UUID.randomUUID().toString()))

    /**
     * Replaces the rules of a watch, nothing else: status, schedule, actions and sources are untouched, and the
     * ScheduledPrompt is not called (rules are read by the next sweep).
     */
    fun updateRules(id: String, rules: WatchRules): Watch {
        validateRules(rules)
        return watches.save(get(id).copy(rules = rules, updatedAt = clock.instant()))
    }

    /**
     * Replaces the Factory workflow type of a watch, nothing else: rules, schedule, sources and status are untouched.
     */
    fun updateWorkflowType(id: String, workflowType: String): Watch {
        val clean = workflowType.trim()
        require(clean.isNotEmpty()) { "workflowType is required" }
        val watch = get(id)
        return watches.save(watch.copy(actions = watch.actions.copy(workflowType = clean), updatedAt = clock.instant()))
    }

    /**
     * Replaces the Slack feedback settings of a watch ([WatchActions.feedbackRouting]), nothing else, cleaned and checked like the cockpit
     * does. The routing already under way on items is untouched: the next sweep reads the new settings.
     */
    fun updateFeedbackRouting(id: String, routing: io.whozoss.durable.domain.FeedbackRouting): Watch {
        val watch = get(id)
        val kind = watch.origin?.kind ?: watch.sources.firstOrNull()?.kind ?: SourceKind.DATADOG_LOGS
        val clean = cleanActions(watch.actions.copy(feedbackRouting = routing))
        feedbackRoutingInvalid(kind, clean.feedbackRouting)?.let { throw IllegalArgumentException(it) }
        val next = withLiveSince(watch.actions.feedbackRouting, clean.feedbackRouting)
        return watches.save(watch.copy(actions = watch.actions.copy(feedbackRouting = next), updatedAt = clock.instant()))
    }

    /**
     * "Go live" of a Slack feedback watch: from preview (or sorting only) to answering for real. Only the messages that arrive from now on are
     * answered; the ones previewed before stay previews ([FeedbackRouting.liveSince]).
     */
    fun goLive(id: String): Watch {
        val watch = get(id)
        val kind = watch.origin?.kind ?: watch.sources.firstOrNull()?.kind
        require(kind == SourceKind.SLACK_CHANNEL) { "Only a Slack feedback watch goes live" }
        return updateFeedbackRouting(id, watch.actions.feedbackRouting.copy(mode = io.whozoss.durable.domain.FeedbackRoutingMode.ON))
    }

    /** [FeedbackRouting.liveSince]: set when the routing turns ON, kept while it stays ON, cleared otherwise. */
    private fun withLiveSince(
        current: io.whozoss.durable.domain.FeedbackRouting,
        next: io.whozoss.durable.domain.FeedbackRouting,
    ): io.whozoss.durable.domain.FeedbackRouting = when {
        next.mode != io.whozoss.durable.domain.FeedbackRoutingMode.ON -> next.copy(liveSince = null)
        current.mode != io.whozoss.durable.domain.FeedbackRoutingMode.ON -> next.copy(liveSince = clock.instant().toString())
        else -> next.copy(liveSince = current.liveSince)
    }

    private fun draftOf(input: WatchInput, owner: String?, inspection: InspectResult, now: Instant): Watch {
        val sources = sourcesOf(input, inspection.sources)
        checkSources(input.kind, sources)
        return Watch(
            id = "",
            name = input.name.trim(),
            namespaceId = input.namespaceId,
            owner = owner,
            origin = inspection.origin,
            sources = sources,
            schedule = input.schedule,
            // A new watch starts with a baseline (the items already there are not treated: only read by the item
            // profiles) unless the input says otherwise. Not a Jira or GitHub issues one: whoever points a watch at a filter
            // expects the tickets already in it (the Ready ones, the unassigned issues) to be picked up, the baseline is then asked for explicitly.
            // Factory executions: the baseline is an explicit opt-in (false unless the input says true), like Jira and GitHub issues.
            rules = input.rules.copy(
                baseline = input.rules.baseline ?: (
                    input.kind != SourceKind.JIRA && input.kind != SourceKind.GITHUB_ISSUES && input.kind != SourceKind.FACTORY_RUNS
                    ),
            ),
            actions = cleanActions(input.actions),
            status = WatchStatus.PAUSED,
            agentConfigId = input.agentConfigId,
            createdAt = now,
            updatedAt = now,
        )
    }

    /** The options and query of every source are checked by the adapter of the kind (GitHub: scoped search, known options). */
    private fun checkSources(kind: SourceKind, sources: List<WatchSource>) {
        val adapter = adapters.find(kind) ?: return
        sources.forEach { adapter.validate(it) }
    }

    fun update(id: String, request: WatchInput): Watch {
        val input = withDetectedKind(request)
        validate(input)
        val current = get(id)
        val known = current.sources.associateBy { it.id }
        val fresh = if (originChanged(input, current)) {
            inspectResult(input.kind, input.dashboard, readNamespace(input.kind, input.namespaceId, input.actions.factoryNamespaceId), current.owner)
        } else {
            null
        }
        val sources = when {
            fresh != null -> sourcesOf(input, fresh.sources)
            input.sources.isNotEmpty() -> sourcesOf(input, current.sources, known)
            else -> current.sources.map { it.copy(enabled = input.sourceIds.isEmpty() || it.id in input.sourceIds) }
        }
        checkSources(input.kind, sources)
        val updated = current.copy(
            name = input.name.trim(),
            origin = fresh?.origin ?: current.origin,
            sources = sources,
            schedule = input.schedule,
            // An edit that does not mention the baseline keeps the one the watch has; an explicit value is honoured for every kind. For Factory
            // executions it never takes a baseline again of a namespace the watch already read (that is remembered by the source, see FactoryRunsAdapter).
            rules = input.rules.copy(baseline = input.rules.baseline ?: current.rules.baseline),
            actions = cleanActions(input.actions).let { it.copy(feedbackRouting = withLiveSince(current.actions.feedbackRouting, it.feedbackRouting)) },
            agentConfigId = input.agentConfigId,
            updatedAt = clock.instant(),
        )
        // Keep the AgentOS schedule in step (interval, days, prompt).
        verifyReadable(updated)
        if (updated.scheduledPromptId != null) scheduler.upsert(updated, enabled = updated.status == WatchStatus.ACTIVE)
        return watches.save(updated)
    }

    /** The pasted URL (or the kind) differs from the one the watch was built from. */
    private fun originChanged(input: WatchInput, current: Watch): Boolean {
        val origin = current.origin ?: return true
        if (origin.kind != input.kind) return true
        val pasted = input.dashboard.trim()
        // Nothing pasted (the cockpit only edits the sources): the origin stays.
        if (pasted.isEmpty()) return false
        return if (input.kind == SourceKind.DATADOG_LOGS) {
            runCatching { dashboardId(pasted) }.getOrNull() != origin.ref
        } else {
            pasted != origin.ref && pasted != origin.url
        }
    }

    /** Re-reads the dashboard: new widgets appear (disabled), cursors, choices and options of known ones are kept. */
    fun refreshSources(id: String): Watch {
        val current = get(id)
        val origin = current.origin
        val ref = origin?.ref ?: throw IllegalStateException("Watch ${current.name} has no dashboard to re-read")
        val fresh = inspectResult(origin.kind, ref, readNamespace(origin.kind, current.namespaceId, current.actions.factoryNamespaceId), current.owner)
        val known = current.sources.associateBy { it.id }
        val merged = fresh.sources.map { source ->
            known[source.id]?.let { source.copy(enabled = it.enabled, cursor = it.cursor, config = source.config + it.config) }
                ?: source.copy(enabled = false)
        }
        return watches.save(
            current.copy(
                sources = merged,
                origin = origin.copy(title = fresh.origin.title),
                updatedAt = clock.instant(),
            ),
        )
    }

    fun start(id: String): Watch {
        val watch = get(id)
        // A watch stored before (or outside) the checks of create / update is checked again before anything is scheduled.
        watch.sources.filter { it.enabled }.forEach { source ->
            unsupportedActionReason(source.kind, watch.actions.mode)?.let { throw IllegalArgumentException(it) }
            adapters.find(source.kind)?.validate(source)
        }
        // The failure analysis has required fields: a watch that lacks one is refused at start, never started half configured.
        val analysisKind = watch.sources.firstOrNull { it.enabled }?.kind
        if (analysisKind != null) failureAnalysisInvalid(analysisKind, watch.actions.failureAnalysis)?.let { throw IllegalArgumentException(it) }
        failureAnalysisMissing(analysisKind, watch.actions.failureAnalysis)?.let { throw IllegalArgumentException(it) }
        // What a watch of Factory executions may read is checked again at the start: a watch stored a while ago must not start on an access that is gone.
        verifyReadable(watch)
        val promptId = scheduler.upsert(watch, enabled = true)
        // upsert may have adopted a ScheduledPrompt the watch had lost track of: always enable the returned id (idempotent).
        scheduler.setEnabled(watch.copy(scheduledPromptId = promptId), true)
        return watches.save(watch.copy(scheduledPromptId = promptId, status = WatchStatus.ACTIVE, updatedAt = clock.instant()))
    }

    fun stop(id: String): Watch {
        val watch = get(id)
        scheduler.setEnabled(watch, false)
        return watches.save(watch.copy(status = WatchStatus.PAUSED, updatedAt = clock.instant()))
    }

    fun delete(id: String) {
        val watch = get(id)
        runCatching { scheduler.delete(watch) }
        watches.delete(id)
    }

    fun get(id: String): Watch = watches.findById(id) ?: throw NotFoundException("Watch $id not found")

    fun list(): List<Watch> = watches.findAll()

    /** A blank Factory destination is no destination: stored as null (the watch's namespace is used). Blank instructions are none. */
    private fun cleanActions(actions: WatchActions): WatchActions =
        actions.copy(
            factoryNamespaceId = actions.factoryNamespaceId?.trim()?.takeIf { it.isNotEmpty() },
            factoryWorkstream = actions.factoryWorkstream?.trim()?.takeIf { it.isNotEmpty() },
            supervisorInstructions = actions.supervisorInstructions?.trim()?.takeIf { it.isNotEmpty() },
            feedbackRouting = actions.feedbackRouting.let { r ->
                r.copy(
                    architectAgent = r.architectAgent?.trim()?.takeIf { it.isNotEmpty() },
                    jiraProjectKey = r.jiraProjectKey?.trim()?.uppercase()?.takeIf { it.isNotEmpty() },
                    slackIntegration = r.slackIntegration?.trim()?.takeIf { it.isNotEmpty() },
                    bugWorkflowType = r.bugWorkflowType?.trim()?.takeIf { it.isNotEmpty() },
                    triagers = r.triagers.map(::slackUserId).filter { it.isNotEmpty() }.distinct(),
                    ackReaction = r.ackReaction.trim().trim(':').lowercase(),
                    memoryIntegration = r.memoryIntegration?.trim()?.takeIf { it.isNotEmpty() },
                    instructions = r.instructions?.trim()?.takeIf { it.isNotEmpty() },
                    // Set by durable only, when the watch goes live ([withLiveSince]).
                    liveSince = null,
                )
            },
        )

    /** The adapter of each kind may check, with I/O, what the watch is about to read (the Factory executions adapter: its workstreams). */
    private fun verifyReadable(watch: Watch) {
        watch.sources.firstOrNull { it.enabled }?.kind?.let { adapters.find(it)?.verify(watch) }
    }

    private fun validate(input: WatchInput) {
        require(input.name.isNotBlank()) { "name is required" }
        require(input.namespaceId.isNotBlank()) { "namespaceId is required" }
        io.whozoss.durable.agentos.AgentOsClient.toAgentOsRecurrence(input.schedule.everyMinutes)
        validateRules(input.rules)
        unsupportedActionReason(input.kind, input.actions.mode)?.let { throw IllegalArgumentException(it) }
        failureAnalysisInvalid(input.kind, input.actions.failureAnalysis)?.let { throw IllegalArgumentException(it) }
        factoryScopeInvalid(input.kind, input.actions)?.let { throw IllegalArgumentException(it) }
        input.actions.supervisorInstructions?.trim()?.let {
            require(it.length <= io.whozoss.durable.domain.SUPERVISOR_INSTRUCTIONS_MAX) {
                "actions.supervisorInstructions: at most ${io.whozoss.durable.domain.SUPERVISOR_INSTRUCTIONS_MAX} characters (got ${it.length})"
            }
        }
        feedbackRoutingInvalid(input.kind, input.actions.feedbackRouting)?.let { throw IllegalArgumentException(it) }
        input.actions.factoryNamespaceId?.trim()?.takeIf { it.isNotEmpty() }?.let {
            require(UUID_FORMAT.matches(it)) { "actions.factoryNamespaceId must be a namespace id (UUID), got: $it" }
        }
    }

    private fun validateRules(rules: WatchRules) {
        require(rules.criticalScore in 0.0..1.0) { "rules.criticalScore must be between 0 and 1" }
        require(rules.minOccurrences >= 1) { "rules.minOccurrences must be >= 1" }
        rules.readiness.criteria.let { criteria ->
            require(criteria.all { it.id.isNotBlank() }) { "rules.readiness.criteria: every criterion needs an id" }
            require(criteria.map { it.id }.distinct().size == criteria.size) { "rules.readiness.criteria: ids must be unique" }
            require(!rules.readiness.enabled || criteria.isNotEmpty()) { "rules.readiness.criteria: at least one criterion is needed" }
        }
        rules.ignorePatterns.forEach { pattern ->
            require(runCatching { Regex(pattern) }.isSuccess) { "invalid ignore pattern: $pattern" }
        }
    }

    /**
     * What a watch with a failure analysis still lacks to run, or null: the architect agent (named on the watch or configured on the service) and,
     * for DIAGNOSE_AND_TICKET, the Jira project. Never guessed.
     */
    fun failureAnalysisMissing(kind: SourceKind?, failureAnalysis: FailureAnalysis): String? {
        if (kind != SourceKind.FACTORY_RUNS || failureAnalysis.response == FailureResponse.ALERT_ONLY) return null
        if (failureAnalysis.architectAgent.isNullOrBlank() && settings.current().defaultArchitectAgent.isBlank()) {
            return "The failure analysis needs an architect agent: set actions.failureAnalysis.architectAgent, or DURABLE_DIAGNOSIS_ARCHITECT_AGENT on the service."
        }
        if (failureAnalysis.response == FailureResponse.DIAGNOSE_AND_TICKET && failureAnalysis.jiraProjectKey.isNullOrBlank()) {
            return "The failure analysis creates a Jira ticket for a technical issue: set actions.failureAnalysis.jiraProjectKey (never guessed)."
        }
        return null
    }

    companion object {
        private val UUID_FORMAT = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        private val JIRA_PROJECT = Regex("^[A-Z][A-Z0-9_]+$")

        /** What the origin of a Factory executions watch holds as its pasted text: nobody types it any more. */
        const val FACTORY_WORD = "factory"

        /**
         * Why the Factory scope of [actions] is invalid for a source of [kind], or null. Only a Factory executions watch has a scope. A scope other than
         * [FactoryScope.NAMESPACE] reads workstreams (decided by the server for the owner), so it carries no namespace of its own; a watch with NO scope is
         * the legacy one-namespace watch and is accepted as it is.
         */
        fun factoryScopeInvalid(kind: SourceKind, actions: WatchActions): String? {
            val workstream = actions.factoryWorkstream?.trim().orEmpty()
            if (kind != SourceKind.FACTORY_RUNS) {
                return if (actions.factoryScope != null || workstream.isNotEmpty()) "actions.factoryScope and factoryWorkstream are only for FACTORY_RUNS, not $kind" else null
            }
            return when (actions.factoryScope) {
                FactoryScope.WORKSTREAM -> when {
                    workstream.isEmpty() -> "actions.factoryWorkstream is required when factoryScope is WORKSTREAM (a workstream id, name or namespace id)"
                    !actions.factoryNamespaceId.isNullOrBlank() -> "actions.factoryNamespaceId is not used when factoryScope is WORKSTREAM: name the workstream"
                    else -> null
                }
                FactoryScope.ALL -> when {
                    workstream.isNotEmpty() -> "actions.factoryWorkstream is only for factoryScope WORKSTREAM: ALL reads every workstream you may read"
                    !actions.factoryNamespaceId.isNullOrBlank() -> "actions.factoryNamespaceId is not used when factoryScope is ALL"
                    else -> null
                }
                FactoryScope.NAMESPACE, null ->
                    if (workstream.isNotEmpty()) "actions.factoryWorkstream is only for factoryScope WORKSTREAM" else null
            }
        }

        /** An agent is addressed in a case as `@name`, and AgentOS reads a mention as `[\w-]+`: a dot or a space would silently address another agent. */
        val AGENT_NAME = Regex("^[A-Za-z0-9_][A-Za-z0-9_-]{0,63}$")

        /**
         * Why the failure analysis of [failureAnalysis] is invalid for a source of [kind], or null. Only a Factory executions watch can have one, and
         * its fields must have the shape the service relies on. Required-ness is [failureAnalysisMissing], checked at start.
         */
        fun failureAnalysisInvalid(kind: SourceKind, failureAnalysis: FailureAnalysis): String? {
            if (failureAnalysis.response != FailureResponse.ALERT_ONLY && kind != SourceKind.FACTORY_RUNS) {
                return "actions.failureAnalysis.response ${failureAnalysis.response} is only supported for FACTORY_RUNS: $kind keeps its own actions."
            }
            failureAnalysis.architectAgent?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (!AGENT_NAME.matches(it)) return "actions.failureAnalysis.architectAgent must be an agent name (letters, digits, _ and -), got: $it"
            }
            failureAnalysis.jiraProjectKey?.trim()?.takeIf { it.isNotEmpty() }?.let {
                if (!JIRA_PROJECT.matches(it)) return "actions.failureAnalysis.jiraProjectKey must look like ABC, got: $it"
            }
            return null
        }

        /**
         * Why [mode] cannot be used with a source of [kind], or null. GitHub Actions is alert-only (a CI run gets no Jira ticket, no
         * Factory run, no rerun, no cancel). GitHub issues support ALERT and FIX (the Factory run is given a `GH-<number>` ticket key,
         * see [EvidenceBrief.factoryTicketKey]) but never TICKET: coday-durable never creates a Jira ticket for an issue, it already is the
         * ticket. Nothing is silently accepted and degraded: the watch is refused.
         */
        fun unsupportedActionReason(kind: SourceKind, mode: WatchMode): String? = when {
            kind == SourceKind.SLACK_CHANNEL && mode != WatchMode.ALERT ->
                "Mode $mode is not supported for SLACK_CHANNEL: only ALERT. What happens to a triaged message is set by the feedback routing " +
                    "(Off / Simulate / On), not by the mode. Use mode ALERT."
            kind.alertOnly && mode != WatchMode.ALERT ->
                "Mode $mode is not supported for $kind: only ALERT (Slack only). coday-durable never creates a Jira ticket, starts a Factory run, " +
                    "reruns, retries, answers or cancels anything for what this kind watches. Use mode ALERT."
            kind == SourceKind.GITHUB_ISSUES && mode == WatchMode.TICKET ->
                "Mode TICKET is not supported for GITHUB_ISSUES: use ALERT (Slack only) or FIX (Slack + Factory workflow)."
            else -> null
        }

        /** What is wrong with the feedback routing of a watch, or null. Only a Slack feedback watch may turn it on. Pure. */
        fun feedbackRoutingInvalid(kind: SourceKind, routing: io.whozoss.durable.domain.FeedbackRouting): String? = when {
            routing.mode != io.whozoss.durable.domain.FeedbackRoutingMode.OFF && kind != SourceKind.SLACK_CHANNEL ->
                "actions.feedbackRouting is only for a SLACK_CHANNEL watch"
            routing.maxPerDay !in 0..MAX_FEEDBACK_PER_DAY -> "actions.feedbackRouting.maxPerDay must be between 0 and $MAX_FEEDBACK_PER_DAY"
            routing.jiraProjectKey?.trim()?.takeIf { it.isNotEmpty() }?.let { !JIRA_PROJECT.matches(it.uppercase()) } == true ->
                "actions.feedbackRouting.jiraProjectKey must be a Jira project key (ABC), got: ${routing.jiraProjectKey}"
            listOfNotNull(routing.architectAgent, routing.slackIntegration, routing.bugWorkflowType, routing.memoryIntegration).any { it.length > 100 } ->
                "actions.feedbackRouting: names are at most 100 characters"
            routing.triagers.isNotEmpty() && kind != SourceKind.SLACK_CHANNEL -> "actions.feedbackRouting.triagers is only for a SLACK_CHANNEL watch"
            routing.triagers.size > MAX_TRIAGERS -> "actions.feedbackRouting.triagers: at most $MAX_TRIAGERS people"
            routing.triagers.map(::slackUserId).firstOrNull { !SLACK_USER.matches(it) } != null ->
                "actions.feedbackRouting.triagers are Slack user ids (U0123ABCD: profile, ⋮, Copy member ID), got: " +
                    routing.triagers.first { !SLACK_USER.matches(slackUserId(it)) }.take(40)
            routing.holdMinutes !in 0..MAX_HOLD_MINUTES -> "actions.feedbackRouting.holdMinutes must be between 0 and $MAX_HOLD_MINUTES"
            routing.ackReaction.trim().trim(':').let { it.isNotEmpty() && !EMOJI.matches(it.lowercase()) } ->
                "actions.feedbackRouting.ackReaction is an emoji name like eyes (or empty for none), got: ${routing.ackReaction.take(40)}"
            routing.infoWaitHours !in 1..MAX_INFO_WAIT_HOURS -> "actions.feedbackRouting.infoWaitHours must be between 1 and $MAX_INFO_WAIT_HOURS"
            (routing.instructions?.trim()?.length ?: 0) > io.whozoss.durable.domain.FeedbackRouting.INSTRUCTIONS_MAX ->
                "actions.feedbackRouting.instructions: at most ${io.whozoss.durable.domain.FeedbackRouting.INSTRUCTIONS_MAX} characters"
            else -> null
        }

        /** A Slack user id as pasted: `U0123ABCD`, `@U0123ABCD` or `<@U0123ABCD>`. Pure. */
        fun slackUserId(input: String): String = input.trim().removePrefix("<").removeSuffix(">").removePrefix("@").trim().uppercase()

        private val SLACK_USER = Regex("^[UW][A-Z0-9]{2,20}$")
        private val EMOJI = Regex("^[a-z0-9_+'-]{1,50}$")
        const val MAX_TRIAGERS = 30
        const val MAX_HOLD_MINUTES = 1440
        const val MAX_INFO_WAIT_HOURS = 336

        const val MAX_FEEDBACK_PER_DAY = 500

        fun dashboardId(input: String): String = DatadogLogsAdapter.dashboardId(input)
    }
}

