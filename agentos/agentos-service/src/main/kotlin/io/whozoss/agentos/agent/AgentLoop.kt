package io.whozoss.agentos.agent

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.user.User
import io.whozoss.agentos.workflow.AgentLoopPayload
import io.whozoss.agentos.workflow.LoopRunContext
import io.whozoss.agentos.workflow.LoopRunOutcome
import io.whozoss.agentos.workflow.LoopWorkflowRunnerService
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import mu.KLogging
import java.util.UUID

/**
 * A zero-LLM agent that runs a hardcoded SEARCH → ACT workflow: one child case per entity
 * returned by a Search tool.
 *
 * Unlike [AgentSimple] or [AgentAdvanced], [AgentLoop] never calls an AI provider. It is a thin
 * adapter between the case and [LoopWorkflowRunnerService]:
 *
 * 1. Resolve the [AgentLoopPayload] from the triggering user message (JSON), falling back on [loopConfig]
 *    stored on the [AgentConfig].
 * 2. Delegate the workflow to [LoopWorkflowRunnerService].
 * 3. Report the outcome in the case: a summary [MessageEvent] on completion, a [WarnEvent]
 *    when the run could not proceed. Always ends with [AgentFinishedEvent].
 *
 * ## Payload resolution
 *
 * The first user message is read first (a leading `@agentName` mention, as injected by the scheduler, is stripped):
 * - a JSON object with a `search.tool` is used as a full [AgentLoopPayload];
 * - any other JSON object is merged into the `search.params` of [loopConfig] (which must then be set);
 * - anything else (e.g. `start`) leaves [loopConfig] as the payload.
 *
 * `act` is optional: without it the loop only runs the search tool once and reports its output.
 *
 * ## Expected loopConfig format
 *
 * ```json
 * {
 *   "search": {
 *     "tool": "SearchTalents",
 *     "params": { "endDatePeriod": ["THIS_WEEK"], "resolveTargets": ["OWNER"] }
 *   },
 *   "act": { "agentName": "talent-analyzer", "prompt": "Analyse this entity: {entityId}" }
 * }
 * ```
 *
 * @param metadata      Agent identity, inherited from [Entity].
 * @param name          Display name of this agent instance.
 * @param objectMapper  Used to parse [loopConfig].
 * @param runner        Executes the workflow.
 * @param resolvedTools Tools available to this agent — the Search tool is looked up here.
 * @param triggerUser   The user who triggered the run.
 * @param loopConfig    The [AgentLoopPayload] persisted on [AgentConfig]. Must be non-null
 *                      and parseable for the run to proceed.
 */
class AgentLoop(
    override val metadata: EntityMetadata = EntityMetadata(),
    override val name: String,
    private val objectMapper: ObjectMapper,
    private val runner: LoopWorkflowRunnerService,
    private val resolvedTools: Collection<StandardTool<*>> = emptyList(),
    private val triggerUser: User? = null,
    private val loopConfig: JsonNode? = null,
) : Agent {
    /**
     * AgentLoop does not call any LLM — these fields satisfy the [Agent] contract
     * but carry no runtime meaning for this implementation.
     */
    override val llmProvider: String = PROVIDER_NAME
    override val llmModel: String = MODEL_NAME

    override fun run(
        events: List<CaseEvent>,
        shouldContinue: () -> Boolean,
    ): Flow<CaseEvent> =
        flow {
            val namespaceId =
                events.firstOrNull()?.namespaceId
                    ?: throw IllegalArgumentException("[AgentLoop] No events provided — cannot resolve namespaceId")
            val caseId =
                events.firstOrNull()?.caseId
                    ?: throw IllegalArgumentException("[AgentLoop] No events provided — cannot resolve caseId")

            // Honour kill/interrupt signal before doing any work.
            if (!shouldContinue()) {
                logger.info { "[AgentLoop] '$name' interrupted before start (caseId=$caseId)" }
                emit(finishedEvent(namespaceId, caseId))
                return@flow
            }

            emit(
                AgentRunningEvent(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    agentId = id,
                    agentName = name,
                    // AgentLoop never calls an LLM — omit provider/model.
                    llmProvider = null,
                    llmModel = null,
                ),
            )

            val outcome =
                try {
                    val payload = resolvePayload(events)
                    logger.info {
                        "[AgentLoop] '$name' starting — tool=${payload.search.tool}, actAgent=${payload.act?.agentName ?: "none"} (caseId=$caseId)"
                    }
                    runner.run(
                        payload = payload,
                        context =
                            LoopRunContext(
                                namespaceId = namespaceId,
                                caseId = caseId,
                                agentName = name,
                                triggerUser = triggerUser,
                                tools = resolvedTools,
                                caseEvents = events,
                            ),
                        shouldContinue = shouldContinue,
                    )
                } catch (e: InvalidLoopPayloadException) {
                    logger.error(e) { "[AgentLoop] '$name' invalid loopConfig (caseId=$caseId): ${e.message}" }
                    LoopRunOutcome.Aborted(e.message ?: "Invalid AgentLoop payload")
                }

            when (outcome) {
                is LoopRunOutcome.Aborted -> {
                    logger.warn { "[AgentLoop] '$name' aborted: ${outcome.reason} (caseId=$caseId)" }
                    emit(
                        WarnEvent(
                            namespaceId = namespaceId,
                            caseId = caseId,
                            message = "AgentLoop '$name': ${outcome.reason}",
                        ),
                    )
                }

                is LoopRunOutcome.ToolExecuted -> {
                    val summary = outcome.summary()
                    logger.info { "[AgentLoop] '$name' tool '${outcome.tool}' executed (caseId=$caseId)" }
                    emit(summaryMessage(namespaceId, caseId, summary))
                }

                is LoopRunOutcome.Completed -> {
                    val summary = outcome.summary()
                    logger.info { "[AgentLoop] '$name' completed: $summary (caseId=$caseId)" }
                    emit(summaryMessage(namespaceId, caseId, summary))
                }
            }

            emit(finishedEvent(namespaceId, caseId))
        }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun summaryMessage(
        namespaceId: UUID,
        caseId: UUID,
        summary: String,
    ) = MessageEvent(
        namespaceId = namespaceId,
        caseId = caseId,
        actor = Actor(id = id.toString(), displayName = name, role = ActorRole.AGENT),
        content = listOf(MessageContent.Text(summary)),
    )

    private fun finishedEvent(
        namespaceId: UUID,
        caseId: UUID,
    ) = AgentFinishedEvent(
        namespaceId = namespaceId,
        caseId = caseId,
        agentId = id,
        agentName = name,
        // No LLM was used — provider/model are omitted.
        llmProvider = null,
        llmModel = null,
    )

    /**
     * Resolves the [AgentLoopPayload]: the triggering user message first, then [loopConfig].
     *
     * @throws InvalidLoopPayloadException when no valid payload can be built.
     */
    private fun resolvePayload(events: List<CaseEvent>): AgentLoopPayload {
        val messageJson = triggeringMessageJson(events)
        val fromMessage =
            messageJson?.let { json ->
                val search = json.get("search")
                when {
                    search != null && search.isObject && !search.path("tool").asText("").isBlank() -> {
                        parse(json, "user message")
                    }

                    loopConfig != null && search == null -> {
                        parse(withParamsOverride(loopConfig, json), "loopConfig + user message")
                    }

                    else -> {
                        null
                    }
                }
            }
        val payload =
            fromMessage
                ?: loopConfig?.let { parse(it, "loopConfig") }
                ?: throw InvalidLoopPayloadException(
                    "No loopConfig is configured on this agent and the triggering message carries no payload.",
                )
        if (payload.search.tool.isBlank()) throw InvalidLoopPayloadException("The payload has a blank 'search.tool' field.")
        if (payload.act != null && payload.act.agentName.isBlank()) {
            throw InvalidLoopPayloadException("The payload has a blank 'act.agentName' field.")
        }
        logger.info {
            "[AgentLoop] '$name': payload resolved (tool=${payload.search.tool}, fromMessage=${fromMessage != null})"
        }
        return payload
    }

    private fun parse(
        node: JsonNode,
        source: String,
    ): AgentLoopPayload =
        try {
            objectMapper.treeToValue(node, AgentLoopPayload::class.java)
        } catch (e: Exception) {
            throw InvalidLoopPayloadException("$source could not be parsed as a valid AgentLoopPayload: ${e.message}", e)
        }

    /** [base] with [override]'s fields merged (shallow) into its `search.params`. */
    private fun withParamsOverride(
        base: JsonNode,
        override: JsonNode,
    ): JsonNode {
        val merged = base.deepCopy<JsonNode>()
        val search = merged.get("search") as? ObjectNode ?: return merged
        val params = search.get("params") as? ObjectNode ?: objectMapper.createObjectNode().also { search.set<JsonNode>("params", it) }
        params.setAll<ObjectNode>(override as ObjectNode)
        return merged
    }

    /** The first user message as a JSON object, without its leading `@agentName` mention; null if not a JSON object. */
    private fun triggeringMessageJson(events: List<CaseEvent>): JsonNode? {
        val text =
            events
                .filterIsInstance<MessageEvent>()
                .firstOrNull { it.actor.role == ActorRole.USER }
                ?.content
                ?.filterIsInstance<MessageContent.Text>()
                ?.joinToString("\n") { it.content }
                ?.trim()
                ?.replaceFirst(Regex("^@[\\w-]+\\s+"), "")
                ?.trim()
        if (text.isNullOrBlank() || !text.startsWith("{")) return null
        return runCatching { objectMapper.readTree(text) }.getOrNull()?.takeIf { it.isObject }
    }

    private class InvalidLoopPayloadException(
        message: String,
        cause: Exception? = null,
    ) : IllegalArgumentException(message, cause)

    companion object : KLogging() {
        /**
         * Sentinel values satisfying the [Agent.llmProvider] and [Agent.llmModel] contract.
         * AgentLoop never calls an LLM — these values identify the implementation, not a provider.
         */
        const val PROVIDER_NAME = "none"
        const val MODEL_NAME = "agent-loop"
    }
}
