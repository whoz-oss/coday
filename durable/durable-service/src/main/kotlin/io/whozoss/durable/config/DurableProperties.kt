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
    val actions: Actions = Actions(),
    val jira: Jira = Jira(),
) {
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
        val configured: Boolean get() = apiKey.isNotBlank() && appKey.isNotBlank()

        val useApi: Boolean
            get() = when (mode.lowercase()) {
                "api" -> true
                "agentos" -> false
                else -> configured
            }

        val baseUrl: String get() = apiUrl.trimEnd('/').ifBlank { "https://api.$site" }
    }

    /** The judge: jev (default) or any OpenAI-compatible chat model. */
    data class Judge(
        /** `jev` (TypeSafe System One, pi-durable's judge) or `openai` (generic chat completions). */
        val provider: String = "jev",
        /**
         * jev: the full endpoint URL, `https://api.typesafe.ai/v1/systemone` or a gateway's
         * `.../chat/completions` (Requesty). openai: the base URL including `/v1`.
         */
        val baseUrl: String = "",
        val apiKey: String = "",
        val model: String = "",
        val timeoutSeconds: Long = 30,
        /** USD per million input / output tokens, to price every call in the ledger. */
        val inputUsdPerMillion: Double = 0.0,
        val outputUsdPerMillion: Double = 0.0,
        /** Hard cap on judge calls per sweep; past it the remaining groups are judged by rules only. */
        val maxCallsPerSweep: Int = 60,
    ) {
        val configured: Boolean get() = baseUrl.isNotBlank() && model.isNotBlank()
    }

    data class Slack(
        /** Bot token (`xoxb-…`) with chat:write. Blank disables Slack (messages are only logged). */
        val botToken: String = "",
        val apiUrl: String = "https://slack.com/api",
    ) {
        val configured: Boolean get() = botToken.isNotBlank()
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
    )

    data class Security(
        /** When set, every /api/... call must carry `Authorization: Bearer <token>`. */
        val apiToken: String = "",
        val bindHost: String = "127.0.0.1",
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

    /** Who performs the planned actions (Jira ticket, Factory workflow). */
    data class Actions(
        /**
         * `direct` (default): coday-durable itself, through AgentOS app tool calls (Jira) and the Factory
         * API; the sweep closes on its own. `agent`: handed to the Durablay agent, which reports each one
         * back and closes the sweep with complete_sweep.
         */
        val executor: String = "direct",
    ) {
        val direct: Boolean get() = !executor.equals("agent", ignoreCase = true)
    }

    /** Jira through the namespace's Atlassian integration in AgentOS (app tool calls). */
    data class Jira(
        /** Atlassian cloud id or site host (e.g. `acme.atlassian.net`) passed to the Atlassian MCP tools. */
        val cloudId: String = "",
        val issueType: String = "Bug",
        val createTool: String = "ATLASSIAN__createJiraIssue",
        val searchTool: String = "ATLASSIAN__searchJiraIssuesUsingJql",
    ) {
        /** The Atlassian integration's name in AgentOS, as its tools are prefixed. */
        val integration: String get() = createTool.substringBefore("__")
    }
}
