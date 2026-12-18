package io.whozoss.agentos.workflow

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.AgentLoop
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.LoopToolRequestRepository
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.caseFlow.SessionContextKeys
import io.whozoss.agentos.casePlugin.FreeCaseStarterForUserTool
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.delegation.SubCaseManager
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.scheduledPrompt.ScheduledPromptUserRunRepository
import io.whozoss.agentos.scheduledPrompt.flowConfigurationWithPrompt
import io.whozoss.agentos.scheduledPrompt.loopAgentReachesSeveralUsersMessage
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.api.scheduledPrompt.ScheduledPromptTestRunRequest
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import io.whozoss.agentos.util.coRunCatching
import io.whozoss.agentos.util.tak
import kotlinx.coroutines.CancellationException
import mu.KLogging
import org.springframework.context.annotation.Lazy
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID
import kotlin.time.TimeSource

/**
 * What a test run is asked to do: the content of a scheduled prompt, which does not have to be saved.
 *
 * @param callerUserId The user who asks for the test run: they get ADMIN on the case that holds its result.
 * @param agentConfigId The loop agent of the scheduled prompt.
 * @param promptContent The content of the scheduled prompt, set as `act.prompt` of the flow configuration as the
 *   scheduler does.
 * @param flowConfiguration The flow configuration of the scheduled prompt, a JSON object.
 * @param name The name of the scheduled prompt, shown in the title of the case. Optional.
 * @param maxCases The number of started cases at which the run stops. Null: [ScheduledPromptTestRunRequest.DEFAULT_MAX_CASES].
 *   At most [ScheduledPromptTestRunRequest.MAX_CASES_LIMIT].
 */
data class LoopTestRunRequest(
    val namespaceId: UUID,
    val callerUserId: UUID,
    val agentConfigId: UUID,
    val promptContent: String,
    val flowConfiguration: JsonNode,
    val name: String? = null,
    val maxCases: Int? = null,
)

/**
 * The case holding a test run, and what the loop concluded: [LoopRunOutcome.Completed], or [LoopRunOutcome.Aborted]
 * when the run could not proceed or failed midway (cases already started are then real and keep running).
 */
data class LoopTestRunResult(
    val caseId: UUID,
    val outcome: LoopRunOutcome,
)

/**
 * Runs a loop agent (see [io.whozoss.agentos.agent.AgentLoop]) **for real, on a small sample**: a **test run**. The
 * search runs, then the loop starts REAL cases for the first entities, until [LoopTestRunRequest.maxCases] cases were
 * started, so that the conversations the agent produces can be read.
 *
 * It is independent of [LoopWorkflowRunnerService.run]: no tool call goes through the [LoopToolQueue] (so the
 * execution window of the queue never applies) and the run is synchronous. It reuses the pieces of the real run
 * instead of copying them, so that the two stay aligned:
 * - the loop user is the single user the loop agent is deployed to ([ScheduledPromptUserRunRepository.findTargetUserIds],
 *   the read-only twin of what the scheduler resolves), and several users are refused as the scheduler refuses them;
 * - the loop agent and its tools are resolved by [AgentService] for that user, as the loop tool workers do, so a
 *   problem of tool access shows up here too;
 * - SEARCH is [SearchStep], with the same pagination and limits ([LimitsConfigProperties.agentLoopMaxItems],
 *   [LimitsConfigProperties.agentLoopMaxPages]); the search tool is called directly, not through the queue;
 * - ACT builds the input of each entity with [LoopWorkflowRunnerService.buildActInput] and calls the
 *   `FreeCaseStarterForUser` tool directly, one entity at a time, as the loop user, with the same context as the
 *   search calls (which carries the events of the case, so the tool knows its calling case). Its result is read by
 *   [LoopWorkflowRunnerService.startOutcome], as in the real run. The run stops as soon as `maxCases` cases were
 *   started; refused and failed entities do not count, and the tool is called for them. The entities not looked at
 *   after stopping are reported as not processed.
 *
 * The result is ONE case, written the way the parent case of a real run looks: the user message carrying the flow
 * configuration, the search and start tool calls and their results, and the summary of the loop agent, which lists the
 * ids of the started cases. The started cases are real top-level cases whose origin is that case. Its events are
 * stored directly, with [CaseEventService]: no message goes through [CaseService.addMessage], so no agent is launched
 * for the parent case. It ends [CaseStatus.IDLE], the caller is its ADMIN, and it is linked to no scheduled prompt.
 *
 * **Everything runs for real**, as the loop user: a search tool is expected to be read-only, and the started cases run
 * their agent and keep running on their own, whatever happens to the test run.
 *
 * Problems with the request itself (unknown or non-loop agent, no or several deployed users, invalid flow
 * configuration, `maxCases` out of range) are refused before any case exists. Problems met while running (agent that
 * cannot be resolved, missing tool, failing search) are written in the case as a warning, like a real run that aborts.
 *
 * **Failure safety.** If something throws once at least one case was started, the parent case is NOT deleted: it is the
 * only trace of where the started cases come from. What happened so far is written in it, with a warning giving the
 * reason, it ends IDLE, and the result is [LoopRunOutcome.Aborted]. The parent case is deleted only when nothing real
 * was started.
 *
 * [subCaseManager] is a `@Lazy` proxy, as [io.whozoss.agentos.casePlugin.CaseStarterService] does for its case service:
 * it is only needed once a run resolves the loop agent, and it is implemented by the same bean as [CaseService], so
 * resolving it eagerly would make this service impossible to build in a context where that bean is replaced by a mock.
 */
@Service
class LoopTestRunService(
    private val objectMapper: ObjectMapper,
    private val userService: UserService,
    private val limitsConfig: LimitsConfigProperties,
    private val agentConfigService: AgentConfigService,
    private val agentService: AgentService,
    @Lazy private val subCaseManager: SubCaseManager,
    private val userRunRepository: ScheduledPromptUserRunRepository,
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
    private val permissionService: PermissionService,
) {
    private val searchStep = SearchStep(objectMapper = objectMapper, limitsConfig = limitsConfig)

    /**
     * Runs the loop on a sample and returns the case that holds it.
     *
     * @throws ResourceNotFoundException when the agent does not exist in the namespace.
     * @throws UnprocessableEntityException when the request cannot be run (see the class KDoc).
     */
    suspend fun run(request: LoopTestRunRequest): LoopTestRunResult {
        val maxCases = resolveMaxCases(request)
        val agentConfig = resolveLoopAgentConfig(request)
        val loopUser = resolveSingleLoopUser(request.namespaceId, agentConfig)
        val flowConfiguration = flowConfigurationOf(request)
        val payload =
            try {
                parseLoopPayload(objectMapper, objectMapper.valueToTree(flowConfiguration), "flowConfiguration of the test run")
            } catch (e: InvalidLoopPayloadException) {
                throw UnprocessableEntityException(e.message ?: "Invalid flowConfiguration")
            }

        val case = caseService.create(Case(namespaceId = request.namespaceId, title = titleOf(request)))
        val journal = Journal(namespaceId = case.namespaceId, caseId = case.id)
        // Filled as the cases start, so that a failure can tell whether anything real exists.
        val startedCaseIds = mutableListOf<UUID>()
        try {
            permissionService.grantPermission(
                userId = request.callerUserId.toString(),
                entityType = EntityType.CASE,
                entityId = case.id.toString(),
                relation = PermissionRelation.ADMIN,
            )
            journal.add(userMessage(journal, agentConfig, loopUser, request, flowConfiguration))
            journal.add(
                AgentSelectedEvent(
                    namespaceId = journal.namespaceId,
                    caseId = journal.caseId,
                    timestamp = journal.nextTimestamp(),
                    agentId = UUID.nameUUIDFromBytes(agentConfig.name.toByteArray()),
                    agentName = agentConfig.name,
                ),
            )
            journal.add(
                AgentRunningEvent(
                    namespaceId = journal.namespaceId,
                    caseId = journal.caseId,
                    timestamp = journal.nextTimestamp(),
                    agentId = agentConfig.id,
                    agentName = agentConfig.name,
                ),
            )

            val outcome = runLoop(agentConfig, loopUser, payload, case, journal, maxCases, startedCaseIds)

            journal.add(conclusion(journal, agentConfig, outcome))
            journal.add(agentFinished(journal, agentConfig))
            // Stored directly: nothing here may launch an agent.
            persist(journal)
            finish(case, journal.events)
            logger.info {
                "[LoopTestRun] case ${case.id} written (agent='${agentConfig.name}', user=${loopUser.id}, started=${startedCaseIds.size})"
            }
            return LoopTestRunResult(caseId = case.id, outcome = outcome)
        } catch (e: Exception) {
            if (startedCaseIds.isEmpty()) {
                logger.warn(e) { "[LoopTestRun] failed before any case was started, deleting case ${case.id}" }
                runCatching { caseService.delete(case.id) }
                    .onFailure { logger.warn(it) { "[LoopTestRun] could not delete the half-written case ${case.id}" } }
                throw e
            }
            logger.error(e) {
                "[LoopTestRun] failed after ${startedCaseIds.size} case(s) were started, keeping case ${case.id}: $startedCaseIds"
            }
            val kept = keepAfterFailure(case, journal, agentConfig, startedCaseIds, e)
            if (e is CancellationException) throw e
            return kept
        }
    }

    // -------------------------------------------------------------------------
    // Request checks, before any case exists
    // -------------------------------------------------------------------------

    private fun resolveMaxCases(request: LoopTestRunRequest): Int {
        val maxCases = request.maxCases ?: ScheduledPromptTestRunRequest.DEFAULT_MAX_CASES
        if (maxCases !in 1..ScheduledPromptTestRunRequest.MAX_CASES_LIMIT) {
            throw UnprocessableEntityException(
                "maxCases must be between 1 and ${ScheduledPromptTestRunRequest.MAX_CASES_LIMIT}, got $maxCases.",
            )
        }
        return maxCases
    }

    private fun resolveLoopAgentConfig(request: LoopTestRunRequest): AgentConfig {
        val config =
            agentConfigService
                .findById(request.agentConfigId)
                ?.takeIf { !it.metadata.removed && (it.namespaceId == null || it.namespaceId == request.namespaceId) }
                ?: throw ResourceNotFoundException("Agent ${request.agentConfigId} not found")
        if (config.resolvedExecutionMode != ExecutionMode.LOOP) {
            throw UnprocessableEntityException(
                "Agent '${config.name}' is ${config.resolvedExecutionMode}, not LOOP: only a loop agent can be tested.",
            )
        }
        return config
    }

    /** The one user the loop agent is deployed to; the scheduler's rule, read without writing. */
    private fun resolveSingleLoopUser(
        namespaceId: UUID,
        agentConfig: AgentConfig,
    ): User {
        val userIds = userRunRepository.findTargetUserIds(agentConfig.id, namespaceId)
        return when (userIds.size) {
            0 ->
                throw UnprocessableEntityException(
                    "The loop agent '${agentConfig.name}' is deployed to no user (it must be enabled and deployed to a " +
                        "user group or to the namespace), so a run would do nothing. Deploy the loop agent to a single user.",
                )
            1 ->
                userService.findById(userIds.single())
                    ?: throw UnprocessableEntityException("The user the loop agent is deployed to no longer exists.")
            else -> throw UnprocessableEntityException(loopAgentReachesSeveralUsersMessage(userIds.size))
        }
    }

    private fun flowConfigurationOf(request: LoopTestRunRequest): Map<String, Any?> =
        try {
            objectMapper.flowConfigurationWithPrompt(request.flowConfiguration, request.promptContent)
        } catch (e: IllegalStateException) {
            throw UnprocessableEntityException(e.message ?: "Invalid flowConfiguration")
        }

    private fun titleOf(request: LoopTestRunRequest): String =
        "Test run: ${request.name?.takeIf { it.isNotBlank() } ?: request.promptContent}".take(MAX_TITLE_LENGTH)

    // -------------------------------------------------------------------------
    // The run
    // -------------------------------------------------------------------------

    /**
     * SEARCH, then ACT on a sample. [startedCaseIds] receives the id of each case as soon as it is started, so that the
     * caller still knows what exists if this throws.
     */
    private suspend fun runLoop(
        agentConfig: AgentConfig,
        loopUser: User,
        payload: AgentLoopPayload,
        case: Case,
        journal: Journal,
        maxCases: Int,
        startedCaseIds: MutableList<UUID>,
    ): LoopRunOutcome {
        val executionContext =
            AgentExecutionContext(
                namespaceId = case.namespaceId,
                caseId = case.id,
                caseCreatedAt = case.metadata.created,
                userId = loopUser.id,
                // Read at each tool call: the journal already holds the user message, whose case is the calling case
                // the start tool reads from the context, and it holds the calls made so far.
                caseEventsProvider = { journal.events.toList() },
                deferredToolExecution = true,
            )
        val agent =
            coRunCatching { agentService.findAgentByName(agentConfig.name, executionContext, subCaseManager) }
                .getOrElse { e ->
                    logger.warn(e) { "[LoopTestRun] could not resolve loop agent '${agentConfig.name}'" }
                    return LoopRunOutcome.Aborted("The loop agent could not be resolved for its user: ${e.message}")
                }
        if (agent !is AgentLoop) return LoopRunOutcome.Aborted("Agent '${agentConfig.name}' did not resolve to a loop agent.")

        val starterMatches = lookupTool(agent.tools, FreeCaseStarterForUserTool.TOOL_NAME)
        val starterTool =
            starterMatches.singleOrNull()
                ?: return LoopRunOutcome.Aborted(
                    LoopWorkflowRunnerService.starterUnavailableReason(agent.name, agent.tools, starterMatches),
                )
        val runContext =
            LoopRunContext(
                namespaceId = case.namespaceId,
                caseId = case.id,
                agentName = agent.name,
                triggerUser = loopUser,
                tools = agent.tools,
                agentId = agent.id,
                runId = case.id,
                publishEvent = {},
            )
        // The tool context of every direct call: the loop user, and the events of the case so far.
        fun toolContext(): ToolContext = executionContext.toToolContext(loopUser.externalId, agent.name)
        val search =
            searchStep.run(
                search = payload.search,
                context = runContext,
                callTool = { tool, _, args -> callDirectly(tool, args, toolContext(), journal) },
                shouldContinue = { true },
            )
        return when (search) {
            is SearchStepOutcome.Failure -> LoopRunOutcome.Aborted(search.reason)
            is SearchStepOutcome.Success ->
                actOnSample(
                    search = search,
                    payload = payload,
                    starterTool = starterTool,
                    toolContext = ::toolContext,
                    journal = journal,
                    maxCases = maxCases,
                    startedCaseIds = startedCaseIds,
                )
        }
    }

    /**
     * One call of [tool], made here instead of through the queue, and recorded in [journal] as the request and
     * response events a real call leaves in the case.
     */
    private suspend fun callDirectly(
        tool: StandardTool<*>,
        args: String,
        baseContext: ToolContext,
        journal: Journal,
    ): ToolExecutionResult {
        val id = UUID.randomUUID()
        journal.add(
            ToolRequestEvent(
                metadata = EntityMetadata(id = id),
                namespaceId = journal.namespaceId,
                caseId = journal.caseId,
                timestamp = journal.nextTimestamp(),
                toolRequestId = id.toString(),
                toolName = tool.name,
                args = args,
            ),
        )
        val started = TimeSource.Monotonic.markNow()
        val result =
            try {
                tool.executeWithJson(args, baseContext.copy(toolRequestId = id.toString()))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "[LoopTestRun] tool '${tool.name}' failed" }
                ToolExecutionResult.error("Tool '${tool.name}' failed: ${e.message}")
            }
        journal.add(
            ToolResponseEvent(
                namespaceId = journal.namespaceId,
                caseId = journal.caseId,
                timestamp = journal.nextTimestamp(),
                toolRequestId = id.toString(),
                toolName = tool.name,
                output = MessageContent.Text(result.output),
                success = result.success,
                durationMs = started.elapsedNow().inWholeMilliseconds,
                toolMetadata = result.errorType?.let { result.metadata + (LoopToolRequestRepository.ERROR_TYPE_KEY to it) } ?: result.metadata,
                images = result.images,
                structuredOutput = result.structuredOutput,
            ),
        )
        return result
    }

    /**
     * The ACT phase, for real, on a sample: for each entity up to [LimitsConfigProperties.agentLoopMaxItems], in order,
     * the input as the real run builds it, then one direct call of [starterTool], read as the real run reads it. It
     * stops as soon as [maxCases] cases were started. An entity with no matching end user is counted, as the real run
     * counts it, as one with no agent access; it does not call the tool.
     */
    private suspend fun actOnSample(
        search: SearchStepOutcome.Success,
        payload: AgentLoopPayload,
        starterTool: StandardTool<*>,
        toolContext: () -> ToolContext,
        journal: Journal,
        maxCases: Int,
        startedCaseIds: MutableList<UUID>,
    ): LoopRunOutcome.Completed {
        val maxItems = limitsConfig.agentLoopMaxItems
        val items = search.search.items
        var noAgentAccess = 0
        var failed = 0
        var unknownOutcome = 0
        for (item in items.tak(maxItems)) {
            if (startedCaseIds.size >= maxCases) break
            val input = LoopWorkflowRunnerService.buildActInput(item = item, act = payload.act, userService = userService)
            if (input == null) {
                noAgentAccess++
                continue
            }
            val result = callDirectly(starterTool, objectMapper.writeValueAsString(input), toolContext(), journal)
            when (val outcome = LoopWorkflowRunnerService.startOutcome(result, item, journal.caseId, objectMapper)) {
                is ItemOutcome.Started -> startedCaseIds += outcome.caseId
                ItemOutcome.NoAgentAccess -> noAgentAccess++
                ItemOutcome.Failed -> failed++
                ItemOutcome.UnknownExecutionOutcome -> unknownOutcome++
            }
        }
        return LoopRunOutcome.Completed(
            searchTool = payload.search.tool,
            returned = items.size,
            pages = search.search.pages,
            totalCount = search.search.totalCount,
            searchStop = search.stop,
            duplicates = search.search.duplicates,
            startedCaseIds = startedCaseIds.toList(),
            noAgentAccess = noAgentAccess,
            failed = failed,
            overLimit = (items.size - maxItems).coerceAtLeast(0),
            maxItems = maxItems,
            maxPages = limitsConfig.agentLoopMaxPages,
            targetAgent = payload.act.agentName,
            interrupted = false,
            searchFailure = search.failure,
            unknownOutcome = unknownOutcome,
            caseLimit = maxCases,
        )
    }

    // -------------------------------------------------------------------------
    // The events of the case
    // -------------------------------------------------------------------------

    /** The first message, as the scheduler sends it: `@agent content`, with the flow configuration as session context. */
    private fun userMessage(
        journal: Journal,
        agentConfig: AgentConfig,
        loopUser: User,
        request: LoopTestRunRequest,
        flowConfiguration: Map<String, Any?>,
    ) = MessageEvent(
        namespaceId = journal.namespaceId,
        caseId = journal.caseId,
        timestamp = journal.nextTimestamp(),
        actor = Actor(id = loopUser.id.toString(), displayName = loopUser.displayName(), role = ActorRole.USER),
        content = listOf(MessageContent.Text("@${agentConfig.name} ${request.promptContent}")),
        sessionContext = mapOf(SessionContextKeys.FLOW_CONFIGURATION to flowConfiguration),
    )

    /** What the loop agent reports at the end of its turn: its summary, or a warning when the run aborts. */
    private fun conclusion(
        journal: Journal,
        agentConfig: AgentConfig,
        outcome: LoopRunOutcome,
    ): CaseEvent =
        when (outcome) {
            is LoopRunOutcome.Aborted ->
                WarnEvent(
                    namespaceId = journal.namespaceId,
                    caseId = journal.caseId,
                    timestamp = journal.nextTimestamp(),
                    message = "AgentLoop '${agentConfig.name}': ${outcome.reason}",
                )
            is LoopRunOutcome.Completed ->
                MessageEvent(
                    namespaceId = journal.namespaceId,
                    caseId = journal.caseId,
                    timestamp = journal.nextTimestamp(),
                    actor = Actor(id = agentConfig.id.toString(), displayName = agentConfig.name, role = ActorRole.AGENT),
                    content = listOf(MessageContent.Text(outcome.summary())),
                )
        }

    private fun agentFinished(
        journal: Journal,
        agentConfig: AgentConfig,
    ) = AgentFinishedEvent(
        namespaceId = journal.namespaceId,
        caseId = journal.caseId,
        timestamp = journal.nextTimestamp(),
        agentId = agentConfig.id,
        agentName = agentConfig.name,
    )

    /** Stores the events of [journal] not stored yet, in order. */
    private fun persist(journal: Journal) {
        while (journal.persistedCount < journal.events.size) {
            caseEventService.create(journal.events[journal.persistedCount])
            journal.persistedCount++
        }
    }

    /**
     * Ends the case [CaseStatus.IDLE], like a case whose turn finished. [CaseService.create] left a live runtime for
     * it: it is given the events (so a later message sees them) and its in-memory status goes through PENDING to IDLE
     * without running anything, because the idle eviction of the runtime watches that status and would otherwise never
     * release it. Without a live runtime, the status is just updated.
     */
    private fun finish(
        case: Case,
        events: List<CaseEvent>,
    ) {
        val runtime = caseService.findActiveRuntime(case.id)
        if (runtime == null) {
            caseService.update(case.copy(status = CaseStatus.IDLE))
        } else {
            runtime.pushEvents(events)
            runtime.claimPending()
            runtime.claimCancelPending()?.let(runtime::publishStatus)
        }
    }

    /**
     * Keeps the parent case of cases that were really started: writes what happened so far, with a warning giving the
     * reason, and ends it IDLE. Best effort: a failure here is logged, not thrown, so the caller still reports the cases.
     */
    private fun keepAfterFailure(
        case: Case,
        journal: Journal,
        agentConfig: AgentConfig,
        startedCaseIds: List<UUID>,
        failure: Exception,
    ): LoopTestRunResult {
        val outcome =
            LoopRunOutcome.Aborted(
                "The test run failed after ${startedCaseIds.size} case(s) were started, which keep running " +
                    "(started cases: ${startedCaseIds.joinToString()}): ${failure.message ?: failure::class.simpleName}",
            )
        runCatching {
            // The failure may have come after the end of the turn was recorded: the warning goes before the end.
            journal.dropUnpersistedFinish()
            journal.add(conclusion(journal, agentConfig, outcome))
            if (journal.events.none { it is AgentFinishedEvent }) journal.add(agentFinished(journal, agentConfig))
            persist(journal)
        }.onFailure { logger.error(it) { "[LoopTestRun] could not write what happened in case ${case.id}" } }
        runCatching { finish(case, journal.events) }
            .onFailure { logger.error(it) { "[LoopTestRun] could not end case ${case.id}" } }
        return LoopTestRunResult(caseId = case.id, outcome = outcome)
    }

    /**
     * The events of the case, in order, with strictly increasing timestamps: events are read back ordered by
     * timestamp, and a tie would be broken by their random ids. Each timestamp is the time the event is made, pushed
     * forward by 1 ms only when needed to stay strictly increasing, so the case never ends stamped far in the future
     * (a message sent right after the run must sort after the events of the run). [persistedCount] events were
     * stored so far.
     */
    private class Journal(
        val namespaceId: UUID,
        val caseId: UUID,
    ) {
        val events = mutableListOf<CaseEvent>()
        var persistedCount = 0
        private var last: Instant = Instant.EPOCH

        fun nextTimestamp(): Instant {
            val next = maxOf(Instant.now(), last.plusMillis(1))
            last = next
            return next
        }

        fun add(event: CaseEvent) {
            events += event
        }

        /** Forgets the end-of-turn event if it was not stored yet, so that a later event can still come before it. */
        fun dropUnpersistedFinish() {
            events.subList(persistedCount, events.size).removeAll { it is AgentFinishedEvent }
        }
    }

    companion object : KLogging() {
        /** Maximum length of the title of the case. */
        private const val MAX_TITLE_LENGTH = 80
    }
}
