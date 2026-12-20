package io.whozoss.durable.pipeline

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.agentos.AgentOsDirectory
import io.whozoss.durable.agentos.AppConnections
import io.whozoss.durable.config.DurableProperties
import io.whozoss.durable.config.DurableSettingsService
import io.whozoss.durable.domain.DurableSettings
import io.whozoss.durable.domain.FailureResponse
import io.whozoss.durable.domain.FeedbackRouting
import io.whozoss.durable.domain.FeedbackRoutingMode
import io.whozoss.durable.domain.FeedbackRoutingState
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.SupervisorWakeup
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchMode
import io.whozoss.durable.factory.FactoryWorkflows
import io.whozoss.durable.judge.Judge
import io.whozoss.durable.store.IncidentRepository
import io.whozoss.durable.store.SweepRepository
import mu.KLogging
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant

/** [OK]: checked and fine. [MISSING]: checked and something must be done. [UNKNOWN]: could not be checked (yet). */
enum class CheckState { OK, MISSING, UNKNOWN }

/**
 * One line of the "Ready to run?" list. [label] says what was checked, in plain words; [fix] what to do when it is not OK; [copy] the exact text to
 * paste (configuration lines), when there is one.
 */
data class SetupCheck(
    val id: String,
    val state: CheckState,
    val label: String,
    val fix: String? = null,
    val copy: String? = null,
)

/** The setup of one watch against what really exists in AgentOS and Factory. [problems] counts the MISSING lines. */
data class SetupView(
    val watchId: String,
    val checks: List<SetupCheck>,
    val checkedAt: Instant,
) {
    val problems: Int get() = checks.count { it.state == CheckState.MISSING }
    val ready: Boolean get() = problems == 0
}

/** An AgentOS operation durable calls on [integration]; any one of [anyOf] is enough (the Jira search has two variants). */
data class ToolNeed(val integration: String, val anyOf: List<String>, val why: String)

/** An agent that must exist, by name, in [namespaceId]. */
data class AgentNeed(val role: String, val namespaceId: String, val name: String, val why: String)

/** What a watch needs to run, derived from its settings only: no call, no state. */
data class SetupNeeds(
    val tools: List<ToolNeed>,
    val agents: List<AgentNeed>,
    /** Factory workflow types the watch starts. */
    val workflows: List<String>,
    val judge: Boolean,
    /** The scheduler agent must be found (no agent config id set on the watch nor on the Admin page). */
    val schedulerDiscovery: Boolean,
    /** The watch reads a Slack channel: Slack's own refusals (scopes, invitation) are looked for in its recent errors. */
    val readsSlack: Boolean,
    val postsSlack: Boolean,
) {
    companion object {
        /** Every tool name below is the one durable's clients call: keep them in sync (RestJiraApi, GithubClient, SlackReader...). */
        fun of(
            watch: Watch,
            settings: DurableSettings,
            datadogLogsTool: String = "search_datadog_logs",
            /** False when the judge has its own endpoint and key (`DURABLE_JUDGE_BASE_URL`): no AgentOS integration is needed for it. */
            judgeViaAgentOs: Boolean = true,
        ): SetupNeeds {
            val kind = watch.origin?.kind ?: watch.sources.firstOrNull()?.kind ?: SourceKind.DATADOG_LOGS
            val actions = watch.actions
            val mode = actions.mode
            val tools = mutableListOf<ToolNeed>()
            val agents = mutableListOf<AgentNeed>()
            val workflows = mutableListOf<String>()
            var judge = false
            val jira = settings.jiraIntegration
            val github = settings.githubIntegration
            val slack = settings.slackIntegration
            fun tool(integration: String, why: String, vararg ops: String) {
                if (integration.isNotBlank()) tools += ToolNeed(integration.trim(), ops.toList(), why)
            }
            fun factoryRun(type: String, why: String) {
                tool(settings.factoryIntegration, "start the $why Factory run", "start_workflow")
                tool(settings.factoryIntegration, "follow the $why Factory run", "get_workflow")
                if (type.isNotBlank()) workflows += type.trim()
            }
            when (kind) {
                SourceKind.DATADOG_LOGS, SourceKind.KIBANA -> {
                    tool(settings.datadogIntegration, "read the logs", datadogLogsTool)
                    judge = true
                    if (mode != WatchMode.ALERT) tool(jira, "create the Jira ticket of a finding", "createIssue")
                    if (mode == WatchMode.FIX) factoryRun(actions.workflowType, "fix")
                }
                SourceKind.JIRA -> {
                    tool(jira, "read the tickets", "searchIssues", "searchAndReconsileIssuesUsingJql")
                    tool(jira, "read a ticket", "getIssue")
                    judge = watch.rules.readiness.enabled && mode != WatchMode.ALERT
                    if (mode != WatchMode.ALERT) tool(jira, "say on the ticket what it lacks", "addComment")
                    if (mode == WatchMode.FIX) {
                        factoryRun(actions.workflowType, "fix")
                        if (!actions.ticketTransitions.onStart.isNullOrBlank() || !actions.ticketTransitions.onPullRequest.isNullOrBlank()) {
                            tool(jira, "move the ticket", "getTransitions")
                            tool(jira, "move the ticket", "doTransition")
                        }
                    }
                }
                SourceKind.GITHUB_ISSUES -> {
                    tool(github, "read the issues", "searchIssues")
                    tool(github, "read an issue", "getIssue")
                    tool(github, "read an issue's comments", "listIssueComments")
                    judge = watch.rules.readiness.enabled && mode != WatchMode.ALERT
                    if (mode == WatchMode.FIX) factoryRun(actions.workflowType, "fix")
                }
                SourceKind.GITHUB_ACTIONS -> {
                    tool(github, "list the workflow runs", "listWorkflowRuns", "listWorkflowRunsForWorkflow")
                    tool(github, "read a run", "getWorkflowRun")
                    tool(github, "read a run's jobs", "listWorkflowRunJobs")
                }
                SourceKind.FACTORY_RUNS -> {
                    val analysis = actions.failureAnalysis
                    if (analysis.response != FailureResponse.ALERT_ONLY) {
                        val name = analysis.architectAgent?.trim().orEmpty().ifEmpty { settings.defaultArchitectAgent.trim() }
                        if (name.isNotEmpty()) agents += AgentNeed("architect", watch.namespaceId, name, "analyses a failed execution")
                    }
                    if (analysis.response == FailureResponse.DIAGNOSE_AND_TICKET) tool(jira, "create the ticket of a technical failure", "createIssue")
                }
                SourceKind.SLACK_CHANNEL -> {
                    tool(slack, "read the channel", "conversationsHistory")
                    judge = true
                    slackRouting(watch, settings, actions.feedbackRouting, tools, agents, ::factoryRun)
                }
                SourceKind.TESTRAIL -> Unit
            }
            val posts = !actions.slackChannel.isNullOrBlank()
            if (posts) tool(slack, "post the alerts in the channel", settings.slackTool.ifBlank { "postMessage" })
            if (judge && judgeViaAgentOs) tool(settings.judgeIntegration, "ask the judge", settings.judgeOperation.ifBlank { "askChat" })
            if (supervised(watch)) {
                val name = settings.supervisorAgent.trim().ifEmpty { settings.defaultArchitectAgent.trim() }
                val ns = settings.supervisorNamespaceId.trim().ifEmpty { watch.namespaceId }
                if (name.isNotEmpty()) agents += AgentNeed("supervisor", ns, name, "looks at the results of the watch")
            }
            return SetupNeeds(
                tools = tools.distinctBy { it.integration to it.anyOf },
                agents = agents,
                workflows = workflows.distinct(),
                judge = judge,
                schedulerDiscovery = watch.agentConfigId.isNullOrBlank() && settings.schedulerAgentConfigId.isBlank(),
                readsSlack = kind == SourceKind.SLACK_CHANNEL,
                postsSlack = posts,
            )
        }

        private fun slackRouting(
            watch: Watch,
            settings: DurableSettings,
            routing: FeedbackRouting,
            tools: MutableList<ToolNeed>,
            agents: MutableList<AgentNeed>,
            factoryRun: (String, String) -> Unit,
        ) {
            if (routing.mode == FeedbackRoutingMode.OFF) {
                if (routing.triagers.isNotEmpty()) tools += ToolNeed(settings.slackIntegration, listOf("conversationsReplies"), "read the triagers' reactions")
                return
            }
            val name = routing.architectAgent?.trim().orEmpty().ifEmpty { settings.defaultArchitectAgent.trim() }
            if (name.isNotEmpty()) agents += AgentNeed("architect", watch.namespaceId, name, "handles the evolutions and questions")
            val replies = routing.slackIntegration?.trim().orEmpty().ifEmpty { settings.slackIntegration }
            tools += ToolNeed(replies, listOf("conversationsReplies"), "read the message threads")
            if (routing.mode == FeedbackRoutingMode.ON) {
                tools += ToolNeed(replies, listOf(settings.slackTool.ifBlank { "postMessage" }), "answer in the thread")
                if (routing.ackReaction.isNotBlank()) tools += ToolNeed(replies, listOf("reactionsAdd"), "mark a message as read")
                factoryRun(routing.bugWorkflowType?.trim().orEmpty().ifEmpty { FeedbackRouting.DEFAULT_BUG_WORKFLOW }, "bug analysis")
            }
            routing.memoryIntegration?.trim()?.takeIf { it.isNotEmpty() }?.let { memory ->
                listOf("memory_search", "memory_read", "memory_save", "memory_update", "memory_invalidate").forEach {
                    tools += ToolNeed(memory, listOf(it), "remember the triagers' corrections")
                }
            }
        }

        /** The Supervisor agent is asked for something by this watch (more than the legacy wake-up on a Factory failure, for a watch without runs). */
        private fun supervised(watch: Watch): Boolean {
            val a = watch.actions
            return !a.supervisorInstructions.isNullOrBlank() ||
                a.supervisorWakeup == SupervisorWakeup.ON_ACTIVITY || a.supervisorWakeup == SupervisorWakeup.EVERY_SWEEP ||
                a.holdMultiReadyForSupervisor || a.mode == WatchMode.FIX
        }
    }
}

/**
 * "Ready to run?": compares what a watch needs ([SetupNeeds]) with what exists for its owner, without running anything: the AgentOS connections and
 * the tools granted to coday-durable, the agents, the Factory workflow types, the judge, and Slack's refusals seen at the last checks (Slack tells
 * a missing scope or invitation only when asked). Everything that cannot be asked is [CheckState.UNKNOWN], never a guess.
 */
@Service
class SetupCheckService(
    private val settings: DurableSettingsService,
    private val connections: AppConnections,
    private val directory: AgentOsDirectory,
    private val factory: FactoryWorkflows,
    private val judge: Judge,
    private val sweeps: SweepRepository,
    private val incidents: IncidentRepository,
    private val clock: Clock,
    properties: DurableProperties = DurableProperties(),
) {
    private val factoryMode = properties.factory.mode.trim().lowercase()
    private val logsTool = properties.datadog.logsTool
    private val judgeViaAgentOs = properties.judge.useAgentOs

    fun check(watch: Watch): SetupView {
        val configured = settings.current()
        val needs = SetupNeeds.of(watch, configured, logsTool, judgeViaAgentOs)
        val checks = buildList {
            addAll(toolChecks(watch, needs, configured))
            addAll(agentChecks(watch, needs))
            addAll(workflowChecks(needs))
            if (needs.judge) add(judgeCheck(configured))
            if (needs.readsSlack || needs.postsSlack) add(slackCheck(watch, configured))
        }
        return SetupView(watch.id, checks, clock.instant())
    }

    private fun toolChecks(watch: Watch, needs: SetupNeeds, configured: DurableSettings): List<SetupCheck> {
        if (needs.tools.isEmpty()) return emptyList()
        val statuses = try {
            connections.list(watch.namespaceId, watch.owner).let { node ->
                if (node.isArray) node.associate { it.path("integration").asText() to it } else null
            }
        } catch (e: Exception) {
            logger.info { "[Setup] connections of ${watch.namespaceId} not readable: ${e.message}" }
            null
        }
        return needs.tools.groupBy { it.integration }.map { (integration, wanted) ->
            val factoryFallback = integration == configured.factoryIntegration.trim() && factoryMode != "agentos"
            val absentFix = if (integration == configured.judgeIntegration.trim()) {
                "durable calls the judge through an AgentOS HTTP_API integration named $integration (operation `askChat`, on Requesty by default): " +
                    "an AgentOS model is not enough. Add durable/agentos-config/integrations/JEV.yaml (and its spec) to the namespace or the platform, " +
                    "with an Auth Setting JEV_API_KEY holding the Requesty key; or give durable its own endpoint and key (DURABLE_JUDGE_BASE_URL, DURABLE_JUDGE_API_KEY)."
            } else {
                "Add the $integration integration to the namespace in AgentOS."
            }
            integrationCheck(watch, integration, wanted, statuses, factoryFallback, absentFix)
        }
    }

    private fun integrationCheck(
        watch: Watch,
        integration: String,
        wanted: List<ToolNeed>,
        statuses: Map<String, JsonNode>?,
        factoryFallback: Boolean,
        absentFix: String,
    ): SetupCheck {
        val id = "integration:$integration"
        val why = wanted.map { it.why }.distinct().joinToString(", ")
        if (statuses == null) return SetupCheck(id, CheckState.UNKNOWN, "$integration ($why): AgentOS could not be asked")
        val status = statuses[integration]?.path("status")?.asText()
        val granted = if (status == null) emptySet() else grantedTools(watch, integration)
        val missing = if (granted == null) emptyList() else wanted.filter { need -> need.anyOf.none { it in granted } }
        val grantLines = missing.joinToString("\n") { "- ${integration}__${it.anyOf.first()}" }
        val grantFix = "Add these lines to the coday-durable tools in agentos.apps.registrations, then restart AgentOS " +
            "(the $integration integration of the namespace must also have these operations)."
        if (factoryFallback && (status == null || missing.isNotEmpty())) {
            return SetupCheck(id, CheckState.OK, "Factory ($why): through its direct address, $integration is not used through AgentOS")
        }
        return when {
            status == null ->
                SetupCheck(id, CheckState.MISSING, "$integration ($why): coday-durable is allowed none of its tools", grantFix, grantLines)
            status == "NOT_CONFIGURED" ->
                SetupCheck(id, CheckState.MISSING, "$integration ($why): no integration named $integration in this namespace", absentFix)
            status == "AUTHORIZATION_REQUIRED" ->
                SetupCheck(id, CheckState.MISSING, "$integration ($why): not connected for ${watch.owner ?: "the owner"}", "Connect it on the Connections page.")
            granted == null -> SetupCheck(id, CheckState.UNKNOWN, "$integration ($why): connected, the tools could not be listed")
            // AgentOS lists no tool both when none is granted and when the integration could not build its tools (spec unreadable, two spec
            // sources, host refused...): say both, and where AgentOS tells which.
            granted.isEmpty() -> SetupCheck(
                id, CheckState.MISSING, "$integration ($why): AgentOS offers coday-durable none of its tools",
                "Either the integration could not load its tools: AgentOS logs the reason on a line `HTTP_API integration '$integration': … no tools exposed` " +
                    "(often its OpenAPI document: set exactly one of URL, inline or file, and beware of two $integration integrations at two levels, which are merged). " +
                    "Or none is granted: $grantFix",
                grantLines,
            )
            missing.isNotEmpty() ->
                SetupCheck(id, CheckState.MISSING, "$integration ($why): ${missing.size} tool(s) not allowed", grantFix, grantLines)
            else -> SetupCheck(id, CheckState.OK, "$integration ($why)")
        }
    }

    /** Operation names of [integration] granted to coday-durable (prefix removed); empty when none is granted, null when unreadable. */
    private fun grantedTools(watch: Watch, integration: String): Set<String>? = try {
        connections.tools(watch.namespaceId, watch.owner, integration).let { node ->
            if (!node.isArray) null else node.map { it.path("name").asText().substringAfter("__") }.toSet()
        }
    } catch (e: io.whozoss.durable.agentos.AgentOsRefusal) {
        if (e.status == 403) emptySet() else null
    } catch (e: Exception) {
        null
    }

    private fun agentChecks(watch: Watch, needs: SetupNeeds): List<SetupCheck> {
        val byNamespace = mutableMapOf<String, List<String>>()
        fun names(ns: String) = byNamespace.getOrPut(ns) {
            try {
                directory.agents(ns, watch.owner).map { it.name }
            } catch (e: Exception) {
                emptyList()
            }
        }
        val checks = needs.agents.distinctBy { it.role to it.name }.map { need ->
            val found = names(need.namespaceId)
            val label = "Agent ${need.name} (${need.why})"
            when {
                found.isEmpty() -> SetupCheck("agent:${need.role}", CheckState.UNKNOWN, "$label: the agents of ${need.namespaceId} could not be listed")
                found.any { it.equals(need.name, ignoreCase = true) } -> SetupCheck("agent:${need.role}", CheckState.OK, label)
                else -> SetupCheck(
                    "agent:${need.role}", CheckState.MISSING, "$label: not found in ${need.namespaceId}",
                    "Deploy an agent named ${need.name} in that namespace, or pick an existing one in the watch settings.",
                )
            }
        }
        if (!needs.schedulerDiscovery) return checks
        val found = names(watch.namespaceId)
        val durablay = found.count { it.equals(SCHEDULER_AGENT, ignoreCase = true) }
        val scheduler = when {
            found.isEmpty() -> SetupCheck("agent:scheduler", CheckState.UNKNOWN, "Scheduler agent: the agents could not be listed")
            durablay == 1 -> SetupCheck("agent:scheduler", CheckState.OK, "Scheduler agent ($SCHEDULER_AGENT)")
            else -> SetupCheck(
                "agent:scheduler", CheckState.MISSING,
                "Scheduler agent: ${if (durablay == 0) "no" else "$durablay"} $SCHEDULER_AGENT agent${if (durablay > 1) "s" else ""} found",
                "Set the scheduler agent config id on the Admin page, or keep exactly one enabled $SCHEDULER_AGENT agent.",
            )
        }
        return checks + scheduler
    }

    private fun workflowChecks(needs: SetupNeeds): List<SetupCheck> {
        if (needs.workflows.isEmpty()) return emptyList()
        val known = try {
            factory.definitions().groupBy({ it.workflowType }, { it.version })
        } catch (e: Exception) {
            emptyMap()
        }
        // A watch may pin a version (`type@version`, as the start sends it); Factory lists the type and the version apart.
        return needs.workflows.map { type ->
            val name = type.substringBefore("@")
            val version = type.substringAfter("@", "").ifBlank { null }
            val versions = known[name]
            when {
                known.isEmpty() -> SetupCheck("workflow:$type", CheckState.UNKNOWN, "Factory workflow $type: Factory could not be asked")
                versions == null -> SetupCheck("workflow:$type", CheckState.MISSING, "Factory workflow $type: not registered in Factory", "Register the $name workflow in Factory, or pick another one.")
                version != null && version !in versions -> SetupCheck(
                    "workflow:$type", CheckState.MISSING,
                    "Factory workflow $type: version $version not registered (Factory has ${versions.distinct().joinToString()})",
                    "Pick a registered version in the watch settings, or register $version in Factory.",
                )
                else -> SetupCheck("workflow:$type", CheckState.OK, "Factory workflow $type")
            }
        }
    }

    private fun judgeCheck(configured: DurableSettings): SetupCheck =
        if (judge.enabled) {
            SetupCheck("judge", CheckState.OK, "Judge (${configured.judgeModel.ifBlank { "configured" }})")
        } else {
            SetupCheck("judge", CheckState.MISSING, "Judge: no model set, nothing is judged", "Pick the judge model on the Admin page.")
        }

    /** Slack says what it refuses only when asked: read the errors of the last checks and of the messages being answered. */
    private fun slackCheck(watch: Watch, configured: DurableSettings): SetupCheck {
        val recent = sweeps.findByWatch(watch.id, SLACK_SWEEPS)
        val errors = recent.flatMap { s -> listOfNotNull(s.error) + s.phases.mapNotNull { it.note } } +
            incidents.findByWatch(watch.id).mapNotNull { FeedbackRoutingState.of(it.attributes)?.lastError }
        val refusal = SLACK_REFUSALS.entries.firstOrNull { (code, _) -> errors.any { code in it } }
        val label = "Slack (${configured.slackIntegration}): the bot can ${if (watch.actions.slackChannel.isNullOrBlank()) "read" else "read and post"}"
        return when {
            refusal != null -> SetupCheck("slack", CheckState.MISSING, "Slack refused: ${refusal.key}", refusal.value)
            recent.isEmpty() -> SetupCheck("slack", CheckState.UNKNOWN, "$label: known after the first check")
            else -> SetupCheck("slack", CheckState.OK, label)
        }
    }

    companion object : KLogging() {
        const val SCHEDULER_AGENT = "Durablay"
        private const val SLACK_SWEEPS = 3

        /** Slack's error codes and what to do (same advice as SlackReader). */
        val SLACK_REFUSALS: Map<String, String> = linkedMapOf(
            "not_in_channel" to "Invite the bot in the channel: /invite @<bot>",
            "missing_scope" to "A Slack workspace admin must add the missing scope to the app (channels:history, groups:history for a private channel, chat:write, reactions:write).",
            "channel_not_found" to "Check the channel id; for a private channel, invite the bot first.",
            "invalid_auth" to "The SLACK_BOT_TOKEN Auth Setting is missing or refused: set it again in AgentOS.",
            "not_authed" to "The SLACK_BOT_TOKEN Auth Setting is missing or refused: set it again in AgentOS.",
        )
    }
}
