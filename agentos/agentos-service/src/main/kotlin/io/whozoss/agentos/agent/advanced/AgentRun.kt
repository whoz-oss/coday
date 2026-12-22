package io.whozoss.agentos.agent.advanced

import io.whozoss.agentos.agent.AgentIntentionGenerator
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.IntentionGeneratedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.tool.StandardTool
import java.util.UUID
import kotlinx.coroutines.flow.FlowCollector

/**
 * State of one [AgentAdvanced] run, shared by every [AgentStep].
 *
 * Two ways to publish an event, mirroring the effect/event split of a state machine:
 * - [record]: the event becomes part of [history], the conversation every later step and LLM
 *   call reasons on (tool requests and responses, intentions, confirmation outcomes).
 * - [emit]: the event only goes to the client stream (thinking, text chunks, warnings that
 *   must not reach a prompt).
 *
 * Steps decide what to do from [turnEvents], the events recorded since the run started, so
 * the pipeline does not depend on where the previous step left local variables. Only two
 * counters stay outside the history: [iterations] and [lastIntention], because the
 * force-stop intention is deliberately kept out of it.
 */
internal class AgentRun(
    val agent: Agent,
    val namespaceId: UUID,
    val caseId: UUID,
    initialEvents: List<CaseEvent>,
    val shouldContinue: () -> Boolean,
    private val collector: FlowCollector<CaseEvent>,
    /** The tools the agent offers to the LLM, one per [ToolStep]. */
    val tools: List<StandardTool<*>> = emptyList(),
) {
    private val events: MutableList<CaseEvent> = initialEvents.toMutableList()
    private val turnStart: Int = events.size

    val history: List<CaseEvent> get() = events

    var iterations: Int = 0
    var lastIntention: IntentionGeneratedEvent? = null

    fun turnEvents(): List<CaseEvent> = events.subList(turnStart, events.size)

    suspend fun emit(event: CaseEvent) = collector.emit(event)

    suspend fun record(event: CaseEvent) {
        collector.emit(event)
        events += event
    }

    /** The intention recorded last in this turn, if no tool request has been recorded after it. */
    fun intentionAwaitingParameters(): IntentionGeneratedEvent? {
        val turn = turnEvents()
        val intentionIndex = turn.indexOfLast { it is IntentionGeneratedEvent }
        if (intentionIndex < 0) return null
        val intention = turn[intentionIndex] as IntentionGeneratedEvent
        val requested = turn.drop(intentionIndex + 1).any { it is ToolRequestEvent }
        return intention.takeIf { !requested && it.toolName != AgentIntentionGenerator.ANSWER_TOOL }
    }

    fun lastIntentionIsAnswer(): Boolean =
        turnEvents().filterIsInstance<IntentionGeneratedEvent>().lastOrNull()?.toolName == AgentIntentionGenerator.ANSWER_TOOL

    /** The tool request recorded in this turn that has no response yet. */
    fun unansweredToolRequest(): ToolRequestEvent? {
        val turn = turnEvents()
        val answered = turn.filterIsInstance<ToolResponseEvent>().mapTo(mutableSetOf()) { it.toolRequestId }
        return turn.filterIsInstance<ToolRequestEvent>().lastOrNull { it.toolRequestId !in answered }
    }

    fun toolResponse(
        toolRequestId: String,
        toolName: String,
        text: String,
        success: Boolean,
        durationMs: Long? = null,
        toolMetadata: Map<String, Any?> = emptyMap(),
    ): ToolResponseEvent =
        ToolResponseEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            toolRequestId = toolRequestId,
            toolName = toolName,
            output = MessageContent.Text(text),
            success = success,
            durationMs = durationMs,
            toolMetadata = toolMetadata,
        )

    /** The response of a tool that ran to completion, with everything its result carries. */
    fun toolResponse(
        request: ToolRequestEvent,
        completed: ToolInvocation.Completed,
    ): ToolResponseEvent {
        val result = completed.result
        return toolResponse(request.toolRequestId, request.toolName, result.output, result.success, completed.durationMs, result.metadata)
            .copy(images = result.images, structuredOutput = result.structuredOutput)
    }

    fun agentMessage(text: String): MessageEvent =
        MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            actor = Actor(agent.id.toString(), agent.name, ActorRole.AGENT),
            content = listOf(MessageContent.Text(text)),
            llmProvider = agent.llmProvider,
            llmModel = agent.llmModel,
        )

    fun agentFinished(): AgentFinishedEvent =
        AgentFinishedEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            agentId = agent.id,
            agentName = agent.name,
            llmProvider = agent.llmProvider,
            llmModel = agent.llmModel,
        )
}
