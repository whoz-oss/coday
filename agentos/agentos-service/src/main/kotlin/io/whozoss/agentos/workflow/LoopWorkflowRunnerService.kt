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
import mu.KLogging
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Executes the hardcoded SEARCH → ACT workflow of an [io.whozoss.agentos.agent.AgentLoop] run.
 *
 * Kept separate from [io.whozoss.agentos.agent.AgentLoop] so the workflow logic does not depend on how it is triggered:
 * [io.whozoss.agentos.agent.AgentLoop] only parses the case message and turns the [LoopRunOutcome] into case events.
 *
 * Every tool call of the loop goes through the [LoopToolQueue]: it is persisted as a [ToolRequestEvent] whose id is
 * derived from the case, the run, the agent and the step ([buildRequest]), executed by a worker, and its result read
 * back. A rehydrated run therefore finds the calls it already made instead of making them again.
 *
 * ## Flow
 *
 * 1. Guard: the triggering user must be identified.
 * 2. Guard: the `FreeCaseStarterForUser` tool must be among the agent's tools, i.e. a `CASE` integration is bound
 *    to the loop agent. Checked before searching, so a misconfigured loop fails at once instead of after a
 *    search whose results it could not use. Whether the triggering user is an ADMIN of the namespace is not
 *    checked here: a loop whose end users are all the triggering user does not need it. Without it, every
 *    other end user is refused by the tool (`FORBIDDEN`) and counted as failed.
 * 3. SEARCH, delegated to [SearchStep]: drains the pages of the search tool, one queued call per page, and hands ACT
 *    one complete, deduplicated list. The first page failing aborts the run; a later one stops the search, and the
 *    pages already fetched are processed. Why the search stopped is reported as [LoopRunOutcome.Completed.searchStop].
 * 4. ACT, once the search is complete, for at most [LimitsConfigProperties.agentLoopMaxItems] entities:
 *    a. resolve the end-user via [UserService.findByExternalId] — skip if unknown;
 *    b. enqueue a `FreeCaseStarterForUser` call **as the triggering user**, naming the end-user as the target
 *       and handing the entity over as `sessionContext` (`activeContext`). The start checks that the agent is
 *       deployed to the end-user and resolves their own context (what the `UserContextProvider` returns, their preferred
 *       language); the loop does neither. Fire-and-forget: the tool returns the new case id at once. The new
 *       cases are top-level cases whose origin is the loop's own case. The ACT calls are enqueued as one batch, that
 *       workers can consume concurrently; cases already started keep running on their own if the loop is stopped.
 *
 * ## Who is authorized
 *
 * The starts go through `FreeCaseStarterForUser`, so its rules apply: the **triggering user** must be an ADMIN of
 * the namespace (federation) to start a case for someone else, and each
 * end-user must read the namespace and have the agent deployed. The loop adds no authorization of its own.
 * An end-user without the agent is refused by the start and counted as `noAgentAccess`, as is an entity with no
 * matching end-user (nobody with access to the agent). An end-user whose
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
    private val searchStep = SearchStep(objectMapper = objectMapper, limitsConfig = limitsConfig)

    suspend fun run(
        payload: AgentLoopPayload,
        context: LoopRunContext,
        shouldContinue: () -> Boolean,
    ): LoopRunOutcome {
        val starterMatches = lookupTool(context.tools, FreeCaseStarterForUserTool.TOOL_NAME)
        val starterTool = starterMatches.singleOrNull()
        return when {
            context.triggerUser == null -> LoopRunOutcome.Aborted("An AgentLoop must be triggered by an identified user.")
            starterTool == null -> LoopRunOutcome.Aborted(starterUnavailableReason(context.agentName, context.tools, starterMatches))
            else ->
                when (
                    val searchOutcome =
                        searchStep.run(
                            search = payload.search,
                            context = context,
                            callTool = { tool, step, args -> executeOne(context, step, tool, args, shouldContinue) },
                            shouldContinue = shouldContinue,
                        )
                ) {
                    is SearchStepOutcome.Failure -> LoopRunOutcome.Aborted(searchOutcome.reason)
                    is SearchStepOutcome.Success ->
                        actOnAll(
                            search = searchOutcome,
                            payload = payload,
                            context = context,
                            starterTool = starterTool,
                            shouldContinue = shouldContinue,
                        )
                }
        }
    }

    /**
     * One call of [tool] through the queue, as the [step] of the run; null when the run was interrupted before it
     * produced a result (nothing came back, or the queue cancelled the call before a worker started it).
     */
    private suspend fun executeOne(
        context: LoopRunContext,
        step: String,
        tool: StandardTool<*>,
        args: String,
        shouldContinue: () -> Boolean,
    ): ToolExecutionResult? {
        val request = buildRequest(context = context, step = step, toolName = tool.name, args = args)
        return toolQueue
            .execute(listOf(request), context, shouldContinue)[request.toolRequestId]
            ?.takeUnless { it.errorType == LoopToolErrorCode.CANCELLED.name }
    }

    /**
     * The ACT phase, on the collected search: one start per entity, at most [LimitsConfigProperties.agentLoopMaxItems],
     * enqueued as one batch. [shouldContinue] is checked before building each call; the calls the queue cancels
     * because the run stopped are not counted.
     */
    private suspend fun actOnAll(
        search: SearchStepOutcome.Success,
        payload: AgentLoopPayload,
        context: LoopRunContext,
        starterTool: StandardTool<*>,
        shouldContinue: () -> Boolean,
    ): LoopRunOutcome.Completed {
        val maxItems = limitsConfig.agentLoopMaxItems
        val items = search.search.items

        var unknownUser = 0
        val calls =
            buildList {
                for ((index, item) in items.tak(maxItems).withIndex()) {
                    if (!shouldContinue()) break
                    val input = buildActInput(item = item, act = payload.act, userService = userService)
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
        logger.info {
            "[LoopWorkflowRunner] ACT on ${calls.size} entity/entities with '${payload.act.agentName}' " +
                "(collected=${items.size}, unknownUser=$unknownUser, caseId=${context.caseId})"
        }
        val results = toolQueue.execute(calls.map { it.second }, context, shouldContinue)
        val outcomes =
            calls.mapNotNull { (item, request) ->
                results[request.toolRequestId]
                    ?.takeUnless { it.errorType == LoopToolErrorCode.CANCELLED.name }
                    ?.let { startOutcome(result = it, item = item, loopCaseId = context.caseId, objectMapper = objectMapper) }
            }

        val startedCaseIds = outcomes.filterIsInstance<ItemOutcome.Started>().map { it.caseId }
        val countByFailureType = outcomes.filter { it !is ItemOutcome.Started }.groupingBy { it }.eachCount()

        return LoopRunOutcome.Completed(
            searchTool = payload.search.tool,
            returned = items.size,
            pages = search.search.pages,
            totalCount = search.search.totalCount,
            searchStop = search.stop,
            duplicates = search.search.duplicates,
            startedCaseIds = startedCaseIds,
            // No matching user means nobody with access to the agent: one count for the user, two logs for ops.
            noAgentAccess = unknownUser + (countByFailureType[ItemOutcome.NoAgentAccess] ?: 0),
            failed = countByFailureType[ItemOutcome.Failed] ?: 0,
            overLimit = (items.size - maxItems).coerceAtLeast(0),
            maxItems = maxItems,
            maxPages = limitsConfig.agentLoopMaxPages,
            targetAgent = payload.act.agentName,
            interrupted = !shouldContinue(),
            searchFailure = search.failure,
            unknownOutcome = countByFailureType[ItemOutcome.UnknownExecutionOutcome] ?: 0,
        )
    }

    /**
     * The request of one step of the run. Its id only depends on the case, the run, the agent and [step], so that a
     * rehydrated run finds the request (and its result) it already enqueued.
     */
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

    companion object : KLogging() {
        /**
         * What a `FreeCaseStarterForUser` result means for the loop. A refusal because the agent is not deployed to the
         * end user counts as no agent access; anything else is a failure. A refusal that comes from the integration or
         * from the triggering user (not an ADMIN of the namespace, agent outside the allowlist) hits every entity
         * alike: it shows in the log with its reason, and in the summary as failures.
         *
         * Shared with the test run ([LoopTestRunService]), which must read the result of the start exactly as the real
         * run does. [loopCaseId] is the loop's own case, for the log only.
         */
        internal fun startOutcome(
            result: ToolExecutionResult,
            item: SearchResultItem,
            loopCaseId: UUID,
            objectMapper: ObjectMapper,
        ): ItemOutcome =
            when {
                !result.success -> failedStartOutcome(result, item)

                else ->
                    startedCaseId(result, objectMapper)
                        ?.let { caseId ->
                            logger.info {
                                "[LoopWorkflowRunner] Started case $caseId for entity '${item.entityId}' " +
                                    "(agent=${result.metadata["agentName"]}, loopCase=$loopCaseId)"
                            }
                            ItemOutcome.Started(caseId)
                        }
                        ?: ItemOutcome.Failed.also {
                            logger.error {
                                "[LoopWorkflowRunner] '${FreeCaseStarterForUserTool.TOOL_NAME}' reported success " +
                                    "without a case id for entity '${item.entityId}': ${result.output}"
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
        private fun startedCaseId(
            result: ToolExecutionResult,
            objectMapper: ObjectMapper,
        ): UUID? =
            result.structuredOutput
                ?.let { runCatching { objectMapper.treeToValue(it, CaseStarterOutput::class.java) }.getOrNull() }
                ?.caseId

        /**
         * The `FreeCaseStarterForUser` input for [item]; null when its end user cannot be resolved. Shared with the
         * test run ([LoopTestRunService]), which must resolve the end user of each entity exactly as the real run.
         */
        internal fun buildActInput(
            item: SearchResultItem,
            act: AgentLoopAct,
            userService: UserService,
        ): FreeCaseStarterForUserTool.Input? {
            val userExternalId = item.targets?.firstOrNull { it.entityType.equals(USER_TARGET_TYPE, ignoreCase = true) }?.entityId
            val endUser = userExternalId?.let { userService.findByExternalId(it) }
            return when {
                userExternalId == null -> {
                    logger.warn {
                        "[LoopWorkflowRunner] No target with entityType='$USER_TARGET_TYPE' found for entity='${item.entityId}' " +
                            "(available targets: ${item.targets?.map { "${it.entityType}:${it.entityId}" }}) — skipping"
                    }
                    null
                }
                endUser == null -> {
                    logger.warn { "[LoopWorkflowRunner] No user found for userExternalId='$userExternalId' (entity='${item.entityId}') — skipping" }
                    null
                }
                // Only the entity travels as the context of the new case: the end-user's own context (provider,
                // preferred language) is resolved by FreeCaseStarter, which fails the start if it cannot be.
                else ->
                    FreeCaseStarterForUserTool.Input(
                        agentName = act.agentName,
                        prompt = act.prompt,
                        userId = endUser.metadata.id.toString(),
                        sessionContext = activeContextOf(item),
                    )
            }
        }

        /** Why the run cannot start: the start tool is missing among [tools] of agent [agentName], or ambiguous. */
        internal fun starterUnavailableReason(
            agentName: String,
            tools: Collection<StandardTool<*>>,
            starterMatches: List<StandardTool<*>>,
        ): String =
            if (starterMatches.isEmpty()) {
                "The '${FreeCaseStarterForUserTool.TOOL_NAME}' tool is not available to agent '$agentName' " +
                    "(available: ${tools.map { it.name }}). " +
                    "Bind a CASE integration to the agent, granting FreeCaseStarterForUser (the user who triggers the loop must be " +
                    "an ADMIN of the namespace to start cases for other users)."
            } else {
                "The '${FreeCaseStarterForUserTool.TOOL_NAME}' tool is ambiguous for agent '$agentName': " +
                    "${starterMatches.map { it.name }}. Grant it through a single CASE integration."
            }
    }
}

/** What the start of a case for one entity came to, as the loop counts it (see [LoopWorkflowRunnerService.startOutcome]). */
internal sealed interface ItemOutcome {
    data class Started(
        val caseId: UUID,
    ) : ItemOutcome

    data object UnknownExecutionOutcome : ItemOutcome

    data object NoAgentAccess : ItemOutcome

    data object Failed : ItemOutcome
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
 * The `entityType` of the search hit target that designates the end user, whose `entityId` is their external id.
 * Like [SearchResult], this is the loop's own coupling to the Whoz search tools (V0).
 */
private const val USER_TARGET_TYPE = "User"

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
