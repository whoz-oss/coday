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

        try {
            val userId = checkNotNull(context.triggerUser).id
            val enqueued = loopToolRequestRepository.enqueue(calls, userId, context.agentId, context.agentName)
            check(enqueued.size == calls.size) { "The case is no longer running." }
            val savedById = enqueued.associateBy { it.id }
            calls.forEach { context.publishEvent(savedById.getValue(it.id)) }
            while (pending.isNotEmpty() && shouldContinue()) {
                loopToolRequestRepository.responses(pending.values).forEach(::receive)
                if (pending.isNotEmpty()) delay(properties.resultPollDelayMs)
            }
        } finally {
            if (pending.isNotEmpty()) {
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

    companion object : KLogging()
}
