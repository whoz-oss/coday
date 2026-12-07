package io.whozoss.agentos.chat

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.metadata.ChatGenerationMetadata
import org.springframework.ai.chat.metadata.ChatResponseMetadata
import org.springframework.ai.chat.metadata.DefaultUsage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.content.Media
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.openai.api.OpenAiApi
import org.springframework.ai.tool.definition.ToolDefinition
import java.util.Base64
import java.util.TreeMap

/** The `reasoning` items of the Responses API, recorded in the envelope of [RecordedReasoning]. */
internal object ResponsesReasoning {
    private const val TYPE = "reasoning"
    private val mapper = jacksonObjectMapper()

    /**
     * The reasoning items of [output] when they can be sent back: each carries its encrypted content, and all come
     * before the text and the tool calls, where [ResponsesRequestMapper] puts them. Null otherwise.
     */
    fun encode(
        model: String,
        output: List<JsonNode>,
    ): String? {
        val reasoning = output.takeWhile { it.isReasoning() }
        val replayable =
            reasoning.isNotEmpty() &&
                reasoning.all { it.path("encrypted_content").asText("").isNotEmpty() } &&
                output.drop(reasoning.size).none { it.isReasoning() }
        return if (replayable) RecordedReasoning.pack(model, reasoning.map(::toRecorded)) else null
    }

    fun decode(
        model: String,
        encoded: String?,
    ): List<JsonNode> = RecordedReasoning.unpack(model, encoded, setOf(TYPE))

    private fun toRecorded(item: JsonNode): JsonNode =
        mapper.createObjectNode().apply {
            put("type", TYPE)
            // Requesty answers blank ids, which are not ids to send back.
            item.path("id").asText("").takeIf { it.isNotBlank() }?.let { put("id", it) }
            set<JsonNode>("summary", item.path("summary").takeIf { it.isArray } ?: mapper.createArrayNode())
            put("encrypted_content", item.path("encrypted_content").asText())
        }

    private fun JsonNode.isReasoning() = path("type").asText() == TYPE
}

/** The Responses API: `POST /v1/responses`. */
internal object ResponsesWireFormat : WireFormat {
    override val path = "/v1/responses"
    override val headers = emptyMap<String, String>()

    override fun body(
        messages: List<Message>,
        options: OpenAiChatOptions,
        tools: List<ToolDefinition>,
        stream: Boolean,
        withReasoning: Boolean,
    ): ObjectNode = ResponsesRequestMapper.toBody(messages, options, tools, stream, withReasoning)

    override fun hasReasoning(body: ObjectNode): Boolean = ResponsesRequestMapper.hasReasoning(body)

    override fun reader(
        model: String,
        providerCost: ProviderReportedCost?,
        keepReasoning: () -> Boolean,
    ): AnswerReader = ResponsesReader(model, providerCost, keepReasoning)
}

/** Writes a Spring AI conversation as the body of `POST /v1/responses`. */
internal object ResponsesRequestMapper {
    private const val NO_REASONING = "none"
    private val mapper = jacksonObjectMapper()

    /**
     * The body for [messages]. Nothing is stored by the provider: AgentOS sends the whole conversation every time.
     *
     * Temperature, effort and output limit are sent only when configured, as reasoning models refuse some values.
     */
    fun toBody(
        messages: List<Message>,
        options: OpenAiChatOptions,
        tools: List<ToolDefinition>,
        stream: Boolean,
        withReasoning: Boolean,
    ): ObjectNode {
        val model = requireNotNull(options.model) { "No model configured for a Responses API call" }
        val body = mapper.createObjectNode().put("model", model).put("store", false)
        if (stream) body.put("stream", true)
        messages
            .filterIsInstance<SystemMessage>()
            .mapNotNull { it.text }
            .joinToString("\n\n")
            .takeIf { it.isNotBlank() }
            ?.let { body.put("instructions", it) }
        val input = body.putArray("input")
        messages.filterNot { it is SystemMessage }.forEach { addItems(input, it, model, withReasoning) }
        if (tools.isNotEmpty()) body.putArray("tools").let { array -> tools.forEach { array.add(toTool(it)) } }
        options.temperature?.let { body.put("temperature", it) }
        (options.maxCompletionTokens ?: options.maxTokens)?.let { body.put("max_output_tokens", it) }
        options.reasoningEffort?.let { effort ->
            body.putObject("reasoning").put("effort", effort)
            // Without it OpenAI may leave out what ResponsesReasoning sends back. Models that do not reason refuse it.
            if (effort != NO_REASONING) body.putArray("include").add("reasoning.encrypted_content")
        }
        return body
    }

    /** Whether [body] sends reasoning back, which a provider may refuse. */
    fun hasReasoning(body: ObjectNode): Boolean = body.path("input").any { it.path("type").asText() == "reasoning" }

    private fun addItems(
        input: ArrayNode,
        message: Message,
        model: String,
        withReasoning: Boolean,
    ) {
        when (message) {
            is ToolResponseMessage -> {
                message.responses.forEach {
                    input
                        .addObject()
                        .put("type", "function_call_output")
                        .put("call_id", it.id())
                        .put("output", it.responseData())
                }
            }

            is AssistantMessage -> {
                if (withReasoning && message.hasToolCalls()) {
                    ResponsesReasoning
                        .decode(model, message.metadata[RecordedReasoning.METADATA_KEY] as? String)
                        .forEach { input.add(it) }
                }
                message.text?.takeIf { it.isNotEmpty() }?.let { input.addObject().put("role", "assistant").put("content", it) }
                message.toolCalls.forEach {
                    input
                        .addObject()
                        .put("type", "function_call")
                        .put("call_id", it.id())
                        .put("name", it.name())
                        .put("arguments", it.arguments())
                }
            }

            is UserMessage -> {
                addUserItem(input, message)
            }

            else -> {
                input.addObject().put("role", "user").put("content", message.text.orEmpty())
            }
        }
    }

    private fun addUserItem(
        input: ArrayNode,
        message: UserMessage,
    ) {
        val item = input.addObject().put("role", "user")
        if (message.media.isEmpty()) {
            item.put("content", message.text.orEmpty())
            return
        }
        val parts = item.putArray("content")
        message.text?.takeIf { it.isNotBlank() }?.let { parts.addObject().put("type", "input_text").put("text", it) }
        message.media.forEach {
            parts.addObject().put("type", "input_image").put("detail", "auto").put("image_url", imageUrl(it))
        }
    }

    private fun imageUrl(media: Media): String {
        require(media.mimeType.type == "image") { "Only images can be sent to the Responses API, not ${media.mimeType}" }
        // Media built from a URI keeps it as a String; every other payload is readable as bytes.
        return media.data as? String
            ?: "data:${media.mimeType};base64,${Base64.getEncoder().encodeToString(media.dataAsByteArray)}"
    }

    private fun toTool(definition: ToolDefinition): ObjectNode {
        val schema =
            definition.inputSchema().takeIf { it.isNotBlank() }?.let { mapper.readTree(it) }
                ?: mapper.createObjectNode().put("type", "object").apply { putObject("properties") }
        return mapper
            .createObjectNode()
            .put("type", "function")
            .put("name", definition.name())
            .put("description", definition.description())
            // Unlike chat completions, this API tries strict mode when the flag is missing, which rewrites schemas with
            // optional fields. AgentOS tools routinely declare some.
            .put("strict", false)
            .apply { set<JsonNode>("parameters", schema) }
    }
}

/**
 * Reads one answer of the Responses API, see [AnswerReader].
 *
 * The reasoning is left out when [keepReasoning] says so at the end of the answer: the provider refused to have it back.
 */
internal class ResponsesReader(
    private val model: String,
    private val providerCost: ProviderReportedCost?,
    private val keepReasoning: () -> Boolean = { true },
) : AnswerReader {
    private val items = TreeMap<Int, JsonNode>()
    private val streamed = StringBuilder()
    private var textIndex: Int? = null

    override var finished = false
        private set

    override val text: String get() = streamed.toString()

    override fun read(response: JsonNode): ChatResponse {
        val output = response.path("output").toList()
        return toChatResponse(response, output, textOf(output))
    }

    override fun accept(event: JsonNode): ChatResponse? =
        when (event.path("type").asText()) {
            "response.output_text.delta", "response.refusal.delta" -> {
                textChunk(event)
            }

            "response.output_item.done" -> {
                items[event.path("output_index").asInt(items.size)] = event.path("item")
                null
            }

            "response.completed", "response.incomplete", "response.failed" -> {
                lastChunk(event.path("response"))
            }

            "error" -> {
                throw failure(event.path("error").takeIf { it.isObject } ?: event)
            }

            // A router may report its own errors without an event type.
            else -> {
                if (event.path("error").isObject && !event.has("type")) throw failure(event.path("error"))
                null
            }
        }

    private fun textChunk(event: JsonNode): ChatResponse? {
        val delta = event.path("delta").asText("")
        if (delta.isEmpty()) return null
        // Two messages in one answer (a comment, then the answer) are two paragraphs, not one sentence.
        val index = event.path("output_index").asInt(0)
        val separator = if (textIndex != null && textIndex != index) PARAGRAPH else ""
        textIndex = index
        streamed.append(separator).append(delta)
        return ChatResponse(listOf(Generation(AssistantMessage(separator + delta))))
    }

    private fun lastChunk(response: JsonNode): ChatResponse {
        finished = true
        val output = items.values.toList().ifEmpty { response.path("output").toList() }
        // A router that sends no delta still gives the text with the items.
        val rest = if (streamed.isEmpty()) textOf(output).also { streamed.append(it) } else ""
        return toChatResponse(response, output, rest)
    }

    private fun toChatResponse(
        response: JsonNode,
        output: List<JsonNode>,
        text: String,
    ): ChatResponse {
        val status = response.path("status").asText()
        if (status == "failed" || status == "cancelled") throw failure(response.path("error"))
        val toolCalls =
            output
                .filter { it.path("type").asText() == "function_call" }
                .map {
                    AssistantMessage.ToolCall(
                        it.path("call_id").asText(),
                        "function",
                        it.path("name").asText(),
                        it.path("arguments").asText(""),
                    )
                }
        val reasoning = if (toolCalls.isNotEmpty() && keepReasoning()) ResponsesReasoning.encode(model, output) else null
        val message =
            AssistantMessage
                .builder()
                .content(text)
                .toolCalls(toolCalls)
                .properties(reasoning?.let { mapOf<String, Any>(RecordedReasoning.METADATA_KEY to it) } ?: emptyMap())
                .build()
        val generation =
            ChatGenerationMetadata.builder().finishReason(finishReason(response, toolCalls.isNotEmpty())).build()
        val metadata =
            ChatResponseMetadata
                .builder()
                .id(response.path("id").asText(""))
                .model(response.path("model").asText(model))
        usageOf(response.path("usage"))?.let { metadata.usage(it) }
        return ChatResponse(listOf(Generation(message, generation)), metadata.build())
    }

    /** Requesty leaves `incomplete_details` out, and the output limit is the usual cause: it is the default. */
    private fun finishReason(
        response: JsonNode,
        hasToolCalls: Boolean,
    ): String =
        when {
            response.path("status").asText() == "incomplete" ->
                if (response.path("incomplete_details").path("reason").asText() == "content_filter") "content_filter" else "length"
            hasToolCalls -> "tool_calls"
            else -> "stop"
        }

    private fun usageOf(usage: JsonNode): DefaultUsage? {
        if (!usage.isObject) return null
        val details = usage.path("input_tokens_details")
        usage
            .path("cost")
            .takeIf { it.isNumber }
            ?.doubleValue()
            ?.takeIf { it.isFinite() && it >= 0 }
            ?.let { providerCost?.report(it) }
        details
            .path("cache_write_tokens")
            .takeIf { it.isIntegralNumber }
            ?.longValue()
            ?.takeIf { it >= 0 }
            ?.let { providerCost?.reportCacheWrites(it) }
        val input = usage.path("input_tokens").asInt(0)
        val output = usage.path("output_tokens").asInt(0)
        val total = usage.path("total_tokens").asInt(input + output)
        val native =
            OpenAiApi.Usage(
                output,
                input,
                total,
                OpenAiApi.Usage.PromptTokensDetails(0, details.path("cached_tokens").asInt(0)),
                OpenAiApi.Usage.CompletionTokenDetails(
                    usage.path("output_tokens_details").path("reasoning_tokens").asInt(0),
                    0,
                    0,
                    0,
                ),
            )
        return DefaultUsage(input, output, total, native)
    }

    private fun textOf(output: List<JsonNode>): String =
        output
            .filter { it.path("type").asText() == "message" }
            .map { item -> item.path("content").joinToString("") { it.path("text").asText("") + it.path("refusal").asText("") } }
            .filter { it.isNotEmpty() }
            .joinToString(PARAGRAPH)

    private fun failure(error: JsonNode): WireFailure {
        val code = error.path("code").asText("")
        val status =
            when {
                code.toIntOrNull() in 400..599 -> code.toInt()
                code == "rate_limit_exceeded" -> 429
                code.isBlank() || code == "server_error" -> 500
                else -> 400
            }
        return WireFailure(status, error.toString())
    }

    private companion object {
        const val PARAGRAPH = "\n\n"
    }
}
