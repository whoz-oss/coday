package io.whozoss.agentos.workflow

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.AgentLoop
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.ClaimedLoopToolRequest
import io.whozoss.agentos.caseEvent.LoopToolRequestRepository
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.caseFlow.LaunchOutcome
import io.whozoss.agentos.caseFlow.awaitLaunch
import io.whozoss.agentos.casePlugin.CaseStarterOutput
import io.whozoss.agentos.casePlugin.FreeCaseStarterTool
import io.whozoss.agentos.delegation.SubCaseManager
import io.whozoss.agentos.scheduledPrompt.ExecutionWindowService
import io.whozoss.agentos.scheduledPrompt.SchedulerProperties
import io.whozoss.agentos.scheduledPrompt.exponentialBackoffMs
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.util.coRunCatching
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import java.time.Duration
import java.util.UUID
import kotlin.time.measureTimedValue

/**
 * Workers that execute the tool calls of the AgentLoop runs, queued durably on the [LoopToolRequestRepository].
 *
 * A poller claims batches of requests and hands them to [LoopToolExecutionProperties.workerCount] workers. A worker
 * slot is reserved **before** claiming, so a lease never expires while its request waits behind a long tool call,
 * and it is released only when the worker has finished with the request. Each request is executed while its lease is
 * renewed, and its result is persisted before anything else happens.
 *
 * ### Backpressure on the cases a loop starts
 *
 * The starter tools return at once with the id of the case they started, which then calls the LLM on its own. Left
 * as is, a batch of 50 starts would put 50 cases on the LLM simultaneously. So once the result of a starter tool is
 * persisted, the worker keeps its slot until the started case hands its first turn back, or until
 * [LoopToolExecutionProperties.startedCaseWatchTimeoutMs] elapses (see [awaitLaunch]). The loop runner already has the
 * result and does not wait for this. The slots then bound the cases the loops run at once, to about the worker count
 * per instance: the started case runs in the instance whose worker started it.
 *
 * The trade-offs are those of any bounded pool. Held slots also delay the other loops' calls, such as their SEARCH,
 * until a worker is free: the worker count is the knob. A started case that is itself a LOOP agent enqueues its calls
 * on the same workers, and waits for slots held by the cases that wait for it; the watch timeout bounds that wait.
 */
@Component
@ConditionalOnProperty(prefix = "agentos.loop.tools", name = ["worker-enabled"], matchIfMissing = true)
class LoopToolExecutor(
    private val loopToolRequestRepository: LoopToolRequestRepository,
    private val caseRepository: CaseRepository,
    private val caseEventService: CaseEventService,
    private val agentService: AgentService,
    private val subCaseManager: SubCaseManager,
    private val properties: LoopToolExecutionProperties,
    private val executionWindowService: ExecutionWindowService,
    private val schedulerProperties: SchedulerProperties,
    private val caseService: CaseService,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(dispatcher + SupervisorJob())

    @EventListener(ApplicationReadyEvent::class)
    fun start() {
        logger.info {
            "[LoopToolExecutor] Starting ${properties.workerCount} worker(s) (batchSize=${properties.batchSize}, " +
                "leaseMs=${properties.leaseMs}, executionTimeoutMs=${properties.executionTimeoutMs}, " +
                "withinExecutionWindow=${executionWindowService.isWithinExecutionWindow()})"
        }
        val slots = Semaphore(properties.workerCount)
        val work = Channel<ClaimedLoopToolRequest>(properties.workerCount)
        scope.launch { poll(slots, work) }
        repeat(properties.workerCount) {
            scope.launch {
                for (claim in work) {
                    try {
                        process(claim)
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                        logger.error(e) { "Loop tool request ${claim.event.id} failed; its lease will expire" }
                    } finally {
                        slots.release()
                    }
                }
            }
        }
    }

    @PreDestroy
    fun stop(): Unit = scope.cancel()

    private suspend fun poll(slots: Semaphore, work: Channel<ClaimedLoopToolRequest>) {
        var errors = 0
        // Logged on transitions only, so a closed window shows once instead of on every poll.
        var lastInWindow: Boolean? = null
        try {
            while (currentCoroutineContext().isActive) {
                // Reserve worker capacity before claiming so no lease expires waiting behind a long tool call.
                slots.acquire()
                var reserved = 1
                var submitted = 0
                var pauseMs = 0L
                try {
                    // Capacity may have become available after the window closed. Gate claims, not in-flight work.
                    val inWindow = executionWindowService.isWithinExecutionWindow()
                    if (inWindow != lastInWindow) {
                        if (inWindow) {
                            logger.info { "[LoopToolExecutor] Inside the execution window: claiming loop tool requests" }
                        } else {
                            logger.warn {
                                "[LoopToolExecutor] Outside the execution window (agentos.prompt.scheduler.windows): " +
                                    "loop tool requests stay pending, and the AgentLoop runs waiting for them stay blocked, " +
                                    "until the window opens"
                            }
                        }
                        lastInWindow = inWindow
                    }
                    if (!inWindow) {
                        pauseMs = schedulerProperties.pausedPollDelayMs
                    } else {
                        reserved += reserveMoreSlots(slots, alreadyReserved = reserved)
                        val batch = loopToolRequestRepository.claimBatch(properties.leaseMs, reserved)
                        if (batch.isNotEmpty()) {
                            logger.info {
                                "[LoopToolExecutor] Claimed ${batch.size} loop tool request(s): " +
                                    batch.joinToString { "${it.event.toolName}#${it.event.id} (case ${it.event.caseId})" }
                            }
                        }
                        for (claim in batch) {
                            work.send(claim)
                            submitted++
                        }
                        if (batch.isEmpty()) pauseMs = properties.emptyPollDelayMs
                        errors = 0
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    pauseMs = exponentialBackoffMs(++errors)
                    logger.error(e) { "Could not claim loop tool requests; retrying in ${pauseMs}ms" }
                } finally {
                    repeat(reserved - submitted) { slots.release() }
                }
                if (pauseMs > 0) delay(pauseMs)
            }
        } finally {
            work.close()
        }
    }

    /** Takes the free slots that complete a batch, without waiting. Returns how many were taken. */
    private fun reserveMoreSlots(slots: Semaphore, alreadyReserved: Int): Int {
        var taken = 0
        while (alreadyReserved + taken < properties.batchSize && slots.tryAcquire()) taken++
        return taken
    }

    private suspend fun process(claim: ClaimedLoopToolRequest) {
        if (claim.executionStarted) {
            logger.warn {
                "[LoopToolExecutor] Request ${claim.event.id} (${claim.event.toolName}) was reclaimed after it started: " +
                    "its outcome is unknown, it is not replayed"
            }
            loopToolRequestRepository.complete(claim, LoopToolRequestRepository.uncertainResult())
        } else {
            val result = executeWithinLease(claim)
            // After the result is durable: the loop runner already sees the case id while the slot is still held here.
            if (result != null) holdSlotWhileStartedCaseRuns(claim, result)
        }
    }

    /**
     * Keeps the worker, hence its slot, busy while the case that a starter tool just started runs its first turn.
     * The tool returns at once, so without this wait every start of a batch would reach the LLM simultaneously.
     * Does nothing for another tool, a failed result, or when [LoopToolExecutionProperties.startedCaseWatchTimeoutMs]
     * is 0. Neither the lease nor the execution timeout apply: the request is complete, this is only backpressure.
     * A failed watch is logged and never fails the request. Cancellation interrupts the wait.
     */
    private suspend fun holdSlotWhileStartedCaseRuns(
        claim: ClaimedLoopToolRequest,
        result: ToolExecutionResult,
    ) {
        if (properties.startedCaseWatchTimeoutMs <= 0 || !result.success) return
        if (!FreeCaseStarterTool.isCaseStarterTool(claim.event.toolName)) return
        val caseId = startedCaseId(result) ?: return
        logger.info {
            "[LoopToolExecutor] Request ${claim.event.id}: holding the worker slot while case $caseId runs its first turn " +
                "(at most ${properties.startedCaseWatchTimeoutMs} ms)"
        }
        try {
            val (outcome, elapsed) =
                measureTimedValue {
                    caseService.awaitLaunch(caseId, Duration.ofMillis(properties.startedCaseWatchTimeoutMs))
                }
            logger.info {
                "[LoopToolExecutor] Request ${claim.event.id}: case $caseId " +
                    when (outcome) {
                        is LaunchOutcome.HandedBack -> "handed back with status ${outcome.status}"
                        LaunchOutcome.StillRunning -> "still running, the worker slot is released"
                    } + " after ${elapsed.inWholeMilliseconds} ms"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "[LoopToolExecutor] Request ${claim.event.id}: could not watch case $caseId, releasing the slot" }
        }
    }

    /** The id of the started case, from the structured output of the tool ([CaseStarterOutput]); null if unreadable. */
    private fun startedCaseId(result: ToolExecutionResult): UUID? =
        result.structuredOutput
            ?.let { runCatching { objectMapper.treeToValue(it, CaseStarterOutput::class.java) }.getOrNull() }
            ?.caseId

    /**
     * Runs the claimed tool while renewing its lease, and persists the result, or the timeout, before returning.
     * Returns the tool's result, or null when it timed out.
     */
    private suspend fun executeWithinLease(claim: ClaimedLoopToolRequest): ToolExecutionResult? = supervisorScope {
        // Resolve the live tool as the original user. Never serialize tool instances or credentials.
        val execution = async { resolveAndExecute(claim) }
        val leaseRenewalMs = properties.leaseMs / LEASE_RENEWALS_PER_LEASE
        val heartbeat = launch {
            while (execution.isActive) {
                delay(leaseRenewalMs)
                try {
                    if (!execution.isActive || !loopToolRequestRepository.renew(claim, properties.leaseMs)) break
                } catch (e: Exception) {
                    logger.warn(e) { "Could not renew loop tool request ${claim.event.id}" }
                    break
                }
            }
            execution.cancel()
        }
        val (result, elapsed) =
            measureTimedValue {
                try {
                    // Bound the wait even if a plugin does not immediately respond to cancellation.
                    withTimeoutOrNull(properties.executionTimeoutMs) { execution.await() }
                } finally {
                    heartbeat.cancel()
                }
            }
        if (result == null) {
            execution.cancel()
            logger.warn {
                "[LoopToolExecutor] Request ${claim.event.id} (${claim.event.toolName}, case ${claim.event.caseId}) " +
                    "timed out after ${properties.executionTimeoutMs} ms"
            }
            // The result is durable now; the worker still owns its slot until invocation actually returns.
            loopToolRequestRepository.markTimedOut(claim, properties.executionTimeoutMs, elapsed.inWholeMilliseconds)
                ?: logger.warn { "[LoopToolExecutor] Lost the lease of request ${claim.event.id}: its timeout was not recorded" }
            null
        } else {
            logger.info {
                "[LoopToolExecutor] Request ${claim.event.id} (${claim.event.toolName}, case ${claim.event.caseId}) " +
                    "finished in ${elapsed.inWholeMilliseconds} ms: success=${result.success}" +
                    (result.errorType?.let { ", errorType=$it" } ?: "")
            }
            loopToolRequestRepository.complete(claim, result, elapsed.inWholeMilliseconds)
                ?: logger.warn { "[LoopToolExecutor] Lost the lease of request ${claim.event.id}: its result was not recorded" }
            result
        }
    }

    private suspend fun resolveAndExecute(claim: ClaimedLoopToolRequest): ToolExecutionResult =
        try {
            executeResolvedTool(claim)
        } catch (refusal: ToolCallRefused) {
            refusal.result
        }

    /** Throws [ToolCallRefused] whenever the call cannot run: the caller then reports its result as is. */
    private suspend fun executeResolvedTool(claim: ClaimedLoopToolRequest): ToolExecutionResult {
        val request = claim.event
        logger.debug { "[LoopToolExecutor] Resolving '${request.toolName}' for request ${request.id} (agent ${claim.agentName})" }
        val case = caseRepository.findById(request.caseId)
            ?.takeIf { it.status == CaseStatus.RUNNING && it.namespaceId == request.namespaceId }
            ?: toolError("The case is no longer running.")
        val events = caseEventService.findByParent(request.caseId)
        val context = AgentExecutionContext(
            namespaceId = request.namespaceId,
            caseId = request.caseId,
            caseCreatedAt = case.metadata.created,
            userId = claim.userId,
            caseEventsProvider = { events },
            deferredToolExecution = true,
        )
        val agent = coRunCatching { agentService.findAgentByName(claim.agentName, context, subCaseManager) }
            .getOrElse { e ->
                logger.warn(e) { "Could not resolve loop agent ${claim.agentId} for tool request ${request.id}" }
                toolError("The loop agent could not be resolved for the triggering user.")
            }
        val tool = (agent as? AgentLoop)?.takeIf { it.id == claim.agentId }?.findTool(request.toolName)
            ?: toolError("Tool '${request.toolName}' is no longer available to the loop agent.")
        val externalId = agent.triggerUserExternalId ?: toolError("The triggering user is no longer available.")
        val toolContext = context.toToolContext(externalId, agent.name)
            .copy(toolRequestId = request.toolRequestId)
        currentCoroutineContext().ensureActive()
        toolErrorIf(!loopToolRequestRepository.begin(claim)) { "The tool call is no longer active." }
        currentCoroutineContext().ensureActive()
        return try {
            tool.executeWithJson(request.args, toolContext)
        } catch (e: CancellationException) {
            currentCoroutineContext().ensureActive()
            LoopToolRequestRepository.uncertainResult()
        } catch (e: Exception) {
            logger.warn(e) { "Loop tool '${request.toolName}' failed for request ${request.id}" }
            ToolExecutionResult.error("Tool '${request.toolName}' failed: ${e.message}")
        }
    }

    /** Stops [executeResolvedTool] with an error result, like a failed `require` stops its caller. */
    private class ToolCallRefused(val result: ToolExecutionResult) : RuntimeException(null, null, false, false)

    private fun toolError(message: String): Nothing {
        logger.warn { "[LoopToolExecutor] Tool call refused: $message" }
        throw ToolCallRefused(ToolExecutionResult.error(message))
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun toolErrorIf(condition: Boolean, message: () -> String) {
        if (condition) toolError(message())
    }

    companion object : KLogging() {
        /** The lease is renewed this many times per lease duration, so one failed renewal does not lose the claim. */
        private const val LEASE_RENEWALS_PER_LEASE = 3

        private val objectMapper = jacksonObjectMapper()
    }
}
