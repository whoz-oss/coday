package io.whozoss.agentos.workflow

import io.whozoss.agentos.caseEvent.LoopToolRequestRepository
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.util.coRunCatching
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import mu.KLogging
import org.springframework.stereotype.Service
import kotlin.time.TimeSource

@Service
class LoopToolQueue(
    private val loopToolRequestRepository: LoopToolRequestRepository,
    private val properties: LoopToolExecutionProperties,
) {
    /** Submits a stage as one batch, then relays the durable results to the local case runtime. */
    suspend fun execute(
        calls: List<ToolRequestEvent>,
        context: LoopRunContext,
        shouldContinue: () -> Boolean,
    ): Map<String, ToolExecutionResult> =
        if (calls.isEmpty() || !shouldContinue()) {
            emptyMap()
        } else {
            submitAndAwait(calls, context, shouldContinue)
        }

    private suspend fun submitAndAwait(
        calls: List<ToolRequestEvent>,
        context: LoopRunContext,
        shouldContinue: () -> Boolean,
    ): Map<String, ToolExecutionResult> {
        currentCoroutineContext().ensureActive()

        // Mutable because the `finally` below cancels whatever is still pending, even after a cancellation.
        val pending = calls.associateBy { it.toolRequestId }.toMutableMap()
        val results = mutableMapOf<String, ToolExecutionResult>()

        fun receive(response: ToolResponseEvent) {
            pending.remove(response.toolRequestId)?.let {
                context.publishEvent(response)
                results[response.toolRequestId] = response.toToolExecutionResult()
            }
        }

        val started = TimeSource.Monotonic.markNow()
        try {
            val userId = checkNotNull(context.triggerUser).id
            val enqueued = loopToolRequestRepository.enqueue(calls, userId, context.agentId, context.agentName)
            check(enqueued.size == calls.size) { "The case is no longer running." }
            logger.info {
                "[LoopToolQueue] Enqueued ${calls.size} call(s) for case ${context.caseId} (agent ${context.agentName}): " +
                    calls.joinToString { "${it.toolName}#${it.id}" }
            }
            val savedById = enqueued.associateBy { it.id }
            calls.forEach { context.publishEvent(savedById.getValue(it.id)) }
            var nextWarnAt = WAIT_WARN_INTERVAL_MS
            while (pending.isNotEmpty() && shouldContinue()) {
                loopToolRequestRepository.responses(pending.values).forEach(::receive)
                val waitedMs = started.elapsedNow().inWholeMilliseconds
                if (pending.isNotEmpty() && waitedMs >= nextWarnAt) {
                    // No deadline on this side: say so periodically, a run with no worker would otherwise wait silently.
                    logger.warn {
                        "[LoopToolQueue] Case ${context.caseId} still waiting after ${waitedMs / 1000}s for " +
                            "${pending.size}/${calls.size} call(s): ${pending.values.joinToString { "${it.toolName}#${it.id}" }}. " +
                            "The calls may be waiting for a worker, all busy with the cases they started " +
                            "(agentos.loop.tools.worker-count, started-case-watch-timeout-ms). Otherwise check that loop " +
                            "tool workers are enabled (agentos.loop.tools.worker-enabled) and that the " +
                            "execution window (agentos.prompt.scheduler.windows) is open."
                    }
                    nextWarnAt += WAIT_WARN_INTERVAL_MS
                }
                if (pending.isNotEmpty()) delay(properties.resultPollDelayMs)
            }
            logger.info {
                "[LoopToolQueue] Case ${context.caseId}: ${results.size}/${calls.size} result(s) after " +
                    "${started.elapsedNow().inWholeMilliseconds} ms" +
                    (if (pending.isNotEmpty()) ", interrupted with ${pending.size} pending" else "")
            }
        } finally {
            if (pending.isNotEmpty()) {
                logger.info { "[LoopToolQueue] Cancelling ${pending.size} pending call(s) of case ${context.caseId}" }
                withContext(NonCancellable) {
                    coRunCatching {
                        loopToolRequestRepository.cancel(pending.values.toList()).forEach(::receive)
                        loopToolRequestRepository.responses(pending.values).forEach(::receive)
                    }.onFailure { logger.error(it) { "Failed to cancel loop tool calls in case ${context.caseId}" } }
                }
            }
        }
        return results
    }

    private fun ToolResponseEvent.toToolExecutionResult() =
        ToolExecutionResult(
            output = (output as MessageContent.Text).content,
            success = success,
            metadata = toolMetadata - LoopToolRequestRepository.ERROR_TYPE_KEY,
            errorType = toolMetadata[LoopToolRequestRepository.ERROR_TYPE_KEY] as? String,
            images = images,
            structuredOutput = structuredOutput,
        )

    companion object : KLogging() {
        /** How often a run still waiting for its calls says so. */
        private const val WAIT_WARN_INTERVAL_MS = 30_000L
    }
}
