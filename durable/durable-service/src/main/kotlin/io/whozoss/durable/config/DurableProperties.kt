package io.whozoss.durable.config

import org.springframework.boot.context.properties.ConfigurationProperties

/** All coday-durable settings, bound from `durable.*` (see application.yml for the env vars). */
@ConfigurationProperties(prefix = "durable")
data class DurableProperties(
    val persistence: Persistence = Persistence(),
    val datadog: Datadog = Datadog(),
    val judge: Judge = Judge(),
    val slack: Slack = Slack(),
    val agentos: AgentOs = AgentOs(),
    val factory: Factory = Factory(),
    val security: Security = Security(),
    val sweep: Sweep = Sweep(),
    val jira: Jira = Jira(),
    val github: Github = Github(),
    val diagnosis: Diagnosis = Diagnosis(),
    val supervisor: Supervisor = Supervisor(),
    val activity: Activity = Activity(),
) {
    /**
     * The activity records (docs/activity-metrics-design.md): one frozen record per finished Factory execution, written at the end of a sweep.
     * [digestChannel]: the Slack channel of the weekly digest; blank = the digest can be previewed but is never sent.
     */
    data class Activity(
        val enabled: Boolean = true,
        /** Executions recorded at most per sweep (each costs a few Factory reads); the others are recorded by the next sweeps. */
        val maxRecordsPerSweep: Int = 10,
        /** Pull requests read in GitHub at most per sweep (3 calls each), to follow the PRs of recorded runs until they close. */
        val maxPullRequestReadsPerSweep: Int = 10,
        /** An open PR is read again at most this often. */
        val pullRequestRecheckMinutes: Long = 60,
        val digestChannel: String = "",
    )

    /**
     * The supervisor of the Factory runs (sequencing of ready items, the Agent drawer of the cockpit). Everything it decides is done in code; an agent is
     * only something to talk to from the drawer.
     */
    data class Supervisor(
        /** Name of the AgentOS agent the drawer talks to (a read-only agent of the watch namespace). Blank = the architect agent, else none: commands only. */
        val agent: String = "",
        /** Dedicated AgentOS namespace UUID where the supervisor's Case lives, so it never mixes with project namespaces. Blank = the watch's namespace. */
        val namespaceId: String = "",
        val rotation: Rotation = Rotation(),
    )

    /**
     * Renewal of the supervisor's AgentOS case when its context grows (a new sub-case, the old ones stay readable). The decision is read from the
     * `contextTokens` / `contextWindow` of the last `AgentFinishedEvent`; [fallbackMaxEvents] only applies when no case event carries those metrics.
     */
    data class Rotation(
        /** Fraction of the model context window from which the case is renewed. 0 (or less) disables the renewal. */
        val contextRatio: Double = 0.6,
        /** Only when the case has no context metrics: renewal from this many events (capped at 3/4 of what AgentOS lets us read, 2000). 0 disables it. */
        val fallbackMaxEvents: Int = 1000,
        /** Budget (characters) of the open items section of the handoff. */
        val briefItemsChars: Int = 2500,
        /** Budget (characters) of the verbatim human excerpts of the handoff. */
        val briefHumanChars: Int = 2500,
    )

    data class Persistence(
        /** `embedded-neo4j` (default, in-process engine) or `neo4j` (standalone, configure spring.neo4j.*). */
        val mode: String = "embedded-neo4j",
        val dataDir: String = "data/",
        val embeddedBoltHost: String = "localhost",
        val embeddedBoltPort: Int = 0,
        val embeddedTransactionTimeoutSeconds: Long = 30,
    )

    data class Datadog(
        /** Datadog site, e.g. `datadoghq.com` or `datadoghq.eu`. */
        val site: String = "datadoghq.com",
        /** API base URL override (proxy, tests); blank = `https://api.<site>`. */
        val apiUrl: String = "",
        /** Kept only for source compatibility; durable always routes Datadog through AgentOS. */
        val apiKey: String = "",
        val appKey: String = "",
        val timeoutSeconds: Long = 30,
        /**
         * `auto` (default): the REST API when both keys are set, else AgentOS. `api`: coday-durable's own
         * keys. `agentos`: the namespace's Datadog MCP integration in AgentOS, with the watch owner's
         * stored OAuth connection (app tool calls).
         */
        val mode: String = "auto",
        /** Name of the Datadog MCP integration in the AgentOS namespace. */
        val integration: String = "DATADOG",
        val logsTool: String = "search_datadog_logs",
        val dashboardTool: String = "get_datadog_dashboard",
        /** Max events asked per MCP log search call. */
        val mcpPageSize: Int = 200,
    ) {
        val configured: Boolean get() = false
        val useApi: Boolean get() = false
        val baseUrl: String get() = apiUrl.trimEnd('/').ifBlank { "https://api.$site" }
    }

    /** The judge: jev (default) or any OpenAI-compatible chat model. */
    data class Judge(
        val provider: String = "jev",
        val baseUrl: String = "",
        val apiKey: String = "",
        /** `jev` (TypeSafe System One, pi-durable's judge) or `openai` (generic chat completions). */
        /**
         * jev: the full endpoint URL, `https://api.typesafe.ai/v1/systemone` or a gateway's
         * `.../chat/completions` (Requesty). openai: the base URL including `/v1`.
         */
        val model: String = "typesafe/jev-1.14.0",
        val timeoutSeconds: Long = 30,
        /** USD per million input / output tokens, to price every call in the ledger. */
        val inputUsdPerMillion: Double = 0.0,
        val outputUsdPerMillion: Double = 0.0,
        /** Hard cap on judge calls per sweep; past it the remaining groups are judged by rules only. */
        val maxCallsPerSweep: Int = 60,
        /**
         * jev only. `auto` (default): coday-durable's own endpoint and key when [baseUrl] and [apiKey] are set, else the AgentOS `JEV`
         * integration (app tool calls, the endpoint and the key are those of the integration, only [model] is needed here). `api` /
         * `agentos` force one.
         */
        val mode: String = "auto",
        /** AgentOS integration name for the `agentos` route; its tools are `<integration>__ask` (System One) and `<integration>__askChat`. */
        val integration: String = "JEV",
        /** `ask` (POST /v1/systemone) or `askChat` (POST /v1/chat/completions, a gateway such as Requesty). */
        val operation: String = "askChat",
    ) {
        val configured: Boolean get() = baseUrl.isNotBlank() && model.isNotBlank() && apiKey.isNotBlank()

        /** True when jev is reached through the AgentOS integration rather than coday-durable's own endpoint and key. */
        val useAgentOs: Boolean
            get() = when (mode.trim().lowercase()) {
                "agentos" -> true
                "api" -> false
                else -> baseUrl.isBlank() || apiKey.isBlank()
            }
    }

    data class Slack(
        /** Kept only for source compatibility; durable always routes Slack through AgentOS. */
        val botToken: String = "",
        val apiUrl: String = "https://slack.com/api",
        /** Bot token (`xoxb-…`) with chat:write, for the direct route. Blank: Slack goes through AgentOS (see [mode]). */
        /**
         * `auto` (default): coday-durable's own bot token when [botToken] is set, else the AgentOS `SLACK` integration (app tool calls, the
         * token is the `SLACK_BOT_TOKEN` Auth Setting). `api` / `agentos` force one.
         */
        val mode: String = "auto",
        /** AgentOS integration name for the `agentos` route. */
        val integration: String = "SLACK",
        /** Operation of that integration that posts a message (`chat.postMessage`). */
        val tool: String = "postMessage",
    ) {
        val configured: Boolean get() = false
        /** Durable always reaches Slack through AgentOS. */
        val useApi: Boolean get() = false
    }

    data class AgentOs(
        val url: String = "http://localhost:8124",
        /** AgentConfig id of the coday-durable agent targeted by every watch's ScheduledPrompt (overridable per watch). */
        val agentConfigId: String = "",
        /** Optional bearer token, for AgentOS deployments behind an authenticating proxy. */
        val bearerToken: String = "",
        /** Header carrying the end-user identity when AgentOS runs in `auth` mode. */
        val userHeader: String = "X-External-User-Id",
        /** coday-durable's key in AgentOS `agentos.apps.registrations` (app tool calls: Jira tickets). */
        val appKey: String = "",
    )

    data class Factory(
        val url: String = "http://localhost:8141",
        /** Factory JWT (see factory/tools/FACTORY_WORKSTREAM_HTTP_API.md). Blank in `local` security mode. */
        val bearerToken: String = "",
        /**
         * Surveillance of Factory executions (source FACTORY_RUNS), all reads on the configured URL and credential above, per sweep:
         * parent Runs kept after the (bounded) read, parent Runs read at most (Factory has no pagination: the rest is flagged), workflows
         * listed at most (Factory caps at 200), detail reads (attempts, human actions, questions) and follow-ups by id of known active
         * executions that were not listed.
         */
        val maxRuns: Int = 100,
        val maxRunsRead: Int = 500,
        val maxWorkflows: Int = 200,
        val maxDetailReads: Int = 60,
        val maxFollowUps: Int = 30,
        /**
         * A watch of every authorized workstream (scope ALL): Factory namespaces read per sweep (the others come in turn, by cursor, so that none
         * starves), and workstreams examined for authorization when no workstream filter is given.
         */
        val maxNamespaces: Int = 20,
        val maxWorkstreams: Int = 100,
        /**
         * Failed executions an earlier version recorded as BASELINE (history it hid) that are released, and so alerted or analysed, per source and sweep
         * (shared between the namespaces of a sweep, like the other bounds). The others wait for the next sweeps, none is lost. 0 releases nothing.
         */
        val maxBaselineReleases: Int = 10,
        /**
         * How `start_workflow`, `get_workflow` and the registry of definitions are reached. `auto` (default): through the AgentOS integrations
         * ([integration], [authoringIntegration]) as the watch owner, and straight on [url] with [bearerToken] only when the integration is not
         * installed in the namespace. `agentos`: AgentOS only. `api`: [url] only. The read-only surveillance of Factory executions always uses [url].
         */
        val mode: String = "auto",
        /** AgentOS integration of the workstream API (`FACTORY_WORKSTREAM__start_workflow`, `__get_workflow`). */
        val integration: String = "FACTORY_WORKSTREAM",
        /** AgentOS integration of the definitions registry (`FACTORY_AUTHORING__list_definitions`). */
        val authoringIntegration: String = "FACTORY_AUTHORING",
    )

    data class Security(
        /** When set, every /api/... call must carry `Authorization: Bearer <token>`. */
        val apiToken: String = "",
        /**
         * Read-only viewers of the cockpit (management): identities as the authenticating proxy sets them (`X-External-User-Id`, else
         * `x-forwarded-email`), comma separated, case-insensitive. A viewer may only read the activity figures (GET `/api/durable/activity/...`
         * and `/api/durable/me`); every other API call answers 403. Blank = no viewer: every identity keeps the full cockpit, as before.
         */
        val viewers: String = "",
        val bindHost: String = "127.0.0.1",
        /**
         * Personal credentials of the agent steering routes (every route under the steering prefix), as `<owner>=<sha256 hex of the
         * bearer token>` entries separated by commas or new lines. The owner of a watch comes from the matching entry,
         * never from the request. Blank = steering is disabled (every call is refused). Not a JWT: a static token per
         * owner, no expiry, revoked by removing the entry and restarting.
         */
        val agentCredentials: String = "",
        /**
         * Server-side catalogue of the namespaces each owner's agent may name (watch namespace and Factory destination):
         * `<owner>=<namespace>,<namespace>` entries separated by `;` or new lines. An owner without an entry may use no
         * namespace. A namespace named by the model is never a grant, and AgentOS READ access is only a second check.
         */
        val agentNamespaces: String = "",
        /** Workflow types the agent may put on a watch (comma separated); anything else is refused. */
        val agentWorkflowTypes: String = "bug-fix,accessibility-ticket",
        /**
         * EXPLICIT LOCAL DEV mode of the steering routes, off by default. When true, the steering routes need no bearer
         * token: the caller is the fixed [localOwner], and only loopback requests are accepted (see
         * [io.whozoss.durable.config.LocalSteering]). Single user, single machine: no multi-user guarantee. Refused at startup
         * when the service does not listen on loopback or when `agentCredentials` is also set (one mode or the other).
         */
        val localSteeringEnabled: Boolean = false,
        /**
         * Owner of every watch created through the steering routes in local mode, set by the server and never by a request.
         * Blank = the OS user running the service (what AgentOS and Factory do in their `local` mode).
         */
        val localOwner: String = "",
    )

    /**
     * The architect analysis of a failed Factory execution (only for a watch that explicitly enables `actions.failureAnalysis`, see
     * `FailureDiagnosisService`). Every bound is per service, so one watch cannot spend more than the operator allows.
     */
    data class Diagnosis(
        /** Architect agent used when the watch names none (a read-only agent deployed to the watch owner in the watch's namespace). Blank = none. */
        val defaultArchitectAgent: String = "",
        /** New architect analyses started per sweep, per watch; the others wait for the next sweep (and are announced as pending). */
        val maxStartsPerSweep: Int = 2,
        /** Analyses running at the same time, per watch. */
        val maxInFlight: Int = 3,
        /** Analyses started per watch since 00:00 UTC. */
        val maxPerDay: Int = 20,
        /** An analysis that has not answered after this long is stopped and reported as unavailable. */
        val analysisTimeoutMinutes: Long = 30,
        /** Tries to open the architect case before the failure is reported without analysis. */
        val maxStartAttempts: Int = 3,
        /**
         * Tries to create the Jira ticket before the summary says it was not created. Also bounds the searches by label that follow a create
         * whose outcome is unknown, after which the ticket is reported as "may or may not exist" for manual reconciliation (never created twice).
         */
        val maxTicketAttempts: Int = 3,
        /** After a message to the architect whose delivery is unknown, wait this long, then look for it in the case. It is never sent again. */
        val messageSettleMinutes: Long = 2,
        /** After a create whose outcome is unknown, wait this long (Jira search index) before looking for its label again. */
        val ticketSearchGraceMinutes: Long = 5,
        /** Workflows (a Run's failed fragments, or the workflow itself) whose attempts, blockers and evidence are read for one failure. */
        val maxEvidenceWorkflows: Int = 3,
    )

    data class Sweep(
        /** Max log events read per source and sweep (Datadog pages of 1000). */
        val maxEventsPerSource: Int = 5000,
        /** Samples kept per incident. */
        val samplesPerIncident: Int = 5,
        /** A RUNNING sweep older than this is considered dead and resumable. */
        val staleRunningMinutes: Long = 30,
        /** Lookback of the very first sweep of a watch (no cursor yet). */
        val firstLookbackMinutes: Long = 60,
    )

    /**
     * Jira through an AgentOS integration (app tool calls, with the watch owner's credentials): the Jira Cloud REST
     * API v3 exposed by an `HTTP_API` integration, `ATLASSIAN_JIRA` by default (tools `<integration>__<operationId>`,
     * see agentos-config/integrations/JIRA.yaml). The name can be changed at runtime on the Admin page.
     */
    data class Jira(
        /** AgentOS integration name; blank = `ATLASSIAN_JIRA`. Tool names are `<integration>__<operation>`. */
        val integration: String = "",
        /** Public site of the tickets (`https://acme.atlassian.net`), for their `browse` link; blank = the site of the pasted URL. */
        val siteUrl: String = "",
        val issueType: String = "Bug",
        /**
         * Tool reading a Jira dashboard's gadgets / filters (payload `{cloudId, dashboardId}`). Blank (default):
         * none, as far as known the Atlassian MCP server has none; a dashboard URL is then refused with a clear message.
         */
        val dashboardTool: String = "",
        /** Max tickets read per source and sweep. */
        val maxResults: Int = 50,
    ) {
        /** The Jira integration's name in AgentOS, as its tools are prefixed. */
        val integrationName: String get() = integration.trim().ifBlank { "ATLASSIAN_JIRA" }
    }

    /**
     * GitHub issues and Actions runs through an AgentOS `HTTP_API` integration, `GITHUB` by default (read-only, tools
     * `<integration>__<operationId>`, contract in agentos-config/integrations/GITHUB_API.yaml; the name can be changed
     * on the Admin page), with the watch owner's connection.
     * coday-durable stores no GitHub token itself; AgentOS sends the `GITHUB_TOKEN` Auth Setting of the watch owner to GitHub (external
     * credential, required: without it every GitHub read fails with an actionable message).
     */
    data class Github(
        /** AgentOS integration name; blank = `GITHUB`. Tools are `<integration>__<operationId>`. */
        val integration: String = "",
        /**
         * Web hosts whose URLs are recognised and parsed (comma separated). A pasted address is only parsed, never
         * fetched: any other host is refused. Add a GitHub Enterprise Server host here.
         */
        val webHosts: String = "github.com",
        /** Max issues read per source and sweep (pages of 30). */
        val maxIssues: Int = 30,
        /**
         * Issues per source and sweep whose body (getIssue) and comments are read: only a new one, or one GitHub says was updated
         * since the last read. The ones over the limit wait for the next sweep (the source is then reported truncated).
         */
        val maxIssueDetails: Int = 25,
        /** Max workflow runs read per source and sweep (pages of 25). */
        val maxRuns: Int = 50,
        /** Failed runs per source and sweep for which the jobs are read (diagnostic summary of the Slack message). */
        val maxJobLookups: Int = 5,
        /** Runs seen in progress by an earlier sweep that are read again by id per source and sweep. */
        val maxFollowUps: Int = 20,
    ) {
        val integrationName: String get() = integration.trim().ifBlank { "GITHUB" }

        val hosts: Set<String>
            get() = webHosts.split(',', ';').map { it.trim().lowercase().removePrefix("www.") }.filter { it.isNotEmpty() }
                .toSet().ifEmpty { setOf("github.com") }
    }
}
