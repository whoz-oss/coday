package io.whozoss.agentos.agent

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.agentos.agent.advanced.AgentPipeline
import io.whozoss.agentos.agent.advanced.AgentRun
import io.whozoss.agentos.agent.advanced.AnswerStep
import io.whozoss.agentos.agent.advanced.FinalResponseStep
import io.whozoss.agentos.agent.advanced.IntentionInference
import io.whozoss.agentos.agent.advanced.IterationBudgetStep
import io.whozoss.agentos.agent.advanced.AgentStep
import io.whozoss.agentos.agent.advanced.ParameterGenerator
import io.whozoss.agentos.agent.advanced.RepetitionStep
import io.whozoss.agentos.agent.advanced.StopRequestedStep
import io.whozoss.agentos.agent.advanced.ToolConfirmation
import io.whozoss.agentos.agent.advanced.ToolInvoker
import io.whozoss.agentos.agent.advanced.ToolStep
import io.whozoss.agentos.agent.advanced.UnknownToolStep
import io.whozoss.agentos.agent.advanced.UserFacingGuidelines
import io.whozoss.agentos.metrics.ToolMetricsService
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Agent that plans each move explicitly: intention → parameters → (confirmation) → execution,
 * until it decides to answer.
 *
 * The behaviour is not written as one loop but assembled from steps, tried in order on every
 * pass by an [AgentPipeline] (see [AgentStep]). Each tool is wrapped in its own [ToolStep],
 * which carries its parameters, its confirmation and its execution.
 * The order matters: work already started this turn is finished before a new intention is asked for.
 */
class AgentAdvanced(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val name: String,
    private val context: AgentAdvancedContext,
    intentionGenerator: AgentIntentionGenerator,
    objectMapper: ObjectMapper,
    userId: UUID? = null,
    userExternalId: String? = null,
    caseEventsProvider: () -> List<CaseEvent> = { emptyList() },
    maxIterations: Int = 20,
    override val llmProvider: String,
    override val llmModel: String,
    /** Metrics service for recording tool call telemetry. Null in tests that don't inject it. */
    toolMetricsService: ToolMetricsService? = null,
) : Agent {
    private val guidelines = UserFacingGuidelines(context.chatClient)
    private val toolInvoker = ToolInvoker(name, userId, userExternalId, caseEventsProvider, toolMetricsService)

    private val pipeline: AgentPipeline

    init {
        val confirmation = ToolConfirmation(name, context, toolInvoker, guidelines, toolMetricsService)
        val parameters = ParameterGenerator(name, context, objectMapper, toolInvoker, toolMetricsService)
        pipeline =
            AgentPipeline(
                steps =
                    buildList {
                        add(StopRequestedStep)
                        // One step per tool, each carrying its tool's whole cycle.
                        addAll(context.tools.map { ToolStep(it, confirmation, parameters, toolInvoker) })
                        add(UnknownToolStep(confirmation))
                        add(AnswerStep)
                        add(RepetitionStep(name))
                        add(IterationBudgetStep(maxIterations))
                        add(FinalResponseStep(name, context, guidelines))
                    },
                inference = IntentionInference(name, context, intentionGenerator, maxIterations),
            )
    }

    override fun run(
        events: List<CaseEvent>,
        shouldContinue: () -> Boolean,
    ): Flow<CaseEvent> =
        flow {
            val first = events.firstOrNull() ?: throw IllegalArgumentException("No events provided")
            val run =
                AgentRun(
                    agent = this@AgentAdvanced,
                    namespaceId = first.namespaceId,
                    caseId = first.caseId,
                    initialEvents = events,
                    shouldContinue = shouldContinue,
                    collector = this,
                    tools = pipeline.tools,
                )
            with(pipeline) { drive(run) }
        }
}
