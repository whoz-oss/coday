package io.whozoss.agentos.workflow

import tools.jackson.databind.ObjectMapper
import io.whozoss.agentos.casePlugin.CasePluginConfigProperties
import io.whozoss.agentos.casePlugin.CaseStarterOutput
import io.whozoss.agentos.casePlugin.CaseStarterRefusal
import io.whozoss.agentos.casePlugin.FreeCaseStarterForUserTool
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.tak
import kotlinx.coroutines.CancellationException
import mu.KLogging
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Executes the hardcoded SEARCH → ACT workflow of an [io.whozoss.agentos.agent.AgentLoop] run.
 *
 * Kept separate from [io.whozoss.agentos.agent.AgentLoop] so the workflow logic does not depend on how it is triggered:
 * [io.whozoss.agentos.agent.AgentLoop] only parses the case message and turns the [LoopRunOutcome] into case events.
 *
 * ## Flow
 *
 * 1. Guard: the triggering user must be identified.
 * 2. Guard: the instance must enable starting cases for other users
 *    ([CasePluginConfigProperties.forUserEnabled], off by default). Otherwise the run aborts with an error naming
 *    the setting, before searching: no case is created.
 * 3. Guard: the `FreeCaseStarterForUser` tool must be among the agent's tools, i.e. a `CASE` integration is bound
 *    to the loop agent. Checked before searching, so a misconfigured loop fails at once instead of after a
 *    search whose results it could not use. Whether the triggering user is an ADMIN of the namespace is not
 *    checked here: a loop whose end users are all the triggering user does not need it. Without it, every
 *    other end user is refused by the tool (`FORBIDDEN`) and counted as failed.
 * 4. SEARCH: call the Search tool with [AgentLoopSearch.params] (first page only) and
 *    parse its structured output as [SearchResult].
 * 5. ACT, for at most [LimitsConfigProperties.agentLoopMaxItems] entities:
 *    a. resolve the end-user via [UserService.findByExternalId] — skip if unknown;
 *    b. call the `FreeCaseStarterForUser` tool, **as the triggering user**, naming the end-user as the target and handing the
 *       entity over as its `sessionContext` (`activeContext`). The start checks that the end-user has the agent
 *       deployed and resolves their own context (what the `UserContextProvider` returns, their preferred
 *       language); the loop does neither. Fire-and-forget: the tool returns the new case id at once. The new
 *       cases are top-level cases whose origin is the loop's own case: stopping the loop only stops the
 *       iteration, the cases already started keep running on their own.
 *
 * ## Who is authorized
 *
 * The starts go through `FreeCaseStarterForUser`, so its rules apply: the **triggering user** must be an ADMIN of
 * the namespace (federation) to start a case for someone else, and each
 * end-user must read the namespace and have the agent deployed. The loop adds no authorization of its own.
 * An end-user without the agent is refused by the start and counted as `noAgentAccess`. An end-user whose
 * context cannot be resolved makes the start fail, and is counted as failed.
 *
 * Errors that prevent the whole run return [LoopRunOutcome.Aborted]; per-entity problems are
 * counted in [LoopRunOutcome.Completed] and never stop the loop.
 *
 * ## What a loop agent needs
 *
 * The instance must enable starting cases for other users ([CasePluginConfigProperties.forUserEnabled]), and the
 * agent needs the integration providing the search tool the payload calls, and a `CASE` integration granting
 * `FreeCaseStarterForUser`. The user the loop runs as must be an ADMIN of the namespace to start cases for other
 * users. When a scheduled prompt starts the loop agent, it must be deployed to a single user (the scheduler fails the
 * run otherwise, since it would run the loop once per user). Grant the loop agent only what its loops need: what
 * bounds a run is its integrations, not where its payload comes from (see [io.whozoss.agentos.agent.AgentLoop]).
 */
@Service
class LoopWorkflowRunnerService(
    private val objectMapper: ObjectMapper,
    private val userService: UserService,
    private val limitsConfig: LimitsConfigProperties,
    private val casePluginConfig: CasePluginConfigProperties,
) {
    suspend fun run(
        payload: AgentLoopPayload,
        context: LoopRunContext,
        shouldContinue: () -> Boolean,
    ): LoopRunOutcome {
        val triggerUser =
            context.triggerUser
                ?: return LoopRunOutcome.Aborted(NO_TRIGGER_USER_REASON, logReason = NO_TRIGGER_USER_REASON)

        if (!casePluginConfig.forUserEnabled) {
            return LoopRunOutcome.Aborted(FOR_USER_DISABLED_REASON, logReason = FOR_USER_DISABLED_REASON)
        }

        val starterMatches = lookupTool(context.tools, FreeCaseStarterForUserTool.TOOL_NAME)
        val starterTool =
            starterMatches.singleOrNull()
                ?: return starterToolAborted(starterMatches, context)

        val search =
            when (val searchOutcome = search(payload, context, triggerUser)) {
                is SearchOutcome.Failure -> return LoopRunOutcome.Aborted(searchOutcome.reason, searchOutcome.logReason)
                is SearchOutcome.Success -> searchOutcome.result
            }

        val maxItems = limitsConfig.agentLoopMaxItems
        val items = search.data.tak(maxItems)

        val outcomes =
            buildList {
                for ((index, item) in items.withIndex()) {
                    if (!shouldContinue()) break
                    add(
                        act(
                            item = item,
                            itemLabel = "item #${index + 1}/${items.size}",
                            act = payload.act,
                            context = context,
                            triggerUser = triggerUser,
                            starterTool = starterTool,
                        ),
                    )
                }
            }

        val startedCaseIds = outcomes.filterIsInstance<ItemOutcome.Started>().map { it.caseId }
        val countByFailureType = outcomes.filter { it !is ItemOutcome.Started }.groupingBy { it }.eachCount()

        return LoopRunOutcome.Completed(
            searchTool = payload.search.tool,
            returned = search.data.size,
            totalCount = search.metadata?.totalCount,
            hasMorePages = search.metadata?.next != null,
            startedCaseIds = startedCaseIds,
            unknownUser = countByFailureType[ItemOutcome.UnknownUser] ?: 0,
            noAgentAccess = countByFailureType[ItemOutcome.NoAgentAccess] ?: 0,
            failed = countByFailureType[ItemOutcome.Failed] ?: 0,
            overLimit = (search.data.size - maxItems).coerceAtLeast(0),
            maxItems = maxItems,
            targetAgent = payload.act.agentName,
            interrupted = !shouldContinue(),
        )
    }

    /**
     * The abort for a missing or ambiguous `FreeCaseStarterForUser`. Tool names and the agent name are our own
     * configuration; the user gets the list of tool names, the logs only its size.
     */
    private fun starterToolAborted(
        starterMatches: List<StandardTool<*>>,
        context: LoopRunContext,
    ): LoopRunOutcome.Aborted {
        val reason =
            if (starterMatches.isEmpty()) {
                "The '${FreeCaseStarterForUserTool.TOOL_NAME}' tool is not available to agent '${context.agentName}' " +
                    "(available: ${context.tools.map { it.name }}). " +
                    "Bind a CASE integration to the agent, granting FreeCaseStarterForUser (the user who triggers the loop must be " +
                    "an ADMIN of the namespace to start cases for other users)."
            } else {
                "The '${FreeCaseStarterForUserTool.TOOL_NAME}' tool is ambiguous for agent '${context.agentName}': " +
                    "${starterMatches.map { it.name }}. Grant it through a single CASE integration."
            }
        // The list of tool names is for the user; the log gets the count, so that the line does not grow with the tools.
        val logReason =
            if (starterMatches.isEmpty()) {
                "The '${FreeCaseStarterForUserTool.TOOL_NAME}' tool is not available to agent '${context.agentName}' " +
                    "(${context.tools.size} tool(s) available)"
            } else {
                "The '${FreeCaseStarterForUserTool.TOOL_NAME}' tool is ambiguous for agent '${context.agentName}' " +
                    "(${starterMatches.size} matches)"
            }
        return LoopRunOutcome.Aborted(reason, logReason = logReason)
    }

    /**
     * Executes the SEARCH phase: invokes the configured tool and parses its output as
     * [SearchResult].
     *
     * The tool is found with [lookupTool], like `FreeCaseStarterForUser`: a payload can say `searchAgentUsers`
     * whatever the name of the integration config that provides it. When several tools match, the search is refused
     * as ambiguous, with their names: the payload must then use the prefixed name.
     *
     * **Whoz-specific coupling (V0):** [SearchResult], [SearchResultItem], and the
     * structured-output contract assumed here are tightly coupled to the Whoz Search tool
     * response schema. This method should be generalised once a stable cross-tool contract
     * exists (tracked in TODO: extract search-result contract to SDK).
     */
    private suspend fun search(
        payload: AgentLoopPayload,
        context: LoopRunContext,
        triggerUser: User,
    ): SearchOutcome {
        val toolName = payload.search.tool
        val matches = lookupTool(context.tools, toolName)
        val searchTool =
            matches.singleOrNull()
                ?: return SearchOutcome.Failure(
                    reason =
                        if (matches.isEmpty()) {
                            "Search tool '$toolName' is not available to agent '${context.agentName}' " +
                                "(available: ${context.tools.map { it.name }}). Check the agent integrations."
                        } else {
                            "Search tool '$toolName' is ambiguous: ${matches.map { it.name }}. Use its prefixed name."
                        },
                    logReason =
                        if (matches.isEmpty()) {
                            "Search tool '$toolName' is not available to agent '${context.agentName}'"
                        } else {
                            "Search tool '$toolName' is ambiguous (${matches.size} matches)"
                        },
                )
        val toolContext = toolContext(context = context, triggerUser = triggerUser)
        val paramsJson = objectMapper.writeValueAsString(payload.search.params)
        logger.debug { "[LoopWorkflowRunner] Search params JSON: $paramsJson" }
        val result =
            try {
                searchTool.executeWithJson(paramsJson, toolContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // The message of an exception can carry content: class name above DEBUG, full throwable at DEBUG.
                val errorType = e::class.simpleName
                logger.error { "[LoopWorkflowRunner] Search tool '$toolName' threw $errorType (caseId=${context.caseId})" }
                logger.debug(e) { "[LoopWorkflowRunner] Search tool '$toolName' threw (caseId=${context.caseId})" }
                return SearchOutcome.Failure(
                    reason = "Search tool '$toolName' failed: ${e.message}",
                    logReason = "Search tool '$toolName' threw $errorType",
                )
            }
        if (!result.success) {
            return SearchOutcome.Failure(
                reason = "Search tool '$toolName' returned a failure: ${result.output}",
                logReason = "Search tool '$toolName' returned a failure (${result.errorType}, output ${result.output.length} chars)",
            )
        }
        if (result.structuredOutput == null) {
            logger.warn {
                "[LoopWorkflowRunner] Search tool '$toolName' returned no structured output (${result.output.length} chars)"
            }
            return SearchOutcome.Failure(
                reason =
                    "Search tool '$toolName' returned no structured output. Check the tool's outputSchema(). " +
                        "Raw output: ${result.output}",
                logReason = "Search tool '$toolName' returned no structured output (output ${result.output.length} chars)",
            )
        }
        val structured = result.structuredOutput
        return try {
            SearchOutcome.Success(objectMapper.treeToValue(structured, SearchResult::class.java))
        } catch (e: Exception) {
            // Jackson errors quote the offending values: class name above DEBUG, full throwable at DEBUG.
            val errorType = e::class.simpleName
            logger.error { "[LoopWorkflowRunner] Unparseable SearchResult from '$toolName' ($errorType, caseId=${context.caseId})" }
            logger.debug(e) { "[LoopWorkflowRunner] Unparseable SearchResult from '$toolName' (caseId=${context.caseId})" }
            SearchOutcome.Failure(
                reason = "Search tool '$toolName' output does not match the expected format: ${e.message}",
                logReason = "Search tool '$toolName' output does not match the expected format ($errorType)",
            )
        }
    }

    /**
     * The context every tool of the loop is called with: the triggering user, in the loop's namespace, with the
     * loop's own case events, from which `FreeCaseStarter` reads the case to record as the origin of the cases it starts.
     */
    private fun toolContext(
        context: LoopRunContext,
        triggerUser: User,
    ) = ToolContext(
        namespaceId = context.namespaceId,
        userId = triggerUser.metadata.id,
        userExternalId = triggerUser.externalId,
        caseEvents = context.caseEvents,
        agentName = context.agentName,
    )

    /**
     * Acts on one search hit. [itemLabel] (`item #3/20`) identifies the hit in the logs: the Whoz entity ids are
     * business identifiers of an external system and never appear above DEBUG.
     */
    private suspend fun act(
        item: SearchResultItem,
        itemLabel: String,
        act: AgentLoopAct,
        context: LoopRunContext,
        triggerUser: User,
        starterTool: StandardTool<*>,
    ): ItemOutcome {
        val userTarget = item.targets?.firstOrNull { it.entityType.equals("User", ignoreCase = true) }
        if (userTarget == null) {
            logger.warn {
                "[LoopWorkflowRunner] No target with entityType='User' found for $itemLabel " +
                    "(${item.targets?.size ?: 0} target(s), none of type 'User') — skipping (loopCase=${context.caseId})"
            }
            return ItemOutcome.UnknownUser
        }
        val userExternalId = userTarget.entityId
        val endUser = userService.findByExternalId(userExternalId)
        if (endUser == null) {
            logger.warn { "[LoopWorkflowRunner] No user found for the target of $itemLabel — skipping (loopCase=${context.caseId})" }
            return ItemOutcome.UnknownUser
        }
        val endUserId = endUser.metadata.id

        // Only the entity travels as the context of the new case: the end-user's own context (provider,
        // preferred language) is resolved by FreeCaseStarter, which fails the start if it cannot be.
        val input =
            FreeCaseStarterForUserTool.Input(
                agentName = act.agentName,
                prompt = act.prompt,
                userId = endUserId.toString(),
                sessionContext = activeContextOf(item),
            )

        return try {
            val result =
                starterTool.executeWithJson(
                    objectMapper.writeValueAsString(input),
                    toolContext(context = context, triggerUser = triggerUser),
                )
            startOutcome(result = result, itemLabel = itemLabel, context = context)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The message of an exception can carry content: class name above DEBUG, full throwable at DEBUG.
            logger.error {
                "[LoopWorkflowRunner] '${FreeCaseStarterForUserTool.TOOL_NAME}' threw ${e::class.simpleName} for $itemLabel " +
                    "(loopCase=${context.caseId})"
            }
            logger.debug(e) { "[LoopWorkflowRunner] '${FreeCaseStarterForUserTool.TOOL_NAME}' threw for $itemLabel" }
            ItemOutcome.Failed
        }
    }

    /**
     * What a `FreeCaseStarter` result means for the loop. A refusal because the agent is not deployed to the end user
     * counts as no agent access; anything else is a failure. A refusal that comes from the
     * integration or from the triggering user (not an ADMIN of the namespace, agent outside
     * the allowlist) hits every entity alike: it shows in
     * the log with its error type, and in the summary as failures. The tool output is not logged (it is content of
     * a tool); only its length is.
     */
    private fun startOutcome(
        result: ToolExecutionResult,
        itemLabel: String,
        context: LoopRunContext,
    ): ItemOutcome {
        if (!result.success) {
            if (result.errorType == CaseStarterRefusal.AGENT_NOT_AVAILABLE.name) {
                logger.warn {
                    "[LoopWorkflowRunner] Agent not available for $itemLabel (${result.errorType}, " +
                        "output ${result.output.length} chars, loopCase=${context.caseId})"
                }
                return ItemOutcome.NoAgentAccess
            }
            logger.error {
                "[LoopWorkflowRunner] '${FreeCaseStarterForUserTool.TOOL_NAME}' refused $itemLabel " +
                    "(${result.errorType}, output ${result.output.length} chars, loopCase=${context.caseId})"
            }
            return ItemOutcome.Failed
        }
        val caseId = startedCaseId(result)
        if (caseId == null) {
            logger.error {
                "[LoopWorkflowRunner] '${FreeCaseStarterForUserTool.TOOL_NAME}' reported success without a case id " +
                    "for $itemLabel (output ${result.output.length} chars, loopCase=${context.caseId})"
            }
            return ItemOutcome.Failed
        }
        logger.info {
            "[LoopWorkflowRunner] Started case $caseId for $itemLabel " +
                "(agent=${result.metadata["agentName"]}, loopCase=${context.caseId})"
        }
        return ItemOutcome.Started(caseId)
    }

    /** The new case id, from the structured output of the tool ([CaseStarterOutput]); null if unreadable. */
    private fun startedCaseId(result: ToolExecutionResult): UUID? =
        result.structuredOutput
            ?.let { runCatching { objectMapper.treeToValue(it, CaseStarterOutput::class.java) }.getOrNull() }
            ?.caseId

    private sealed interface ItemOutcome {
        data class Started(
            val caseId: UUID,
        ) : ItemOutcome

        data object UnknownUser : ItemOutcome

        data object NoAgentAccess : ItemOutcome

        data object Failed : ItemOutcome
    }

    private sealed interface SearchOutcome {
        data class Success(
            val result: SearchResult,
        ) : SearchOutcome

        /**
         * A failed SEARCH phase. [reason] is shown to the user and may carry tool output or an exception message;
         * [logReason] goes to the logs and must be metadata only (see [LoopRunOutcome.Aborted]).
         */
        data class Failure(
            val reason: String,
            val logReason: String,
        ) : SearchOutcome
    }

    companion object : KLogging() {
        private const val NO_TRIGGER_USER_REASON = "An AgentLoop must be triggered by an identified user."

        /** Why a run aborts when the instance does not enable starting cases for other users: names the setting. */
        internal val FOR_USER_DISABLED_REASON =
            "Starting cases for other users is disabled on this instance, so an AgentLoop cannot run. " +
                "Set '${CasePluginConfigProperties.PROPERTY_FOR_USER_ENABLED}' to true " +
                "(env ${CasePluginConfigProperties.ENV_FOR_USER_ENABLED}=true) to enable " +
                "'${FreeCaseStarterForUserTool.TOOL_NAME}'."
    }
}

/**
 * The tools of [tools] that [name] designates: the one with exactly that name, otherwise those named
 * `<integration config>__<name>`. Empty when there is none, several when it is ambiguous (the caller then names them).
 * Both tools of the loop (the search tool and `FreeCaseStarterForUser`) are found this way, so that a bare name works
 * whatever the name of the integration config that provides the tool.
 */
internal fun lookupTool(
    tools: Collection<StandardTool<*>>,
    name: String,
): List<StandardTool<*>> = tools.filter { it.name == name }.ifEmpty { tools.filter { it.name.endsWith("__$name") } }

/**
 * Keys of the `activeContext` the loop hands to `FreeCaseStarter`: the Whoz UI's format for "the entities the
 * prompt is about", a list of `{ type, data: { id } }`. Like [SearchResult], this is the loop's own coupling to
 * Whoz (V0): neither `FreeCaseStarter` nor the rest of agentos knows this format.
 */
private const val ACTIVE_CONTEXT = "activeContext"
private const val ITEM_TYPE = "type"
private const val ITEM_DATA = "data"
private const val ITEM_ID = "id"

/** The context the loop hands to `FreeCaseStarter`: the entity of the search hit, as the UI would send it. */
private fun activeContextOf(item: SearchResultItem): Map<String, Any?> =
    mapOf(
        ACTIVE_CONTEXT to
            listOf(
                mapOf(
                    ITEM_TYPE to item.entityType,
                    ITEM_DATA to mapOf(ITEM_ID to item.entityId),
                ),
            ),
    )
