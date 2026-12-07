package io.whozoss.agentos.chat

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.tool.definition.ToolDefinition

/**
 * What differs between the JSON APIs [HttpChatModel] speaks: where a request goes, how a conversation is written as a
 * body, and how an answer is read. Everything else (HTTP, retries, tools, observation) is shared.
 */
internal interface WireFormat {
    /** The path of the endpoint, appended to the base URL of the provider. */
    val path: String

    /** Headers this API needs, sent before the ones of the provider, which may replace them, and the key. */
    val headers: Map<String, String>

    /** The body of one request for [messages]. The reasoning recorded on them goes with it only if [withReasoning]. */
    fun body(
        messages: List<Message>,
        options: OpenAiChatOptions,
        tools: List<ToolDefinition>,
        stream: Boolean,
        withReasoning: Boolean,
    ): ObjectNode

    /** Whether [body] sends reasoning back, which a provider may refuse. */
    fun hasReasoning(body: ObjectNode): Boolean

    /**
     * A reader for the answer to one request. The recorded reasoning is left out of what it reads when [keepReasoning]
     * says so at the end of the answer: the provider refused to have it back.
     */
    fun reader(
        model: String,
        providerCost: ProviderReportedCost?,
        keepReasoning: () -> Boolean,
    ): AnswerReader
}

/**
 * Reads one answer, blocking ([read]) or streamed ([accept]), as Spring AI [ChatResponse]s that look like those of
 * chat completions: same finish reasons, and an [org.springframework.ai.openai.api.OpenAiApi.Usage] as native usage,
 * which [CostCalculator] reads. The cost and the cache writes go to [ProviderReportedCost], as [ProviderCostCapture]
 * does for chat completions.
 *
 * Streamed, text comes as deltas. The tool calls come whole in the last chunk, with the usage and the finish reason,
 * because Spring AI's aggregator does not merge partial calls.
 *
 * Holds the state of one answer: use a new instance for each request.
 */
internal interface AnswerReader {
    /** Whether the event that ends the answer was read. A stream that stops before it was cut. */
    val finished: Boolean

    /** The whole text of the streamed answer. */
    val text: String

    fun read(response: JsonNode): ChatResponse

    /** The chunk to emit for a stream event, null when it carries nothing to forward. */
    fun accept(event: JsonNode): ChatResponse?
}

/** A failure the provider reported in the body of a 200 answer, with the HTTP status it would have had. */
internal class WireFailure(
    val status: Int,
    val body: String,
) : RuntimeException("Provider failure $status")
