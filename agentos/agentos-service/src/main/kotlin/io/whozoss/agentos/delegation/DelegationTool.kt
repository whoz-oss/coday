package io.whozoss.agentos.delegation

import io.whozoss.agentos.caseFlow.CaseLiveView
import io.whozoss.agentos.logging.warnSafe
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseOutcome
import io.whozoss.agentos.sdk.caseEvent.SubCaseStartedEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mu.KLogging
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

/**
 * Internal tool that delegates one or more tasks to sub-agents by creating child [Case]s.
 *
 * All delegations are launched in parallel and the tool suspends until every sub-case
 * reaches [CaseStatus.IDLE] or a terminal status (or stays silent for its whole budget).
 * Results are aggregated into a JSON array — one entry per delegation — and returned
 * as a single [ToolExecutionResult]. The overall [ToolExecutionResult.success] is `true`
 * when at least one delegation succeeded.
 *
 * Each delegation entry in the response carries:
 * - `agentName` — the sub-agent that handled the task
 * - `subCaseId` — UUID of the created (or resumed) sub-case, usable for follow-up calls
 * - `success` — whether this individual delegation produced a usable result
 * - `result` — the last agent message text (when success and no pending question)
 * - `pendingQuestion` — the question text when the sub-agent is waiting for input
 * - `options` — optional list of choices for the pending question
 * - `error` — error description when success is false
 * - `maxIterationsReached` — the iteration limit the sub-agent reached before finishing; `result` is
 *   then its summary of the work so far, and resuming the sub-case lets it continue
 *
 * **Timeout** is an inactivity budget, applied independently to each sub-case: any activity of the
 * sub-case, or of a delegation it waits on, restarts it. Neither human cost confirmation nor a tool call in
 * progress counts: a running tool is bounded by its own timeout, and a build can stay silent for minutes.
 * A sub-case silent for the whole budget is stopped with its descendants and left IDLE, so the
 * delegating agent can resume it.
 *
 * **Resume**: a delegation with a non-null [Delegation.subCaseId] resumes an existing
 * IDLE sub-case instead of creating a new one.
 *
 * This tool is never registered globally. It is instantiated per-agent in
 * [io.whozoss.agentos.agent.AgentServiceImpl] only when
 * [io.whozoss.agentos.agentConfig.AgentConfig.subAgents] is non-empty.
 *
 * @param subCaseManager  Used to create, resume, and observe sub-cases.
 * @param parentCaseId     Case id of the delegating agent's case.
 * @param namespaceId      Namespace both cases belong to.
 * @param allowedAgents    Allowlist of agent names this tool may delegate to.
 * @param agentDescriptions Description of each allowed agent by name, listed in the tool description so the
 *                         model can pick the right delegate without guessing from the name. Missing or blank
 *                         entries are listed by name only.
 * @param loadCaseEvents   Lambda that loads persisted events for a case id.
 * @param timeoutMs        Max time a delegation waits without activity from its sub-case or nested delegations,
 *                         excluding cost confirmation.
 */
class DelegationTool(
    private val subCaseManager: SubCaseManager,
    private val parentCaseId: UUID,
    private val namespaceId: UUID,
    private val allowedAgents: List<String>,
    private val loadCaseEvents: suspend (UUID) -> List<CaseEvent>,
    private val timeoutMs: Long,
    private val eventLoadTimeoutMs: Long = EVENT_LOAD_TIMEOUT_MS,
    private val agentDescriptions: Map<String, String?> = emptyMap(),
    allowedModels: List<String> = emptyList(),
) : StandardTool<DelegationTool.Args> {
    private val models = allowedModels.map { it.trim() }.filter { it.isNotEmpty() }
        .distinctBy { it.lowercase(java.util.Locale.ROOT) }

    /**
     * A single delegation within the batch.
     *
     * @param agentName  Name of the sub-agent to delegate to (must be in [allowedAgents]).
     * @param task       Full, self-contained task description for the sub-agent.
     * @param subCaseId  Optional UUID of an existing IDLE sub-case to resume instead of
     *                   creating a new one.
     * @param model      Optional AI model (alias or API model name) for a NEW sub-case. Ignored when resuming:
     *                   a sub-case keeps the model it was created with.
     */
    data class Delegation(
        val agentName: String,
        val task: String,
        val subCaseId: UUID? = null,
        val model: String? = null,
    )

    data class Args(
        val delegations: List<Delegation>,
    )

    override val name = TOOL_NAME
    override val description: String =
        when {
            allowedAgents.isEmpty() -> {
                """
                No sub-agents are currently available for delegation. 
                Do not attempt to delegate — handle the request yourself or inform the user that no sub-agent can address it.
                """.trimIndent()
            }

            else -> {
                """
                Delegate one or more tasks to specialized sub-agents and wait for all results. 
                All delegations run in parallel — pass multiple entries to fan out work concurrently. 
                Sub-agents run autonomously; if one needs to ask a question, the question is returned so you can relay it or resolve it, then resume via subCaseId. 
                A result with maxIterationsReached is partial: the sub-agent hit its iteration limit and summarized its progress; resume via subCaseId to let it continue. 
                At most $MAX_PARALLEL_DELEGATIONS delegations per call.
                Writing a task: the sub-agent does not see this conversation, so each task must stand alone. State the goal and why you need it, give the paths, names and constraints you already know, say whether you expect research only or changes, and what form the answer should take. Never hand over the understanding itself ("based on your findings, fix it"): read the result, work out what it means, then write the next task with the specifics. 
                Several delegations at once suit independent reads and searches. A small question that takes a few reads is faster done yourself, and changes to the same files should go one delegation at a time. 
                To continue work a sub-agent has already started, resume its subCaseId: it keeps the files it read. Start a new delegation when the old context would mislead, for example for an independent review of work another agent just did. 
                A sub-agent's result says what it meant to do, not always what it did: check the actual changes before telling the user that work is done.
                Available agents:
                """.trimIndent() + "\n" + agentList() +
                    if (models.isNotEmpty()) "\nModels you may choose for a new sub-case: ${models.joinToString(", ")}." else ""
            }
        }
    override val version = "1.0.0"

    /**
     * A write: the task handed to a sub-agent is written by the model and the sub-agent runs with its own tools, so a
     * delegation after content from outside the platform has been read needs the user's confirmation like any write.
     */
    override fun getEffect(argsJson: String?, context: ToolContext?): ToolEffect = ToolEffect.WRITE
    override val paramType: Class<Args> = Args::class.java

    /** One line per allowed agent, `- name: description`, sorted by name so the prompt prefix stays stable. */
    private fun agentList(): String =
        allowedAgents.sortedBy { it.lowercase() }.joinToString("\n") { name ->
            val description = agentDescriptions[name]?.trim()?.takeIf { it.isNotEmpty() }
            if (description == null) "- $name" else "- $name: ${description.take(MAX_AGENT_DESCRIPTION_CHARS)}"
        }

    override val inputSchema: String =
        objectMapper
            .createObjectNode()
            .apply {
                put("type", "object")
                putObject("properties").apply {
                    putObject("delegations").apply {
                        put("type", "array")
                        put("description", "List of tasks to delegate. All run in parallel.")
                        putObject("items").apply {
                            put("type", "object")
                            putObject("properties").apply {
                                putObject("agentName").apply {
                                    put("type", "string")
                                    put("description", "Name of the sub-agent to delegate to.")
                                    putArray("enum").also { arr -> allowedAgents.forEach(arr::add) }
                                }
                                putObject("task").apply {
                                    put("type", "string")
                                    put("description", "Full, self-contained task description for the sub-agent.")
                                }
                                putObject("subCaseId").apply {
                                    put("type", "string")
                                    put("format", "uuid")
                                    put(
                                        "description",
                                        "Optional UUID of an existing IDLE sub-case to resume. " +
                                            "When provided, the task is injected as a new message instead of creating a new sub-case.",
                                    )
                                }
                                if (models.isNotEmpty()) {
                                    putObject("model").apply {
                                        put("type", "string")
                                        put("description", "Optional model for a new sub-case; ignored when resuming.")
                                        putArray("enum").also { arr -> models.forEach(arr::add) }
                                    }
                                }
                            }
                            putArray("required").add("agentName").add("task")
                        }
                    }
                }
                putArray("required").add("delegations")
            }.let { objectMapper.writeValueAsString(it) }

    override suspend fun execute(
        input: Args?,
        context: ToolContext,
    ): ToolExecutionResult {
        if (input == null || input.delegations.isEmpty()) {
            return ToolExecutionResult.error(
                output = "Delegation requires at least one entry in the delegations list.",
                errorType = "INVALID_INPUT",
            )
        }

        if (input.delegations.size > MAX_PARALLEL_DELEGATIONS) {
            return ToolExecutionResult.error(
                output =
                    "${input.delegations.size} delegations in one call; the limit is $MAX_PARALLEL_DELEGATIONS. " +
                        "Split them over several calls.",
                errorType = "INVALID_INPUT",
            )
        }

        val invalidAgents = input.delegations.map { it.agentName }.filter { it !in allowedAgents }
        if (invalidAgents.isNotEmpty()) {
            return ToolExecutionResult.error(
                output =
                    "${invalidAgents.size} Agent(s) (${
                        invalidAgents.take(10).joinToString(", ") { "'$it'" }
                    }) are not in the delegation allowlist. " +
                        "Allowed agents: ${allowedAgents.joinToString(", ")}.",
                errorType = "UNAUTHORIZED_AGENT",
            )
        }

        val invalidModels = input.delegations.filter { delegation ->
            delegation.subCaseId == null && delegation.model != null &&
                models.none { it.equals(delegation.model.trim(), ignoreCase = true) }
        }
        if (invalidModels.isNotEmpty()) {
            return ToolExecutionResult.error(
                output = "Model is not in the delegation model allowlist.",
                errorType = "UNAUTHORIZED_MODEL",
            )
        }

        val userId =
            context.userId
                ?: return ToolExecutionResult.error(
                    output = "Delegation requires a user context (userId is null).",
                    errorType = "MISSING_USER_CONTEXT",
                )
        val toolRequestId =
            context.toolRequestId
                ?: return ToolExecutionResult.error(
                    output = "Delegation requires the originating tool request id.",
                    errorType = "MISSING_TOOL_REQUEST_ID",
                )

        logger.info {
            "[DelegationTool] Launching ${input.delegations.size} delegation(s) in parallel " +
                "from parent case $parentCaseId (timeout=${timeoutMs}ms)"
        }

        // Run all delegations in parallel. Each delegation has its own timeout budget
        // so a single slow sub-case does not cancel the others — successful results are
        // preserved and only the timed-out ones are reported as failures.
        val results: List<DelegationResult> =
            coroutineScope {
                input.delegations
                    .map { delegation ->
                        async { runSingleDelegation(delegation, userId, toolRequestId) }
                    }.awaitAll()
            }

        val anySuccess = results.any { it.success }
        val output = objectMapper.writeValueAsString(results.map { it.toMap() })

        logger.info {
            "[DelegationTool] Batch complete: ${results.count { it.success }}/${results.size} succeeded"
        }

        return ToolExecutionResult(
            output = output,
            success = anySuccess,
        )
    }

    /**
     * Runs a single delegation: starts or resumes the sub-case, waits for completion,
     * loads events, and extracts the result. Never throws — errors are captured as
     * [DelegationResult.success] = false — except a cancellation of the parent run, which unwinds.
     *
     * The [timeoutMs] inactivity budget applies to this individual delegation. A timeout stops
     * the sub-case, leaving it resumable, and returns a failure result, leaving sibling delegations
     * unaffected.
     */
    private suspend fun runSingleDelegation(
        delegation: Delegation,
        userId: UUID,
        toolRequestId: String,
    ): DelegationResult {
        val delegationId = UUID.randomUUID()
        val agentName = delegation.agentName
        val resumed = delegation.subCaseId != null
        val subCase =
            runCatching {
                delegation.subCaseId?.let { subCaseId ->
                    subCaseManager.resumeSubCase(subCaseId, parentCaseId, agentName, delegation.task, userId, allowedAgents)
                } ?: subCaseManager.startSubCase(
                parentCaseId, namespaceId, agentName, delegation.task, userId,
                delegation.model?.let { requested -> models.firstOrNull { it.equals(requested.trim(), ignoreCase = true) } },
            )
            }.getOrElse { error ->
                // Starting a sub-case builds an agent, a context and a model call: its failure can carry their content.
                logger.warnSafe(error) { "[DelegationTool] Failed to start sub-case for '$agentName'" }
                return DelegationResult(
                    agentName,
                    delegation.subCaseId,
                    delegationId,
                    toolRequestId,
                    false,
                    error = "Failed to start sub-case: ${error.message}",
                    errorType = "START_FAILED",
                )
            }
        val subCaseId = subCase.id
        subCaseManager.emitParentEvent(
            SubCaseStartedEvent(
                namespaceId = namespaceId,
                caseId = parentCaseId,
                delegationId = delegationId,
                toolRequestId = toolRequestId,
                subCaseId = subCaseId,
                agentName = agentName,
                task = delegation.task,
                resumed = resumed,
            ),
        )

        var outcome = SubCaseOutcome.ERROR
        var finishErrorType: String? = "DELEGATION_ERROR"
        return try {
            val finalStatus =
                awaitDelegationStatus(
                    liveView = subCase,
                    timeoutMs = timeoutMs,
                    onActivity = { subCaseManager.recordActivity(parentCaseId) },
                ) { subCaseManager.isCostPaused(subCaseId) || subCase.isToolRunning }
            if (finalStatus == null) {
                val error = stopSilentSubCase(subCase)
                outcome = SubCaseOutcome.TIMEOUT
                finishErrorType = "TIMEOUT"
                return DelegationResult(
                    agentName,
                    subCaseId,
                    delegationId,
                    toolRequestId,
                    false,
                    error = error,
                    errorType = finishErrorType,
                )
            }
            if (finalStatus.isTerminal()) {
                outcome = if (finalStatus == CaseStatus.KILLED) SubCaseOutcome.KILLED else SubCaseOutcome.ERROR
                finishErrorType = if (outcome == SubCaseOutcome.KILLED) null else "TERMINAL_STATUS"
                return DelegationResult(
                    agentName,
                    subCaseId,
                    delegationId,
                    toolRequestId,
                    false,
                    error = "Sub-case ended with status $finalStatus without producing a result.",
                    errorType = finishErrorType,
                )
            }
            val events =
                try {
                    withTimeout(eventLoadTimeoutMs) { loadCaseEvents(subCaseId) }
                } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                    outcome = SubCaseOutcome.ERROR
                    finishErrorType = "EVENT_LOAD_TIMEOUT"
                    return DelegationResult(
                        agentName,
                        subCaseId,
                        delegationId,
                        toolRequestId,
                        false,
                        error = "Sub-case completed but its event history could not be loaded in time.",
                        errorType = finishErrorType,
                    )
                }
            val lastQuestion = events.filterIsInstance<QuestionEvent>().lastOrNull()
            val lastAgentMessage = events.filterIsInstance<MessageEvent>().lastOrNull { it.actor.role == ActorRole.AGENT }
            val waiting =
                lastQuestion != null && (lastAgentMessage == null || events.indexOf(lastQuestion) > events.indexOf(lastAgentMessage))
            if (waiting) {
                outcome = SubCaseOutcome.WAITING_USER
                finishErrorType = null
                DelegationResult(
                    agentName,
                    subCaseId,
                    delegationId,
                    toolRequestId,
                    true,
                    pendingQuestion = lastQuestion.question,
                    options = lastQuestion.options,
                )
            } else {
                outcome = SubCaseOutcome.SUCCESS
                finishErrorType = null
                val lastRun = events.filterIsInstance<AgentFinishedEvent>().lastOrNull()
                DelegationResult(
                    agentName,
                    subCaseId,
                    delegationId,
                    toolRequestId,
                    true,
                    result = extractLastAgentMessage(events),
                    maxIterationsReached = lastRun?.maxIterationsReached,
                )
            }
        } catch (error: Exception) {
            outcome = SubCaseOutcome.ERROR
            // The parent run was stopped while waiting: not a delegation failure, keep unwinding.
            finishErrorType = if (currentCoroutineContext().isActive) "DELEGATION_ERROR" else "INTERRUPTED"
            currentCoroutineContext().ensureActive()
            DelegationResult(
                agentName,
                subCaseId,
                delegationId,
                toolRequestId,
                false,
                error = "Delegation failed: ${error.message}",
                errorType = finishErrorType,
            )
        } finally {
            subCaseManager.emitParentEvent(
                SubCaseFinishedEvent(
                    namespaceId = namespaceId,
                    caseId = parentCaseId,
                    delegationId = delegationId,
                    toolRequestId = toolRequestId,
                    subCaseId = subCaseId,
                    agentName = agentName,
                    outcome = outcome,
                    errorType = finishErrorType,
                ),
            )
        }
    }

    /**
     * Stops a sub-case that showed no activity for the whole budget, with its descendants, as the Stop
     * button does, and returns the error to report. A sub-case is reported resumable only once its turn
     * has fully ended (see [awaitStopped]), so that it already accepts the resume.
     */
    private suspend fun stopSilentSubCase(subCase: CaseLiveView): String {
        val subCaseId = subCase.id
        logger.warn { "[DelegationTool] Sub-case $subCaseId showed no activity for ${timeoutMs}ms, stopping" }
        val stopFailure = runCatching { subCaseManager.interruptCase(subCaseId) }.exceptionOrNull()
        stopFailure?.let { err ->
            logger.warnSafe(err) { "[DelegationTool] Failed to stop sub-case $subCaseId after timeout" }
        }
        val stoppedStatus = if (stopFailure == null) awaitStopped(subCase) else null
        val silent = "Sub-case showed no activity for ${timeoutMs / 1000}s"
        return when {
            stopFailure != null -> {
                "$silent and could not be stopped."
            }

            stoppedStatus == CaseStatus.IDLE -> {
                "$silent and was stopped. It is idle: delegate again with its subCaseId to resume it."
            }

            else -> {
                "$silent and was stopped."
            }
        }
    }

    /**
     * Waits, at most [STOP_SETTLE_TIMEOUT_MS], for a stopped sub-case's turn to end, and returns its status.
     * [CaseLiveView.status] turns IDLE before the status is persisted and before the turn releases the case:
     * until [CaseLiveView.isRunning] is false, a resume could be refused or left unprocessed.
     */
    private suspend fun awaitStopped(subCase: CaseLiveView): CaseStatus? =
        withTimeoutOrNull(STOP_SETTLE_TIMEOUT_MS) {
            val status = subCase.status.first { it == CaseStatus.IDLE || it.isTerminal() }
            while (subCase.isRunning) delay(TURN_RELEASE_POLL_MS)
            status
        }

    private fun extractLastAgentMessage(events: List<CaseEvent>): String =
        events
            .filterIsInstance<MessageEvent>()
            .lastOrNull { it.actor.role == ActorRole.AGENT }
            ?.content
            ?.filterIsInstance<MessageContent.Text>()
            ?.joinToString("\n") { it.content }
            ?.takeIf { it.isNotBlank() }
            ?: "Sub-agent completed the task but produced no text output."

    // -------------------------------------------------------------------------
    // Internal result model
    // -------------------------------------------------------------------------

    private data class DelegationResult(
        val agentName: String,
        val subCaseId: UUID?,
        val delegationId: UUID,
        val toolRequestId: String,
        val success: Boolean,
        val result: String? = null,
        val pendingQuestion: String? = null,
        val options: List<String>? = null,
        val error: String? = null,
        val errorType: String? = null,
        val maxIterationsReached: Int? = null,
    ) {
        fun toMap(): Map<String, Any?> =
            buildMap {
                put("agentName", agentName)
                put("subCaseId", subCaseId?.toString())
                put("delegationId", delegationId.toString())
                put("toolRequestId", toolRequestId)
                put("success", success)
                result?.let { put("result", it) }
                pendingQuestion?.let { put("pendingQuestion", it) }
                options?.let { put("options", it) }
                error?.let { put("error", it) }
                errorType?.let { put("errorType", it) }
                maxIterationsReached?.let { put("maxIterationsReached", it) }
            }
    }

    companion object : KLogging() {
        /** The name of the tool, as tool calls and results carry it. */
        const val TOOL_NAME = "DELEGATE__delegate"

        private val objectMapper = jacksonObjectMapper()
        private const val EVENT_LOAD_TIMEOUT_MS = 10_000L

        /** Most delegations one call may fan out; the parent splits larger batches. */
        internal const val MAX_PARALLEL_DELEGATIONS = 10

        private const val MAX_AGENT_DESCRIPTION_CHARS = 200

        /** Upper bound on the wait for a stopped sub-case to settle; a Stop cancels its turn at once. */
        private const val STOP_SETTLE_TIMEOUT_MS = 10_000L

        /** Polling interval while a stopped sub-case's runtime releases its turn, which takes milliseconds. */
        private const val TURN_RELEASE_POLL_MS = 20L
    }
}

/**
 * Waits until [liveView] hands back ([CaseStatus.IDLE]) or ends, and returns that status, or null once it
 * has shown no activity for [timeoutMs]. Any activity restarts the budget and is reported to [onActivity];
 * the time [isPaused] holds (a human confirmation, a tool call in progress) is not inactivity. Samples activity
 * and pauses at most once a second.
 */
internal suspend fun awaitDelegationStatus(
    liveView: CaseLiveView,
    timeoutMs: Long,
    onActivity: () -> Unit = {},
    isPaused: () -> Boolean,
): CaseStatus? {
    val handedBack = { status: CaseStatus -> status == CaseStatus.IDLE || status.isTerminal() }
    var remaining = timeoutMs
    var lastActivity = liveView.activityCount
    while (remaining > 0) {
        val pausedBefore = isPaused()
        val slice = minOf(remaining, 1000L)
        val status =
            withTimeoutOrNull(slice) {
                liveView.status.filter(handedBack).first()
            }
        if (status != null) return status
        val activity = liveView.activityCount
        if (activity != lastActivity) {
            lastActivity = activity
            remaining = timeoutMs
            onActivity()
        } else if (!pausedBefore && !isPaused()) {
            remaining -= slice
        }
    }
    // A sub-case that hands back right after the last sample has answered: report it rather than stop it.
    return liveView.status.value.takeIf(handedBack)
}
