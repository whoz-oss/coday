package io.whozoss.agentos.workflow

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.agentos.caseEvent.LoopToolErrorCode
import io.whozoss.agentos.casePlugin.CaseStarterOutput
import io.whozoss.agentos.casePlugin.CaseStarterRefusal
import io.whozoss.agentos.casePlugin.FreeCaseStarterForUserTool
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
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
 * 2. Guard: the `FreeCaseStarterForUser` tool must be among the agent's tools, i.e. a `CASE` integration is bound
 *    to the loop agent. Checked before searching, so a misconfigured loop fails at once instead of after a
 *    search whose results it could not use. Whether the triggering user is an ADMIN of the namespace is not
 *    checked here: a loop whose end users are all the triggering user does not need it. Without it, every
 *    other end user is refused by the tool (`FORBIDDEN`) and counted as failed.
 * 3. SEARCH: enqueue the Search call with [AgentLoopSearch.params] (first page only) and
 *    parse its persisted structured output as [SearchResult].
 * 4. ACT, for at most [LimitsConfigProperties.agentLoopMaxItems] entities:
 *    a. resolve the end-user via [UserService.findByExternalId] — skip if unknown;
 *    b. enqueue a `FreeCaseStarterForUser` call **as the triggering user**, naming the end-user as the target
 *       and handing the entity over as `sessionContext` (`activeContext`). The start checks that the agent is
 *       deployed to the end-user and resolves their own context (what the `UserContextProvider` returns, their preferred
 *       language); the loop does neither. Fire-and-forget: the tool returns the new case id at once. The new
 *       cases are top-level cases whose origin is the loop's own case. Workers can consume the ACT batch
 *       concurrently; cases already started keep running on their own if the loop is stopped.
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
 * The integration providing the search tool the payload calls, and a `CASE` integration granting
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
    private val toolQueue: LoopToolQueue,
) {
    suspend fun run(
        payload: AgentLoopPayload,
        context: LoopRunContext,
        shouldContinue: () -> Boolean,
    ): LoopRunOutcome {
        if (context.triggerUser == null) {
            return LoopRunOutcome.Aborted("An AgentLoop must be triggered by an identified user.")
        }

        val starterMatches = lookupTool(context.tools, FreeCaseStarterForUserTool.TOOL_NAME)
        val starterTool =
            starterMatches.singleOrNull()
                ?: return LoopRunOutcome.Aborted(
                    if (starterMatches.isEmpty()) {
                        "The '${FreeCaseStarterForUserTool.TOOL_NAME}' tool is not available to agent '${context.agentName}' " +
                            "(available: ${context.tools.map { it.name }}). " +
                            "Bind a CASE integration to the agent, granting FreeCaseStarterForUser (the user who triggers the loop must be " +
                            "an ADMIN of the namespace to start cases for other users)."
                    } else {
                        "The '${FreeCaseStarterForUserTool.TOOL_NAME}' tool is ambiguous for agent '${context.agentName}': " +
                            "${starterMatches.map { it.name }}. Grant it through a single CASE integration."
                    },
                )

        val search =
            when (val searchOutcome = search(payload, context, shouldContinue)) {
                is SearchOutcome.Failure -> return LoopRunOutcome.Aborted(searchOutcome.reason)
                is SearchOutcome.Success -> searchOutcome.result
            }

        val maxItems = limitsConfig.agentLoopMaxItems
        val items = search.data.tak(maxItems)

        var unknownUser = 0
        val calls = buildList {
            for ((index, item) in items.withIndex()) {
                if (!shouldContinue()) break
                val input = buildActInput(item = item, act = payload.act)
                if (input == null) {
                    unknownUser++
                } else {
                    val request =
                        buildRequest(
                            context = context,
                            step = "act:$index",
                            toolName = starterTool.name,
                            args = objectMapper.writeValueAsString(input),
                        )
                    add(item to request)
                }
            }
        }
        val results = toolQueue.execute(calls.map { it.second }, context, shouldContinue)
        val outcomes = calls.mapNotNull { (item, request) ->
            results[request.toolRequestId]
                ?.takeUnless { it.errorType == LoopToolErrorCode.CANCELLED.name }
                ?.let { startOutcome(result = it, item = item, context = context) }
        }

        val startedCaseIds = outcomes.filterIsInstance<ItemOutcome.Started>().map { it.caseId }
        val countByFailureType = outcomes.filter { it !is ItemOutcome.Started }.groupingBy { it }.eachCount()

        return LoopRunOutcome.Completed(
            searchTool = payload.search.tool,
            returned = search.data.size,
            totalCount = search.metadata?.totalCount,
            hasMorePages = search.metadata?.next != null,
            startedCaseIds = startedCaseIds,
            unknownUser = unknownUser,
            noAgentAccess = countByFailureType[ItemOutcome.NoAgentAccess] ?: 0,
            failed = countByFailureType[ItemOutcome.Failed] ?: 0,
            overLimit = (search.data.size - maxItems).coerceAtLeast(0),
            maxItems = maxItems,
            targetAgent = payload.act.agentName,
            interrupted = !shouldContinue(),
            unknownOutcome = countByFailureType[ItemOutcome.UnknownExecutionOutcome] ?: 0,
        )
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
        shouldContinue: () -> Boolean,
    ): SearchOutcome {
        val toolName = payload.search.tool
        val matches = lookupTool(context.tools, toolName)
        val searchTool =
            matches.singleOrNull()
                ?: return SearchOutcome.Failure(
                    if (matches.isEmpty()) {
                        "Search tool '$toolName' is not available to agent '${context.agentName}' " +
                            "(available: ${context.tools.map { it.name }}). Check the agent integrations."
                    } else {
                        "Search tool '$toolName' is ambiguous: ${matches.map { it.name }}. Use its prefixed name."
                    },
                )
        val call =
            buildRequest(
                context = context,
                step = "search",
                toolName = searchTool.name,
                args = objectMapper.writeValueAsString(payload.search.params),
            )
        val result =
            try {
                toolQueue.execute(listOf(call), context, shouldContinue)[call.toolRequestId]
                    ?: return SearchOutcome.Failure("Search tool '$toolName' was interrupted.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error(e) { "[LoopWorkflowRunner] Search tool '$toolName' threw (caseId=${context.caseId})" }
                return SearchOutcome.Failure("Search tool '$toolName' failed: ${e.message}")
            }
        if (!result.success) {
            return SearchOutcome.Failure("Search tool '$toolName' returned a failure: ${result.output}")
        }
        if (result.structuredOutput == null) {
            logger.warn { "[LoopWorkflowRunner] Search tool '$toolName' returned no structured output. Raw output: ${result.output}" }
            return SearchOutcome.Failure(
                "Search tool '$toolName' returned no structured output. Check the tool's outputSchema(). Raw output: ${result.output}",
            )
        }
        val structured = result.structuredOutput
        return try {
            SearchOutcome.Success(objectMapper.treeToValue(structured, SearchResult::class.java))
        } catch (e: Exception) {
            logger.error(e) { "[LoopWorkflowRunner] Unparseable SearchResult from '$toolName' (caseId=${context.caseId})" }
            SearchOutcome.Failure("Search tool '$toolName' output does not match the expected format: ${e.message}")
        }
    }

    private fun buildRequest(
        context: LoopRunContext,
        step: String,
        toolName: String,
        args: String,
    ): ToolRequestEvent {
        val id = UUID.nameUUIDFromBytes("${context.caseId}:${context.runId}:${context.agentId}:$step".toByteArray())
        return ToolRequestEvent(
            metadata = EntityMetadata(id = id),
            namespaceId = context.namespaceId,
            caseId = context.caseId,
            toolRequestId = id.toString(),
            toolName = toolName,
            args = args,
        )
    }

    private fun buildActInput(
        item: SearchResultItem,
        act: AgentLoopAct,
    ): FreeCaseStarterForUserTool.Input? {
        val userTarget = item.targets?.firstOrNull { it.entityType.equals("User", ignoreCase = true) }
        if (userTarget == null) {
            logger.warn {
                "[LoopWorkflowRunner] No target with entityType='User' found for entity='${item.entityId}' " +
                    "(available targets: ${item.targets?.map { "${it.entityType}:${it.entityId}" }}) — skipping"
            }
            return null
        }
        val userExternalId = userTarget.entityId
        val endUser = userService.findByExternalId(userExternalId)
        if (endUser == null) {
            logger.warn { "[LoopWorkflowRunner] No user found for userExternalId='$userExternalId' (entity='${item.entityId}') — skipping" }
            return null
        }
        val endUserId = endUser.metadata.id

        // Only the entity travels as the context of the new case: the end-user's own context (provider,
        // preferred language) is resolved by FreeCaseStarter, which fails the start if it cannot be.
        return FreeCaseStarterForUserTool.Input(
            agentName = act.agentName,
            prompt = act.prompt,
            userId = endUserId.toString(),
            sessionContext = activeContextOf(item),
        )
    }

    /**
     * What a `FreeCaseStarter` result means for the loop. A refusal because the agent is not deployed to the end user
     * counts as no agent access; anything else is a failure. A refusal that comes from the
     * integration or from the triggering user (not an ADMIN of the namespace, agent outside
     * the allowlist) hits every entity alike: it shows in
     * the log with its reason, and in the summary as failures.
     */
    private fun startOutcome(
        result: ToolExecutionResult,
        item: SearchResultItem,
        context: LoopRunContext,
    ): ItemOutcome =
        when {
            !result.success -> failedStartOutcome(result, item)

            else -> {
                val caseId = startedCaseId(result)
                if (caseId == null) {
                    logger.error {
                        "[LoopWorkflowRunner] '${FreeCaseStarterForUserTool.TOOL_NAME}' reported success " +
                            "without a case id for entity '${item.entityId}': ${result.output}"
                    }
                    ItemOutcome.Failed
                } else {
                    logger.info {
                        "[LoopWorkflowRunner] Started case $caseId for entity '${item.entityId}' " +
                            "(agent=${result.metadata["agentName"]}, loopCase=${context.caseId})"
                    }
                    ItemOutcome.Started(caseId)
                }
            }
        }

    private fun failedStartOutcome(
        result: ToolExecutionResult,
        item: SearchResultItem,
    ): ItemOutcome =
        when (result.errorType) {
            LoopToolErrorCode.OUTCOME_UNKNOWN.name -> ItemOutcome.UnknownExecutionOutcome

            CaseStarterRefusal.AGENT_NOT_AVAILABLE.name -> {
                logger.warn { "[LoopWorkflowRunner] Agent not available for entity '${item.entityId}': ${result.output}" }
                ItemOutcome.NoAgentAccess
            }

            else -> {
                logger.error {
                    "[LoopWorkflowRunner] '${FreeCaseStarterForUserTool.TOOL_NAME}' refused " +
                        "entity '${item.entityId}' (${result.errorType}): ${result.output}"
                }
                ItemOutcome.Failed
            }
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

        data object UnknownExecutionOutcome : ItemOutcome

        data object NoAgentAccess : ItemOutcome

        data object Failed : ItemOutcome
    }

    private sealed interface SearchOutcome {
        data class Success(
            val result: SearchResult,
        ) : SearchOutcome

        data class Failure(
            val reason: String,
        ) : SearchOutcome
    }

    companion object : KLogging()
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
