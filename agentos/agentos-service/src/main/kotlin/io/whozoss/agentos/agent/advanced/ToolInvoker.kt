package io.whozoss.agentos.agent.advanced

import io.whozoss.agentos.agent.AgentInterrupt
import io.whozoss.agentos.metrics.ToolMetricsService
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mu.KLogging

/**
 * The single place where [AgentAdvanced] runs a tool: builds the
 * [ToolContext], calls the tool, records the metrics, and turns the outcome into a
 * [ToolInvocation]. What to do with an interruption or a failure is left to the caller,
 * because the standard path, implicit consent and post-confirmation each answer differently.
 */
internal class ToolInvoker(
    private val agentName: String,
    private val userId: UUID?,
    private val userExternalId: String?,
    private val caseEventsProvider: () -> List<CaseEvent>,
    private val toolMetricsService: ToolMetricsService?,
) {
    fun contextFor(
        toolName: String,
        namespaceId: UUID,
        toolRequestId: String? = null,
    ): ToolContext =
        ToolContext(
            namespaceId = namespaceId,
            userId = userId,
            userExternalId = userExternalId,
            caseEvents = eventsOfIntegration(toolName, caseEventsProvider()),
            toolRequestId = toolRequestId,
        )

    suspend fun invoke(
        tool: StandardTool<*>,
        argsJson: String?,
        context: ToolContext,
    ): ToolInvocation {
        val sample = toolMetricsService?.startTimer()
        fun stopTimer(success: Boolean): Long? =
            toolMetricsService?.stopTimerAndSendMetrics(
                sample = sample,
                toolName = tool.name,
                agentName = agentName,
                namespaceId = context.namespaceId,
                success = success,
            )
        return try {
            val result = tool.executeWithJson(argsJson, context)
            ToolInvocation.Completed(result, stopTimer(result.success))
        } catch (e: AgentInterrupt) {
            stopTimer(success = true)
            ToolInvocation.Interrupted(e)
        } catch (e: Exception) {
            // A stop of the case surfaces here as an exception: ensureActive() turns it back into a cancellation.
            currentCoroutineContext().ensureActive()
            logger.warn(e) { "[AgentAdvanced] error during tool execution for ${tool.name}" }
            ToolInvocation.Failed(e, stopTimer(success = false))
        }
    }

    companion object : KLogging() {
        /**
         * A tool only sees the tool events of its own integration (prefix before `__`), so
         * nothing leaks from one integration to another.
         */
        fun eventsOfIntegration(
            toolName: String,
            all: List<CaseEvent>,
        ): List<CaseEvent> {
            val integrationPrefix = toolName.substringBefore("__", missingDelimiterValue = "")
            if (integrationPrefix.isEmpty()) return all
            return all.filter { event ->
                when (event) {
                    is ToolRequestEvent -> event.toolName.startsWith("${integrationPrefix}__")
                    is ToolResponseEvent -> event.toolName.startsWith("${integrationPrefix}__")
                    else -> true
                }
            }
        }
    }
}

internal sealed interface ToolInvocation {
    data class Completed(
        val result: ToolExecutionResult,
        val durationMs: Long?,
    ) : ToolInvocation

    /** The tool asked to stop the run (redirect, question to the user). */
    data class Interrupted(
        val interrupt: AgentInterrupt,
    ) : ToolInvocation

    data class Failed(
        val error: Exception,
        val durationMs: Long?,
    ) : ToolInvocation
}
