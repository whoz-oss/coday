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
import io.whozoss.agentos.casePlugin.CaseStarterRefusal
import io.whozoss.agentos.casePlugin.CaseStarterRefusedException
import io.whozoss.agentos.casePlugin.CaseStarterService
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
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID
import kotlin.time.TimeSource

/**
 * What a test run is asked to simulate: the content of a scheduled prompt, which does not have to be saved.
 *
 * @param callerUserId The user who asks for the test run: they get ADMIN on the case that holds its result.
 * @param agentConfigId The loop agent of the scheduled prompt.
 * @param promptContent The content of the scheduled prompt, set as `act.prompt` of the flow configuration as the
 *   scheduler does.
 * @param flowConfiguration The flow configuration of the scheduled prompt, a JSON object.
 * @param name The name of the scheduled prompt, shown in the title of the case. Optional.
 */
data class LoopTestRunRequest(
    val namespaceId: UUID,
    val callerUserId: UUID,
    val agentConfigId: UUID,
    val promptContent: String,
    val flowConfiguration: JsonNode,
    val name: String? = null,
)

/** The case holding a test run, and what the simulated loop concluded ([LoopRunOutcome.Aborted] or a simulated [LoopRunOutcome.Completed]). */
data class LoopTestRunResult(
    val caseId: UUID,
    val outcome: LoopRunOutcome,
)

/**
 * Simulates a run of a loop agent (see [io.whozoss.agentos.agent.AgentLoop]) without starting anything for anyone:
 * a **test run**. It answers "what would this scheduled prompt do if it ran now?".
 *
 * It is independent of [LoopWorkflowRunnerService.run]: it does not queue any tool call and starts no case. It reuses
 * the pieces of the real run instead of copying them, so that the two stay aligned:
 * - the loop user is the single user the loop agent is deployed to ([ScheduledPromptUserRunRepository.findTargetUserIds],
 *   the read-only twin of what the scheduler resolves), and several users are refused as the scheduler refuses them;
 * - the loop agent and its tools are resolved by [AgentService] for that user, as the loop tool workers do, so a
 *   problem of tool access shows up here too;
 * - SEARCH is [SearchStep], with the same pagination and limits ([LimitsConfigProperties.agentLoopMaxItems],
 *   [LimitsConfigProperties.agentLoopMaxPages]); the search tool is called directly, not through the queue;
 * - ACT resolves the end user of each entity with [LoopWorkflowRunnerService.buildActInput], then asks
 *   [CaseStarterService.checkCanStart], the decision rules of a real start, as the loop user. Nothing is started and
 *   no user context provider is called, so what only fails at start time (the context of a user that cannot be
 *   resolved, the agent allowlist of the integration that provides the start tool) is not predicted.
 *
 * The result is ONE case, written the way the parent case of a real run looks: the user message carrying the flow
 * configuration, the search tool calls and their results, and the summary of the loop agent (worded as a simulation).
 * Its events are stored directly, with [CaseEventService]: no message goes through [CaseService.addMessage], so no
 * agent is launched. The case ends [CaseStatus.IDLE], the caller is its ADMIN, and it is linked to no scheduled prompt.
 *
 * **The search tool runs for real**, as the loop user, exactly as in a real run: only the start of the cases is
 * simulated. A search tool must therefore be read-only, which is what a loop search is expected to be.
 *
 * Problems with the request itself (unknown or non-loop agent, no or several deployed users, invalid flow
 * configuration) are refused before any case exists. Problems met while simulating (agent that cannot be resolved,
 * missing tool, failing search) are written in the case as a warning, like a real run that aborts.
 */
@Service
class LoopTestRunService(
    private val objectMapper: ObjectMapper,
    private val userService: UserService,
    private val limitsConfig: LimitsConfigProperties,
    private val agentConfigService: AgentConfigService,
    private val agentService: AgentService,
    private val subCaseManager: SubCaseManager,
    private val userRunRepository: ScheduledPromptUserRunRepository,
    private val caseStarterService: CaseStarterService,
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
    private val permissionService: PermissionService,
) {
    private val searchStep = SearchStep(objectMapper = objectMapper, limitsConfig = limitsConfig)

    /**
     * Runs the simulation and returns the case that holds it.
     *
     * @throws ResourceNotFoundException when the agent does not exist in the namespace.
     * @throws UnprocessableEntityException when the request cannot be simulated (see the class KDoc).
     */
    suspend fun run(request: LoopTestRunRequest): LoopTestRunResult {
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
        try {
            permissionService.grantPermission(
                userId = request.callerUserId.toString(),
                entityType = EntityType.CASE,
                entityId = case.id.toString(),
                relation = PermissionRelation.ADMIN,
            )
            val journal = Journal(namespaceId = case.namespaceId, caseId = case.id)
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

            val outcome = simulate(agentConfig, loopUser, payload, case, journal)

            journal.add(conclusion(journal, agentConfig, outcome))
            journal.add(
                AgentFinishedEvent(
                    namespaceId = journal.namespaceId,
                    caseId = journal.caseId,
                    timestamp = journal.nextTimestamp(),
                    agentId = agentConfig.id,
                    agentName = agentConfig.name,
                ),
            )
            // Stored directly: nothing here may launch an agent.
            journal.events.forEach { caseEventService.create(it) }
            finish(case, journal.events)
            logger.info { "[LoopTestRun] case ${case.id} written (agent='${agentConfig.name}', user=${loopUser.id})" }
            return LoopTestRunResult(caseId = case.id, outcome = outcome)
        } catch (e: Exception) {
            logger.warn(e) { "[LoopTestRun] failed, deleting case ${case.id}" }
            runCatching { caseService.delete(case.id) }
                .onFailure { logger.warn(it) { "[LoopTestRun] could not delete the half-written case ${case.id}" } }
            throw e
        }
    }

    // -------------------------------------------------------------------------
    // Request checks, before any case exists
    // -------------------------------------------------------------------------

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
    // The simulation
    // -------------------------------------------------------------------------

    private suspend fun simulate(
        agentConfig: AgentConfig,
        loopUser: User,
        payload: AgentLoopPayload,
        case: Case,
        journal: Journal,
    ): LoopRunOutcome {
        val executionContext =
            AgentExecutionContext(
                namespaceId = case.namespaceId,
                caseId = case.id,
                caseCreatedAt = case.metadata.created,
                userId = loopUser.id,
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
        if (starterMatches.singleOrNull() == null) {
            return LoopRunOutcome.Aborted(
                LoopWorkflowRunnerService.starterUnavailableReason(agent.name, agent.tools, starterMatches),
            )
        }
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
        val search =
            searchStep.run(
                search = payload.search,
                context = runContext,
                callTool = { tool, _, args -> callDirectly(tool, args, executionContext.toToolContext(loopUser.externalId, agent.name), journal) },
                shouldContinue = { true },
            )
        return when (search) {
            is SearchStepOutcome.Failure -> LoopRunOutcome.Aborted(search.reason)
            is SearchStepOutcome.Success -> decideActs(search, payload, loopUser, case.namespaceId)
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
     * The ACT phase, decided and not executed: for each entity up to [LimitsConfigProperties.agentLoopMaxItems], the
     * end user as the real run resolves them, then the decision rules of a real start, as the loop user.
     */
    private fun decideActs(
        search: SearchStepOutcome.Success,
        payload: AgentLoopPayload,
        loopUser: User,
        namespaceId: UUID,
    ): LoopRunOutcome.Completed {
        val maxItems = limitsConfig.agentLoopMaxItems
        val items = search.search.items
        var noAgentAccess = 0
        var refused = 0
        val wouldStart = mutableListOf<String>()
        for (item in items.tak(maxItems)) {
            val input = LoopWorkflowRunnerService.buildActInput(item = item, act = payload.act, userService = userService)
            if (input == null) {
                // Counted as the real run counts it: an entity with no matching end user is one with no agent access.
                noAgentAccess++
                continue
            }
            try {
                caseStarterService.checkCanStart(
                    callerUserId = loopUser.id,
                    namespaceId = namespaceId,
                    targetUserId = UUID.fromString(input.userId),
                    agentName = payload.act.agentName,
                )
                wouldStart += "entity '${item.entityId}' for user ${input.userId}"
            } catch (refusal: CaseStarterRefusedException) {
                if (refusal.reason == CaseStarterRefusal.AGENT_NOT_AVAILABLE) noAgentAccess++ else refused++
            }
        }
        return LoopRunOutcome.Completed(
            searchTool = payload.search.tool,
            returned = items.size,
            pages = search.search.pages,
            totalCount = search.search.totalCount,
            searchStop = search.stop,
            duplicates = search.search.duplicates,
            startedCaseIds = emptyList(),
            noAgentAccess = noAgentAccess,
            failed = refused,
            overLimit = (items.size - maxItems).coerceAtLeast(0),
            maxItems = maxItems,
            maxPages = limitsConfig.agentLoopMaxPages,
            targetAgent = payload.act.agentName,
            interrupted = false,
            searchFailure = search.failure,
            simulatedStarts = wouldStart,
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

    /**
     * The events of the case, in order, with strictly increasing timestamps: events are read back ordered by
     * timestamp, and a tie would be broken by their random ids.
     */
    private class Journal(
        val namespaceId: UUID,
        val caseId: UUID,
    ) {
        val events = mutableListOf<CaseEvent>()
        private var clock: Instant = Instant.now()

        fun nextTimestamp(): Instant = clock.also { clock = clock.plusMillis(1) }

        fun add(event: CaseEvent) {
            events += event
        }
    }

    companion object : KLogging() {
        /** Maximum length of the title of the case. */
        private const val MAX_TITLE_LENGTH = 80
    }
}
