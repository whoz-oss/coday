package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.caseFlow.CaseContinuationService
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolPlugin
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.stringList
import mu.KLogging
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

/**
 * Internal Spring-managed [ToolPlugin] providing the `CASE` integration: everything an agent can do
 * with *other* cases of its namespace, and with the context of its own case.
 *
 * - [ReadCaseTool] (`ReadCase`): reads a bounded passage of the conversation of another case.
 * - [FreeCaseStarterTool] (`FreeCaseStarter`): starts a new, independent case with another agent, for the
 *   current user, in the project of the current case unless the agent chooses another project or the namespace level.
 * - [FreeCaseStarterForUserTool] (`FreeCaseStarterForUser`): the same, for a user named by the caller. Only
 *   provided when the instance enables it ([forUserEnabled], off by default).
 * - [ShareCaseTool] (`ShareCase`): gives users of the namespace, or guests outside it after the user confirms a
 *   warning, the MEMBER or ADMIN role on a case, by default the current one.
 * - [ClearContextTool] (`ClearContext`): stops sending the earlier turns of the current case to the LLM.
 * - [CompactContextTool] (`CompactContext`): the same, replacing them by a summary written by the calling agent.
 *   Neither modifies the case history, see [io.whozoss.agentos.caseEvent.sinceContextReset].
 * - [CurrentCaseTool] (`CurrentCase`): gives the ids of the current case, of its namespace and of its project.
 * - [GetCaseTool] (`GetCase`): gives the card of a case from its reference `agentos://case/<uuid>` (see
 *   [CaseReference]), what "Copy case ID" copies.
 * - [ListCasesTool] (`ListCases`): lists the past cases of the user in the namespace, like `ls`.
 * - [SearchCasesTool] (`SearchCases`): searches their messages, titles and summaries, like `grep`. With `ListCases`
 *   and `ReadCase` (like `sed`) it lets an agent find a past conversation without knowing its id.
 * - [ContinueInNewCaseTool] (`ContinueInNewCase`): continues the current case in a new case, in the current namespace
 *   or in another one the user can read, as the "Continue in a new case" menu does. A project case continued in its
 *   own namespace stays in its project.
 *
 * Like [io.whozoss.agentos.redirect.RedirectToolPlugin], this class is NOT annotated
 * with `@Component`: it is instantiated as a `@Bean` in [CasePluginConfiguration], so that the
 * [caseEventsLoader] lambda can be wired without a circular Spring dependency.
 * [io.whozoss.agentos.tool.ToolRegistryService] collects it alongside PF4J-loaded plugins via
 * `List<ToolPlugin>` constructor injection.
 *
 * An admin creates an [io.whozoss.agentos.integrationConfig.IntegrationConfig] of type `CASE` and
 * assigns it to the relevant [io.whozoss.agentos.agentConfig.AgentConfig] via `integrations`.
 * The eleven tools (ten when `FreeCaseStarterForUser` is disabled) are provided by every config. To grant only some
 * of them, the agent names them in its `integrations` map (`CASE_x: [ReadCase, ShareCase]`); an agent that maps
 * the config to `null` receives all of them.
 *
 * ## Configuration
 *
 * - `includesTechnicalEvents`: read side, the ceiling of what `ReadCase` may show. `ReadCase` reads the conversation
 *   only, unless the caller asks for the technical events and this is true.
 * - `agents` / `deniedAgents`: start side, shared by both starter tools. They have no effect on `ReadCase`,
 *   `ShareCase`, `ClearContext`, `CompactContext`, `CurrentCase`, `GetCase`, `ListCases`, `SearchCases` or
 *   `ContinueInNewCase`.
 *
 * Starting a case for another user is not a parameter: it is a tool of its own, which an agent has to be
 * granted, and the service additionally requires the calling user to be ADMIN of the namespace.
 * `agents` / `deniedAgents` bound what an agent may start. `CASE` is not among the integration types refused in
 * user scopes ([io.whozoss.agentos.integrationConfig.IntegrationsProperties.userScopeDeniedTypes]): a user overlay
 * names no endpoint or credential, and what it may widen is bounded by the service.
 *
 * @param caseEventsLoader Lambda injected by [CasePluginConfiguration] that loads the events of a
 *   target case. Returns null when the case does not exist, when its namespace does not match the
 *   caller's, or when the user may not read it (fail-closed).
 * @param caseStarterService Starts the cases for [FreeCaseStarterTool]. It reaches `CaseService`
 *   through a `@Lazy` proxy, so injecting it here does not close the
 *   `CaseService -> AgentService -> ToolRegistryService -> plugins` cycle.
 * @param caseSharingService Shares the cases for [ShareCaseTool]. It injects repositories, not `CaseService`,
 *   for the same reason as the case events loader.
 * @param caseHistoryService Lists and searches the past cases for [ListCasesTool] and [SearchCasesTool]. It injects
 *   repositories and services, not `CaseService`, for the same reason.
 * @param caseToolService Looks up the card of a case for [GetCaseTool]. Same reason: it injects repositories, not
 *   `CaseService`.
 * @param caseContinuationService Continues the cases for [ContinueInNewCaseTool]. It depends on `CaseService`, so
 *   [CasePluginConfiguration] injects it through a `@Lazy` proxy, which keeps the cycle open.
 * @param userService Resolves the calling user for [ContinueInNewCaseTool].
 * @param forUserEnabled Instance switch of [FreeCaseStarterForUserTool]
 *   ([CasePluginConfigProperties.forUserEnabled]). When false the tool is not provided at all, so it is
 *   neither listed to the LLM nor available to an agent that names it; the other ten tools are unaffected.
 */
class CaseToolPlugin(
    private val caseEventsLoader: (caseId: UUID, namespaceId: UUID, userId: UUID?) -> List<CaseEvent>?,
    private val caseStarterService: CaseStarterService,
    private val caseSharingService: CaseSharingService,
    private val caseHistoryService: CaseHistoryService,
    private val caseToolService: CaseToolService,
    private val caseContinuationService: CaseContinuationService,
    private val userService: UserService,
    private val forUserEnabled: Boolean,
) : ToolPlugin {
    override val integrationType: String = INTEGRATION_TYPE
    override val configSchema: JsonNode = CONFIG_SCHEMA

    override fun provideTools(
        config: JsonNode?,
        configName: String?,
        context: ToolContext?,
    ): List<StandardTool<*>> {
        val namespaceId = context?.namespaceId
        if (namespaceId == null) {
            logger.warn { "[CaseToolPlugin] No namespaceId in context, cannot provide the case tools" }
            return emptyList()
        }

        val includesTechnicalEvents =
            config
                ?.get("includesTechnicalEvents")
                ?.asBoolean(true)
                ?: true

        val userId = context.userId
        return listOfNotNull(
            ReadCaseTool(
                configName = configName,
                includesTechnicalEvents = includesTechnicalEvents,
                caseEventsLoader = { caseId, ns -> caseEventsLoader(caseId, ns, userId) },
            ),
            FreeCaseStarterTool(
                configName = configName,
                caseStarterService = caseStarterService,
                allowedAgents = config.stringList("agents").ifEmpty { listOf("*") },
                deniedAgents = config.stringList("deniedAgents").toSet(),
            ),
            if (forUserEnabled) {
                FreeCaseStarterForUserTool(
                    configName = configName,
                    caseStarterService = caseStarterService,
                    allowedAgents = config.stringList("agents").ifEmpty { listOf("*") },
                    deniedAgents = config.stringList("deniedAgents").toSet(),
                )
            } else {
                null
            },
            ShareCaseTool(
                configName = configName,
                caseSharingService = caseSharingService,
            ),
            ClearContextTool(configName = configName),
            CompactContextTool(configName = configName),
            CurrentCaseTool(configName = configName, caseToolService = caseToolService),
            GetCaseTool(configName = configName, caseToolService = caseToolService),
            ListCasesTool(configName = configName, caseHistoryService = caseHistoryService),
            SearchCasesTool(configName = configName, caseHistoryService = caseHistoryService),
            ContinueInNewCaseTool(
                configName = configName,
                continuationService = caseContinuationService,
                userService = userService,
            ),
        )
    }

    companion object : KLogging() {
        const val INTEGRATION_TYPE = "CASE"

        val CONFIG_SCHEMA: JsonNode =
            jacksonObjectMapper().readTree(
                """
                {
                  "type": "object",
                  "title": "Case Plugin Configuration",
                  "description": "Lets an agent work with other cases of the namespace: read a bounded passage of a case (ReadCase) and start a new case with another agent, for yourself (FreeCaseStarter) or for another user (FreeCaseStarterForUser). The new case lives on its own: stopping the agent's case does not stop it. It runs in the background, in the same namespace, in the project of the current case unless the agent chooses another project or the namespace level, and its result is not returned to the caller. It can also share a case with other members of the namespace, or with guests outside it after the user confirms a warning (ShareCase). It can clear the context of its own case (ClearContext) or compact it into a summary it writes (CompactContext): the earlier turns are then no longer sent to the AI, and the case history is kept. It can also get the ids of the current case, of its namespace and of its project (CurrentCase), and the card of a case, project included, from its reference agentos://case/<uuid> (GetCase). It can also list the user's past cases of the namespace (ListCases) and search their messages (SearchCases), to find a past conversation without knowing its id. It can also continue the current case in a new case, in this namespace or another one the user can read (ContinueInNewCase). An agent can be granted only some of the eleven tools by naming them in its integrations.",
                  "properties": {
                    "includesTechnicalEvents": {
                      "type": "boolean",
                      "title": "Include Technical Events",
                      "description": "ReadCase: the ceiling of what it may show. When true (default), an agent can ask to read all event types (tool calls, agent selections, status changes, etc.) with includeTechnicalEvents; ReadCase reads the conversation only unless it asks. When false, only conversational events are ever shown (messages, questions, answers, warnings, errors).",
                      "default": true
                    },
                    "agents": {
                      "type": "array",
                      "title": "Allowed Agents",
                      "description": "FreeCaseStarter and FreeCaseStarterForUser: glob patterns matching the agent names this integration may start. Use \"*\" for all agents. Examples: [\"*\"], [\"Profile*\", \"Report*\"].",
                      "items": { "type": "string" },
                      "default": ["*"]
                    },
                    "deniedAgents": {
                      "type": "array",
                      "title": "Denied Agents",
                      "description": "FreeCaseStarter and FreeCaseStarterForUser: exact agent names (case-insensitive) that are never started, even if they match an allowed pattern.",
                      "items": { "type": "string" },
                      "uniqueItems": true
                    }
                  },
                  "additionalProperties": false
                }
                """.trimIndent(),
            )
    }
}
