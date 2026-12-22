package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.time.DayOfWeek
import java.time.Instant

/** Whether a watch's ScheduledPrompt fires. */
enum class WatchStatus { ACTIVE, PAUSED }

/** A recurring watch sweeps forever; a finite one ends when its sources are exhausted (not used yet). */
enum class WatchLifecycle { RECURRING, FINITE }

/** What a watch does with a critical incident. */
enum class WatchMode {
    /** Slack alert only. */
    ALERT,

    /** Slack alert + Jira ticket (created by the agent). */
    TICKET,

    /** Slack alert + Jira ticket + Factory bug-fix workflow for code-fixable incidents. */
    FIX,
}

/**
 * A surveillance: the sources of a dashboard (today a Datadog dashboard whose log widgets are the
 * sources), swept on an interval.
 *
 * The schedule lives in AgentOS (one ScheduledPrompt per watch, [scheduledPromptId]); coday-durable
 * only creates, updates, enables and disables it.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class Watch(
    val id: String,
    val name: String,
    val namespaceId: String,
    /** Identity of the creator, forwarded to AgentOS in `auth` mode. */
    val owner: String? = null,
    /** Where the sources came from. Read from the former `dashboard` field of stored watches. */
    @param:JsonAlias("dashboard") val origin: WatchOrigin? = null,
    val sources: List<WatchSource> = emptyList(),
    val schedule: WatchSchedule = WatchSchedule(),
    val rules: WatchRules = WatchRules(),
    val actions: WatchActions = WatchActions(),
    val lifecycle: WatchLifecycle = WatchLifecycle.RECURRING,
    val status: WatchStatus = WatchStatus.PAUSED,
    val scheduledPromptId: String? = null,
    /** Overrides `durable.agentos.agent-config-id` for this watch. */
    val agentConfigId: String? = null,
    val createdAt: Instant,
    val updatedAt: Instant,
    val lastSweepAt: Instant? = null,
) {
    /**
     * The former `dashboard` field, still written for a Datadog origin: the cockpit reads it. (Reading it
     * back is the `origin` alias above; both carry the same data.)
     */
    @get:JsonAnyGetter
    val legacyFields: Map<String, Any?>
        get() {
            val o = origin
            val ref = o?.ref
            return if (o != null && ref != null && o.kind == SourceKind.DATADOG_LOGS) {
                mapOf("dashboard" to DashboardTarget(ref, o.title, o.url))
            } else {
                emptyMap()
            }
        }
}

/**
 * The namespace of the watch's Factory runs (`start_workflow`, `get_workflow`): the one rule, used everywhere.
 * Everything else (ScheduledPrompt, AgentOS tool calls, Jira / Datadog connections) stays on [Watch.namespaceId].
 */
val Watch.factoryNamespaceId: String
    get() = actions.factoryNamespaceId?.trim()?.takeIf { it.isNotEmpty() } ?: namespaceId

/** The URL pasted in the cockpit, by kind: for Datadog, [ref] is the dashboard id. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class WatchOrigin(
    val kind: SourceKind = SourceKind.DATADOG_LOGS,
    @param:JsonAlias("dashboardId") val ref: String? = null,
    val title: String? = null,
    val url: String? = null,
)

/** The former shape of a watch's dashboard, kept as the cockpit's view of a Datadog origin. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class DashboardTarget(
    val dashboardId: String,
    val title: String? = null,
    val url: String? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WatchSchedule(
    val everyMinutes: Int = 15,
    /** Empty = every day. */
    val days: List<DayOfWeek> = emptyList(),
)

/** Deterministic rules applied before the judge sees anything. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class WatchRules(
    /** A group needs at least this many occurrences in the window... */
    val minOccurrences: Int = 5,
    /** ...unless its service is critical, where one occurrence is enough. */
    val criticalServices: List<String> = emptyList(),
    /**
     * Log statuses considered at all (Datadog). For tickets and issues: the item statuses kept, case-insensitive, empty =
     * every status (the list below is the log default and is not read as a ticket filter).
     */
    val statuses: List<String> = listOf("error", "critical", "alert", "emergency"),
    /** Regexes on the normalized message: matching groups are dropped as noise. */
    val ignorePatterns: List<String> = emptyList(),
    /** Judge criticality score (0..1) from which an incident is critical. */
    val criticalScore: Double = 0.7,
    /** Jira tickets (profile TICKET): is the ticket complete enough for an automated fix? */
    val readiness: ReadinessRules = ReadinessRules(),
    /**
     * Jira tickets: the tickets already in the source at the first sweep are recorded as BASELINE and never treated.
     * Null = never set (a watch stored before baselines existed): behaves as false. WatchService.create sets it to true
     * (false for Jira, GitHub issues and Factory executions) unless the input says otherwise; read it through [baselineEnabled]. Ignored when [statuses] names
     * the ticket statuses to take.
     *
     * Factory executions (explicit opt-in, never the default): the FAILED executions a namespace lists at its FIRST successful read are recorded as BASELINE
     * history, permanently silent (see `FactoryRunsAdapter`). Which namespaces were read is remembered in the cursor of the source, not here, so
     * turning this on later never takes a baseline again of what the watch already read.
     */
    val baseline: Boolean? = null,
) {
    @get:JsonIgnore
    val baselineEnabled: Boolean get() = baseline == true
}

/**
 * One thing a ticket must tell for the bug to be fixed without asking anybody: the readiness judge looks for it
 * in the ticket. [description] is shown as is in the Jira comment that asks for it (the watch's data, in the language
 * of its readers).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ReadinessCriterion(
    val id: String,
    val description: String = "",
    /** A ticket is READY when every required criterion is present; an optional one is only asked for in passing. */
    val required: Boolean = true,
)

/** The readiness analysis of a watch of Jira tickets; a watch stored before it existed reads the defaults. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class ReadinessRules(
    val enabled: Boolean = true,
    val criteria: List<ReadinessCriterion> = DEFAULT_READINESS_CRITERIA,
)

/**
 * The criteria of a bug ticket, by default (ids are referenced by the judge and the stored verdicts: keep them). The
 * descriptions are in French and start in lowercase: they are listed as is in the Jira comment and the Slack message.
 */
val DEFAULT_READINESS_CRITERIA: List<ReadinessCriterion> = listOf(
    ReadinessCriterion(
        "symptom",
        "le comportement constaté, décrit concrètement (message d'erreur, écran, résultat obtenu)",
        required = true,
    ),
    ReadinessCriterion(
        "reproduction",
        "les étapes de reproduction, ou une occurrence précise (date, identifiant, URL, compte ou tenant)",
        required = true,
    ),
    ReadinessCriterion(
        "location",
        "la zone concernée : écran, fonctionnalité, endpoint ou service",
        required = true,
    ),
    ReadinessCriterion("expected", "le comportement attendu", required = false),
    ReadinessCriterion("environment", "l'environnement : version, navigateur…", required = false),
)

/**
 * Jira transitions applied by coday-durable to the item's ticket (a transition name OR a target status name,
 * matched case-insensitively): when its workflow starts, and when its pull request is open.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class TicketTransitions(
    val onStart: String? = null,
    val onPullRequest: String? = null,
)

/**
 * What a watch of Factory executions does when an execution FAILED (only `FACTORY_RUNS` supports anything but [ALERT_ONLY]).
 * Explicit and off by default: a watch stored before this field existed reads [ALERT_ONLY] and never gains an analysis or a Jira write.
 */
enum class FailureResponse {
    /** The plain Slack alert of a failure (the historical behaviour). */
    ALERT_ONLY,

    /** An architect agent analyses the failure, then Slack gets its summary. No Jira write. */
    DIAGNOSE,

    /** As [DIAGNOSE], and a Jira ticket is created, once per failure, ONLY when the architect finds a technical issue. */
    DIAGNOSE_AND_TICKET,
}

/**
 * The failure analysis of a watch of Factory executions. [architectAgent] is the name of a (read-only) agent deployed to the watch owner in the
 * watch's namespace; [jiraProjectKey] is where the technical tickets go (mode [FailureResponse.DIAGNOSE_AND_TICKET] only). Both are required
 * by their mode: a missing one is listed by the steering preview and refuses the start, it is never guessed.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class FailureAnalysis(
    val response: FailureResponse = FailureResponse.ALERT_ONLY,
    val architectAgent: String? = null,
    val jiraProjectKey: String? = null,
)

/**
 * What a watch of Factory executions reads (only `FACTORY_RUNS` has one). The Factory it reads is always the configured one: nobody gives an address.
 * - [NAMESPACE]: ONE Factory namespace, [Watch.factoryNamespaceId]. What every watch stored before the scope existed reads (see [effectiveFactoryScope]).
 * - [WORKSTREAM]: the one Factory workstream named in [WatchActions.factoryWorkstream] (its id, its name or its namespace id), through its namespace.
 * - [ALL]: every Factory workstream the watch OWNER may read. Which ones is decided by the server, namespace by namespace, at every sweep
 *   (`FactoryScopes`): the configured Factory credential only lists them, it never authorizes anybody.
 */
/**
 * When the Supervisor agent is automatically woken up on scheduled sweeps (`SweepTrigger.AGENT`).
 * - [ON_FAILURE]: only when a Factory workflow fails (legacy default for existing watches).
 * - [ON_ACTIVITY]: after a scheduled sweep that brought something new since the supervisor's last wakeup: a new item, an action planned,
 *   a followed item that changed (status, run, PR, hold), tickets to order. A sweep with nothing new never wakes it, even while items stay
 *   open (an item sitting in review is not news twice). 0 LLM calls when quiet.
 * - [EVERY_SWEEP]: after every scheduled sweep, even when nothing changed.
 */
enum class SupervisorWakeup { ON_FAILURE, ON_ACTIVITY, EVERY_SWEEP }

enum class FactoryScope { NAMESPACE, WORKSTREAM, ALL }

@JsonIgnoreProperties(ignoreUnknown = true)
data class WatchActions(
    val mode: WatchMode = WatchMode.ALERT,
    val jiraProjectKey: String? = null,
    val slackChannel: String? = null,
    /** Slack id of the user mentioned (`<@id>`) in the pull request message. */
    val notifyUser: String? = null,
    val ticketTransitions: TicketTransitions = TicketTransitions(),
    /** Factory workflow type started for code-fixable incidents. */
    val workflowType: String = "bug-fix",
    /**
     * Namespace the Factory runs are created in (it needs a Git repository, the Bug* agents and a mapped Factory
     * workstream). Null or blank = the watch's namespace; read it through [Watch.factoryNamespaceId].
     */
    val factoryNamespaceId: String? = null,
    val maxWorkflowsPerSweep: Int = 2,
    val maxWorkflowsPerDay: Int = 5,
    /** More critical incidents than this in one sweep = storm: alert only, no ticket, no workflow. */
    val stormThreshold: Int = 10,
    /** Factory executions only: what a failed execution triggers beyond the plain alert (default: nothing, see [FailureResponse]). */
    val failureAnalysis: FailureAnalysis = FailureAnalysis(),
    /**
     * Factory executions only. Null = a watch stored before the scope existed: it keeps reading its ONE namespace ([factoryNamespaceId], else the
     * watch's own), never silently more. New watches (cockpit, steering) always set it explicitly. Read it through [effectiveFactoryScope].
     */
    val factoryScope: FactoryScope? = null,
    /** Factory executions, scope [FactoryScope.WORKSTREAM] only: the workstream (id, name or namespace id as Factory lists it). */
    val factoryWorkstream: String? = null,
    /**
     * When the Supervisor agent wakes up automatically on scheduled sweeps. Null on watches stored before this field
     * existed reads [SupervisorWakeup.ON_FAILURE] (see [effectiveSupervisorWakeup]).
     */
    val supervisorWakeup: SupervisorWakeup? = null,
    /**
     * Mode FIX: when true and 2 or more unsequenced Ready items would start in the same sweep, hold them in a
     * supervisor batch-ordering hold instead of launching immediately, and let the Supervisor agent order/release them.
     */
    val holdMultiReadyForSupervisor: Boolean = false,
    /**
     * What the watch owner wants the Supervisor agent to do with this watch's results (e.g. "group the tickets of the same component",
     * "never relaunch on Friday afternoon, ask me"), at most [SUPERVISOR_INSTRUCTIONS_MAX] characters. Added to the messages durable posts to
     * the supervisor about this watch (sweep review, failed run), after the facts and before the rules decided in code: it guides the agent's
     * choices, it never lifts a safety rule nor a decision durable made. Set in the cockpit only: the steering tools the supervisor uses
     * cannot change it (an agent does not rewrite its own instructions).
     */
    val supervisorInstructions: String? = null,
    /** What a watch of a Slack feedback channel does with a triaged message (only `SLACK_CHANNEL` uses it); off by default. */
    val feedbackRouting: FeedbackRouting = FeedbackRouting(),
)

/** Upper bound of [WatchActions.supervisorInstructions]. */
const val SUPERVISOR_INSTRUCTIONS_MAX = 1500

/** Effective supervisor wakeup policy (null = legacy [SupervisorWakeup.ON_FAILURE]). */
val WatchActions.effectiveSupervisorWakeup: SupervisorWakeup
    get() = supervisorWakeup ?: SupervisorWakeup.ON_FAILURE

/** The scope a watch reads: what it stored, or, for a watch stored before the scope existed, its single namespace. */
val WatchActions.effectiveFactoryScope: FactoryScope
    get() = factoryScope ?: FactoryScope.NAMESPACE
