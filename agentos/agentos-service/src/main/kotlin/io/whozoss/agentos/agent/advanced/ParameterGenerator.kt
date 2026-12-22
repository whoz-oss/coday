package io.whozoss.agentos.agent.advanced

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.agentos.agent.AgentAdvancedContext
import io.whozoss.agentos.metrics.ToolMetricsService
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.IntentionGeneratedEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.tool.EnrichmentPhaseTrace
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.util.AttemptFailure
import io.whozoss.agentos.util.AttemptResult
import io.whozoss.agentos.util.AttemptSuccess
import io.whozoss.agentos.util.mapWhile
import io.whozoss.agentos.util.retryWithFallback
import java.util.UUID
import mu.KLogging
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.prompt.Prompt

/**
 * Turns an intention into a [ToolRequestEvent] for a given tool, used by every [ToolStep]
 * for its own tool: runs the tool's enrichment phases if it declares any, then asks the LLM for
 * JSON parameters matching the tool's input schema, with retries on invalid JSON.
 */
internal class ParameterGenerator(
    private val agentName: String,
    private val context: AgentAdvancedContext,
    private val objectMapper: ObjectMapper,
    private val toolInvoker: ToolInvoker,
    private val toolMetricsService: ToolMetricsService?,
) {
    suspend fun generate(
        run: AgentRun,
        tool: StandardTool<*>,
        intention: IntentionGeneratedEvent,
    ): ToolRequestEvent =
        generateParameters(
            tool = tool,
            accumulatedEvents = run.history,
            intentionEvent = intention,
            namespaceId = run.namespaceId,
            caseId = run.caseId,
            toolRequestId = UUID.randomUUID().toString(),
            emitEvent = run::emit,
        )

    private suspend fun generateParameters(
        tool: StandardTool<*>,
        accumulatedEvents: List<CaseEvent>,
        intentionEvent: IntentionGeneratedEvent,
        namespaceId: UUID,
        caseId: UUID,
        toolRequestId: String,
        emitEvent: suspend (CaseEvent) -> Unit,
    ): ToolRequestEvent {
        // Enrichment loop for multi-phase parameter preparation
        val enrichmentResult =
            if (tool.getIntermediatePhaseCount() > 0) {
                runEnrichmentPhases(tool, accumulatedEvents, intentionEvent, namespaceId)
            } else {
                null
            }

        val enrichmentBlock =
            enrichmentResult?.content?.let {
                "\n\nContext from preparation phases:\n$it"
            } ?: ""

        val basePrompt =
            """
Generate the parameters for the tool call below. You must generate a JSON object corresponding to the given input json schema.

Tool: ${tool.name}
Description: ${tool.description}
Input JSON Schema:
```
${tool.inputSchema}
```

Intention: ${intentionEvent.intention}$enrichmentBlock

Output requirements:
- Wrap the JSON object in <parameter> tags: <parameter>{ ... }</parameter>
- Inside the tags, start your response with `{` and end it with `}`.
- Do not emit any text, whitespace, or tokens before `{` or after `}` inside the tags.
- Do not use XML, tool-call wrappers, function tags, markdown, code fences, or any structural syntax other than JSON.
- Do not include comments, explanations, or reasoning.
- Only include properties defined in the schema.
            """.trimIndent()
        val accumulatedEventsWithoutCurrentToolCall = accumulatedEvents.dropLast(1)

        logger.debug { "[$agentName] generateParameters for '${tool.name}'" }
        logger.trace { "[$agentName] generateParameters prompt:\n$basePrompt" }

        val enrichmentTraces = enrichmentResult?.traces

        val result =
            retryWithFallback<String, ToolRequestEvent>(
                maxAttempts = MAX_PARAMETER_ATTEMPTS,
                fallback = { lastRaw ->
                    logger.error {
                        "[$agentName] generateParameters: all $MAX_PARAMETER_ATTEMPTS attempts produced invalid JSON for '${tool.name}'. Last raw: $lastRaw"
                    }
                    // Do NOT pass the invalid output to the tool — it would cause a server-side
                    // error (e.g. HTTP 500) instead of a clean failure the agent can reason about.
                    // args=null signals the failure; the WarnEvent is emitted below after returning
                    // from retryWithFallback (fallback lambda is not suspend).
                    ToolRequestEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        toolRequestId = toolRequestId,
                        toolName = tool.name,
                        args = null,
                        enrichmentPhases = enrichmentTraces,
                    )
                },
            ) { previousRaw ->
                attemptParameterGeneration(
                    basePrompt = basePrompt,
                    events = accumulatedEventsWithoutCurrentToolCall,
                    toolName = tool.name,
                    namespaceId = namespaceId,
                    caseId = caseId,
                    toolRequestId = toolRequestId,
                    previousRaw = previousRaw,
                    enrichmentTraces = enrichmentTraces,
                )
            }

        // args=null means all retries were exhausted — emit a WarnEvent so the failure
        // is visible in the case event stream (cannot be done inside the non-suspend fallback).
        if (result.args == null) {
            val message =
                "Failed to generate valid JSON parameters for '${tool.name}' after $MAX_PARAMETER_ATTEMPTS attempts."
            emitEvent(WarnEvent(namespaceId = namespaceId, caseId = caseId, message = message))
            toolMetricsService?.recordParameterGenerationFailure(
                toolName = tool.name,
                agentName = agentName,
                namespaceId = namespaceId,
            )
        }

        return result
    }

    private fun attemptParameterGeneration(
        basePrompt: String,
        events: List<CaseEvent>,
        toolName: String,
        namespaceId: UUID,
        caseId: UUID,
        toolRequestId: String,
        previousRaw: String?,
        enrichmentTraces: List<EnrichmentPhaseTrace>? = null,
    ): AttemptResult<String, ToolRequestEvent> {
        val retryHint =
            previousRaw?.let {
                """
                PREVIOUS FAILED ATTEMPT(S):
                The following output(s) were produced but are NOT valid JSON. Do NOT reproduce them:
                ---
                $it
                ---
                Generate ONLY a valid JSON object matching the schema. No explanation, no markdown fences.
                """.trimIndent()
            }
        val prompt = listOfNotNull(basePrompt, retryHint).joinToString("\n\n")

        val messages = context.buildMessages(events, prompt)
        val raw = callLlmForParameters(messages)

        logger.trace { "[$agentName] generateParameters raw response for '$toolName': $raw" }

        return if (isValidJson(raw)) {
            AttemptSuccess(
                ToolRequestEvent(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    toolRequestId = toolRequestId,
                    toolName = toolName,
                    args = raw,
                    enrichmentPhases = enrichmentTraces,
                ),
            )
        } else {
            logger.warn { "[$agentName] generateParameters: invalid JSON for '$toolName'. Raw: $raw" }
            AttemptFailure(raw)
        }
    }

    private fun callLlmForParameters(messages: List<Message>): String =
        stripJsonFence(
            context.chatClient
                .prompt(Prompt(messages))
                .call()
                .content() ?: "{}",
        )

    private fun isValidJson(raw: String): Boolean =
        runCatching {
            objectMapper.readTree(raw)
        }.isSuccess

    /**
     * Runs all enrichment phases declared by [tool] and returns an [EnrichmentPhasesResult]
     * containing the final accumulated content (to inject into the parameter-generation
     * prompt) and the per-phase traces (to attach to the resulting [ToolRequestEvent]).
     *
     * On phase failure the loop returns early, but the traces collected up to and
     * including the failed phase are still returned so they are persisted for debugging.
     */
    private suspend fun runEnrichmentPhases(
        tool: StandardTool<*>,
        accumulatedEvents: List<CaseEvent>,
        intentionEvent: IntentionGeneratedEvent,
        namespaceId: UUID,
    ): EnrichmentPhasesResult {
        var previousContent: String? = null
        val traces =
            (0 until tool.getIntermediatePhaseCount()).mapWhile(
                transform = { phaseIndex ->
                    runEnrichmentPhase(
                        tool,
                        phaseIndex,
                        previousContent,
                        accumulatedEvents,
                        intentionEvent,
                        namespaceId,
                    ).also { trace -> if (trace.success) previousContent = trace.enrichmentContent }
                },
                predicate = { phaseIndex, trace ->
                    trace.success.also {
                        if (!it) logger.warn { "[$agentName] enrichment phase $phaseIndex failed for '${tool.name}'" }
                    }
                },
            )
        return EnrichmentPhasesResult(
            content = traces.lastOrNull { it.success }?.enrichmentContent,
            traces = traces,
        )
    }

    private suspend fun runEnrichmentPhase(
        tool: StandardTool<*>,
        phaseIndex: Int,
        previousContent: String?,
        accumulatedEvents: List<CaseEvent>,
        intentionEvent: IntentionGeneratedEvent,
        namespaceId: UUID,
    ): EnrichmentPhaseTrace {
        val descriptor = tool.getIntermediatePhaseDescriptor(phaseIndex, previousContent)

        val fullPrompt =
            """
${descriptor.prompt}

Input JSON Schema:
```
${descriptor.inputSchema}
```

Intention: ${intentionEvent.intention}

Generate ONLY the JSON object matching the input schema above, Output requirements:
- Start your response with the character `{` and end it with `}`.
- Do not emit any text, whitespace, or tokens before `{` or after `}`.
- Do not use XML, tool-call wrappers, function tags, markdown, code fences, or any structural syntax other than JSON.
- Do not include comments, explanations, or reasoning.
- Only include properties defined in the schema.
            """.trimIndent()

        val messages = context.buildMessages(accumulatedEvents.dropLast(1), fullPrompt)

        logger.debug { "[$agentName] enrichment phase $phaseIndex for '${tool.name}' — sending ${messages.size} messages" }

        val phaseJson = callLlmForParameters(messages)

        logger.debug { "[$agentName] enrichment phase $phaseIndex result for '${tool.name}': $phaseJson" }

        val toolCtx = toolInvoker.contextFor(tool.name, namespaceId)
        val result = tool.enrich(phaseIndex, phaseJson, toolCtx)

        return EnrichmentPhaseTrace(
            phaseIndex = phaseIndex,
            prompt = descriptor.prompt,
            llmOutput = phaseJson,
            enrichmentContent = result.content,
            success = result.success,
        )
    }

    /**
     * Strips formatting wrappers around a JSON payload, in priority order:
     * 1. `<parameter>...</parameter>` tags — the canonical format requested in the prompt
     * 2. Markdown code fences ` ```json ... ``` ` — tolerated as a fallback
     * 3. Raw string — last resort if neither wrapper is present
     */
    private fun stripJsonFence(raw: String): String =
        PARAMETER_TAG_REGEX
            .find(raw)
            ?.groupValues
            ?.get(1)
            ?.trim()
            ?: JSON_FENCE_REGEX
                .matchEntire(raw)
                ?.groupValues
                ?.get(1)
                ?.trim()
            ?: raw

    private data class EnrichmentPhasesResult(
        val content: String?,
        val traces: List<EnrichmentPhaseTrace>,
    )

    companion object : KLogging() {
        const val MAX_PARAMETER_ATTEMPTS = 3

        /**
         * Matches JSON content inside `<parameter>...</parameter>` tags.
         * This is the canonical output format requested in the parameter generation prompt.
         */
        private val PARAMETER_TAG_REGEX =
            Regex(
                """<parameter>\s*(.*?)\s*</parameter>""",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
            )

        private val JSON_FENCE_REGEX =
            Regex(
                """^```(?:json)?\s*(.*?)\s*```$""",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
            )
    }
}
