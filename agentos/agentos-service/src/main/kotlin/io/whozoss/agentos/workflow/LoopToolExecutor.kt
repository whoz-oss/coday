package io.whozoss.agentos.workflow

import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.AgentLoop
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseEvent.ClaimedLoopToolRequest
import io.whozoss.agentos.caseEvent.LoopToolRequestRepository
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.delegation.SubCaseManager
import io.whozoss.agentos.scheduledPrompt.ExecutionWindowService
import io.whozoss.agentos.scheduledPrompt.SchedulerProperties
import io.whozoss.agentos.scheduledPrompt.exponentialBackoffMs
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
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
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

@Component
@ConditionalOnProperty(prefix = "agentos.loop.tools", name = ["worker-enabled"], matchIfMissing = true)
class LoopToolExecutor(
    private val requests: LoopToolRequestRepository,
    private val cases: CaseRepository,
    private val caseEvents: CaseEventService,
    private val agents: AgentService,
    private val subCases: SubCaseManager,
    private val properties: LoopToolExecutionProperties,
    private val executionWindowService: ExecutionWindowService,
    private val schedulerProperties: SchedulerProperties,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val scope = CoroutineScope(dispatcher + SupervisorJob())

    @EventListener(ApplicationReadyEvent::class)
    fun start() {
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
        try {
            while (currentCoroutineContext().isActive) {
                // Reserve worker capacity before claiming so no lease expires waiting behind a long tool call.
                slots.acquire()
                var reserved = 1
                var submitted = 0
                var pauseMs = 0L
                try {
                    // Capacity may have become available after the window closed. Gate claims, not in-flight work.
                    if (!executionWindowService.isWithinExecutionWindow()) {
                        pauseMs = schedulerProperties.pausedPollDelayMs
                    } else {
                        while (reserved < properties.batchSize && slots.tryAcquire()) reserved++
                        val batch = requests.claimBatch(properties.leaseSeconds, reserved)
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

    private suspend fun process(claim: ClaimedLoopToolRequest): Unit = supervisorScope {
        if (claim.executionStarted) {
            requests.complete(claim, LoopToolRequestRepository.uncertainResult())
            return@supervisorScope
        }

        // Resolve the live tool as the original user. Never serialize tool instances or credentials.
        val startedAt = TimeSource.Monotonic.markNow()
        val timeoutSeconds = properties.executionTimeoutSeconds
        val execution = async { invoke(claim) }
        val leaseRenewalMs = properties.leaseSeconds * 1000 / 3
        val heartbeat = launch {
            while (execution.isActive) {
                delay(leaseRenewalMs)
                try {
                    if (!execution.isActive || !requests.renew(claim, properties.leaseSeconds)) break
                } catch (e: Exception) {
                    logger.warn(e) { "Could not renew loop tool request ${claim.event.id}" }
                    break
                }
            }
            execution.cancel()
        }
        val result = try {
            // Bound the wait even if a plugin does not immediately respond to cancellation.
            withTimeoutOrNull(timeoutSeconds.seconds) { execution.await() }
        } finally {
            heartbeat.cancel()
        }
        val durationMs = startedAt.elapsedNow().inWholeMilliseconds
        if (result == null) {
            execution.cancel()
            // The result is durable now; the worker still owns its slot until invocation actually returns.
            requests.markTimedOut(claim, timeoutSeconds, durationMs)
        } else {
            requests.complete(claim, result, durationMs)
        }
    }

    private suspend fun invoke(claim: ClaimedLoopToolRequest): ToolExecutionResult {
        val request = claim.event
        val case = cases.findById(request.caseId)
        if (case?.status != CaseStatus.RUNNING || case.namespaceId != request.namespaceId) {
            return ToolExecutionResult.error("The case is no longer running.")
        }
        val events = caseEvents.findByParent(request.caseId)
        val context = AgentExecutionContext(
            namespaceId = request.namespaceId,
            caseId = request.caseId,
            caseCreatedAt = case.metadata.created,
            userId = claim.userId,
            caseEventsProvider = { events },
            deferredToolExecution = true,
        )
        val agent = try {
            agents.findAgentByName(claim.agentName, context, subCases)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(e) { "Could not resolve loop agent ${claim.agentId} for tool request ${request.id}" }
            return ToolExecutionResult.error("The loop agent could not be resolved for the triggering user.")
        }
        val tool = (agent as? AgentLoop)?.takeIf { it.id == claim.agentId }?.findTool(request.toolName)
            ?: return ToolExecutionResult.error("Tool '${request.toolName}' is no longer available to the loop agent.")
        val externalId = agent.triggerUserExternalId
            ?: return ToolExecutionResult.error("The triggering user is no longer available.")
        val toolContext = context.toToolContext(externalId, agent.name)
            .copy(toolRequestId = request.toolRequestId)
        currentCoroutineContext().ensureActive()
        if (!requests.begin(claim)) return ToolExecutionResult.error("The tool call is no longer active.")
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

    companion object : KLogging()
}
