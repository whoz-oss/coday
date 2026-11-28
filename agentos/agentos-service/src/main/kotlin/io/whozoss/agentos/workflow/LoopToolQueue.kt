package io.whozoss.agentos.workflow

import io.whozoss.agentos.caseEvent.LoopToolRequestRepository
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import mu.KLogging
import org.springframework.stereotype.Service

@Service
class LoopToolQueue(
    private val requests: LoopToolRequestRepository,
    private val properties: LoopToolExecutionProperties,
) {
    /** Submits a stage as one batch, then relays the durable results to the local case runtime. */
    suspend fun execute(
        calls: List<ToolRequestEvent>,
        context: LoopRunContext,
        shouldContinue: () -> Boolean,
    ): Map<String, ToolExecutionResult> {
        if (calls.isEmpty() || !shouldContinue()) return emptyMap()
        currentCoroutineContext().ensureActive()

        val pending = calls.associateBy { it.toolRequestId }.toMutableMap()
        val results = mutableMapOf<String, ToolExecutionResult>()
        fun receive(response: ToolResponseEvent) {
            if (pending.remove(response.toolRequestId) == null) return
            context.publishEvent(response)
            results[response.toolRequestId] = ToolExecutionResult(
                output = (response.output as MessageContent.Text).content,
                success = response.success,
                metadata = response.toolMetadata - LoopToolRequestRepository.ERROR_TYPE_KEY,
                errorType = response.toolMetadata[LoopToolRequestRepository.ERROR_TYPE_KEY] as? String,
                images = response.images,
                structuredOutput = response.structuredOutput,
            )
        }

        try {
            val userId = checkNotNull(context.triggerUser).id
            val enqueued = requests.enqueue(calls, userId, context.agentId, context.agentName)
            check(enqueued.size == calls.size) { "The case is no longer running." }
            val savedById = enqueued.associateBy { it.id }
            calls.forEach { context.publishEvent(savedById.getValue(it.id)) }
            while (pending.isNotEmpty() && shouldContinue()) {
                requests.responses(pending.values).forEach(::receive)
                if (pending.isNotEmpty()) delay(properties.resultPollDelayMs)
            }
        } finally {
            if (pending.isNotEmpty()) {
                withContext(NonCancellable) {
                    runCatching {
                        requests.cancel(pending.values.toList()).forEach(::receive)
                        requests.responses(pending.values).forEach(::receive)
                    }.onFailure { logger.error(it) { "Failed to cancel loop tool calls in case ${context.caseId}" } }
                }
            }
        }
        return results
    }

    companion object : KLogging()
}
