package io.whozoss.agentos.chat

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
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

private val json = jacksonObjectMapper()

/** The `thinking` and `redacted_thinking` blocks of the Messages API, in the envelope of [RecordedReasoning]. */
internal object MessagesThinking {
    private const val THINKING = "thinking"
    private const val REDACTED = "redacted_thinking"
    private val types = setOf(THINKING, REDACTED)

    /**
     * The thinking blocks at the start of [content], stored as received, when they can be sent back: each carries its
     * signature (or its data when redacted), and none comes after another block, where [MessagesRequestMapper] puts
     * them. Null otherwise.
     */
    fun encode(
        model: String,
        content: List<JsonNode>,
    ): String? {
        val thinking = content.takeWhile { it.isThinking() }
        val replayable =
            thinking.isNotEmpty() &&
                thinking.all { it.isSigned() } &&
                content.drop(thinking.size).none { it.isThinking() }
        return if (replayable) RecordedReasoning.pack(model, thinking.map(::toRecorded)) else null
    }

    fun decode(
        model: String,
        encoded: String?,
    ): List<JsonNode> = RecordedReasoning.unpack(model, encoded, types)

    /** Whether [content], the blocks of a message, holds thinking. */
    fun isIn(content: JsonNode): Boolean = content.any { it.isThinking() }

    private fun toRecorded(block: JsonNode): JsonNode =
        json.createObjectNode().apply {
            put("type", block.path("type").asText())
            if (block.path("type").asText() == THINKING) {
                // Asked not to be shown, the thinking can be empty: the signature is what the provider checks.
                put("thinking", block.path("thinking").asText(""))
                put("signature", block.path("signature").asText())
            } else {
                put("data", block.path("data").asText())
            }
        }

    private fun JsonNode.isThinking() = path("type").asText() in types

    private fun JsonNode.isSigned() =
        when (path("type").asText()) {
            THINKING -> path("signature").asText("").isNotEmpty()
            else -> path("data").asText("").isNotEmpty()
        }
}

/** The Messages API: `POST /v1/messages`, with the cache markers of [promptCacheTtl]. */
internal class MessagesWireFormat(
    private val promptCacheTtl: PromptCacheTtl,
) : WireFormat {
    override val path = "/v1/messages"
    override val headers = mapOf("anthropic-version" to "2023-06-01")

    override fun body(
        messages: List<Message>,
        options: OpenAiChatOptions,
        tools: List<ToolDefinition>,
        stream: Boolean,
        withReasoning: Boolean,
    ): ObjectNode = MessagesRequestMapper.toBody(messages, options, tools, stream, withReasoning, promptCacheTtl)

    override fun hasReasoning(body: ObjectNode): Boolean =
        body.path("messages").any { MessagesThinking.isIn(it.path("content")) }

    override fun reader(
        model: String,
        providerCost: ProviderReportedCost?,
        keepReasoning: () -> Boolean,
    ): AnswerReader = MessagesReader(model, providerCost, keepReasoning)
}

/** Writes a Spring AI conversation as the body of `POST /v1/messages`. */
internal object MessagesRequestMapper {
    /** The API requires `max_tokens`: Requesty answers an empty content without it. */
    const val DEFAULT_MAX_TOKENS = 64_000

    private const val NO_REASONING = "none"

    /** Strict, so that arguments cut by the token limit are not mistaken for an object. */
    private val mapper = jacksonObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    /**
     * The body for [messages], in their order and without merging: the API accepts consecutive messages of one role.
     *
     * Every content is an array of blocks, never a bare string, so that a message has the same form with and without
     * a cache marker: the markers of [ttl] on the system block and on the last block of the last message are the only
     * thing that changes in it from one request to the next. Blank text is refused by the API: it is left out, and so
     * is a message left with no block.
     *
     * Temperature is sent only when configured. No effort sends no thinking setting, which is the model's default.
     */
    fun toBody(
        messages: List<Message>,
        options: OpenAiChatOptions,
        tools: List<ToolDefinition>,
        stream: Boolean,
        withReasoning: Boolean,
        ttl: PromptCacheTtl,
    ): ObjectNode {
        val model = requireNotNull(options.model) { "No model configured for a Messages API call" }
        val body = mapper.createObjectNode().put("model", model)
        body.put("max_tokens", options.maxCompletionTokens ?: options.maxTokens ?: DEFAULT_MAX_TOKENS)
        if (stream) body.put("stream", true)
        messages
            .filterIsInstance<SystemMessage>()
            .mapNotNull { it.text }
            .joinToString("\n\n")
            .let(::textBlock)
            ?.let { body.putArray("system").add(it) }
        val conversation = body.putArray("messages")
        messages
            .filterNot { it is SystemMessage }
            .mapNotNull { toMessage(it, model, withReasoning) }
            .forEach { conversation.add(it) }
        if (tools.isNotEmpty()) body.putArray("tools").let { array -> tools.forEach { array.add(toTool(it)) } }
        options.temperature?.let { body.put("temperature", it) }
        addThinking(body, options.reasoningEffort)
        addCacheMarkers(body, ttl)
        return body
    }

    /** Disabled for `none`, adaptive at the level asked for otherwise. It is never shown: the signature is enough. */
    private fun addThinking(
        body: ObjectNode,
        effort: String?,
    ) {
        when (effort) {
            null -> Unit
            NO_REASONING -> body.putObject("thinking").put("type", "disabled")
            else -> {
                body.putObject("thinking").put("type", "adaptive").put("display", "omitted")
                body.putObject("output_config").put("effort", effort)
            }
        }
    }

    /** `requesty.auto_cache` is set to false, as [RequestyPromptCache] does: the router adds no marker of its own. */
    private fun addCacheMarkers(
        body: ObjectNode,
        ttl: PromptCacheTtl,
    ) {
        val system = body.path("system").lastOrNull()
        val last = body.path("messages").lastOrNull()?.path("content")?.lastOrNull()
        val marked = listOfNotNull(system, last).filterIsInstance<ObjectNode>()
        marked.forEach { it.set<JsonNode>("cache_control", RequestyPromptCache.cacheControl(ttl)) }
        if (marked.isNotEmpty()) body.putObject("requesty").put("auto_cache", false)
    }

    private fun toMessage(
        message: Message,
        model: String,
        withReasoning: Boolean,
    ): ObjectNode? {
        val blocks =
            when (message) {
                is ToolResponseMessage -> toolResults(message)
                is AssistantMessage -> assistantBlocks(message, model, withReasoning)
                is UserMessage -> userBlocks(message)
                else -> listOfNotNull(textBlock(message.text))
            }
        val role = if (message is AssistantMessage) "assistant" else "user"
        return blocks.takeIf { it.isNotEmpty() }?.let {
            mapper.createObjectNode().put("role", role).apply { putArray("content").addAll(it) }
        }
    }

    /** The thinking of its turn first, then the text, then the calls, as the model produced them. */
    private fun assistantBlocks(
        message: AssistantMessage,
        model: String,
        withReasoning: Boolean,
    ): List<JsonNode> {
        val thinking =
            if (withReasoning && message.hasToolCalls()) {
                MessagesThinking.decode(model, message.metadata[RecordedReasoning.METADATA_KEY] as? String)
            } else {
                emptyList()
            }
        val calls =
            message.toolCalls.map {
                mapper
                    .createObjectNode()
                    .put("type", "tool_use")
                    .put("id", it.id())
                    .put("name", it.name())
                    .apply { set<JsonNode>("input", inputOf(it.arguments())) }
            }
        return thinking + listOfNotNull(textBlock(message.text)) + calls
    }

    /** `input` must be an object: arguments that are not one (an answer cut by the token limit) are kept as text. */
    private fun inputOf(arguments: String): ObjectNode =
        when {
            arguments.isBlank() -> mapper.createObjectNode()
            else ->
                runCatching { mapper.readTree(arguments) }.getOrNull() as? ObjectNode
                    ?: mapper.createObjectNode().put("invalid_json", arguments)
        }

    private fun toolResults(message: ToolResponseMessage): List<JsonNode> =
        message.responses.map {
            mapper
                .createObjectNode()
                .put("type", "tool_result")
                .put("tool_use_id", it.id())
                .put("content", it.responseData())
        }

    private fun userBlocks(message: UserMessage): List<JsonNode> =
        listOfNotNull(textBlock(message.text)) + message.media.map(::imageBlock)

    private fun textBlock(text: String?): ObjectNode? =
        text?.takeIf { it.isNotBlank() }?.let { mapper.createObjectNode().put("type", "text").put("text", it) }

    private fun imageBlock(media: Media): ObjectNode {
        require(media.mimeType.type == "image") { "Only images can be sent to the Messages API, not ${media.mimeType}" }
        val image = mapper.createObjectNode().put("type", "image")
        val source = image.putObject("source")
        // Media built from a URI keeps it as a String; every other payload is readable as bytes.
        when (val data = media.data) {
            is String -> source.put("type", "url").put("url", data)
            else ->
                source
                    .put("type", "base64")
                    .put("media_type", "${media.mimeType.type}/${media.mimeType.subtype}")
                    .put("data", Base64.getEncoder().encodeToString(media.dataAsByteArray))
        }
        return image
    }

    private fun toTool(definition: ToolDefinition): ObjectNode {
        val schema =
            definition.inputSchema().takeIf { it.isNotBlank() }?.let { mapper.readTree(it) }
                ?: mapper.createObjectNode().put("type", "object").apply { putObject("properties") }
        return mapper
            .createObjectNode()
            .put("name", definition.name())
            .put("description", definition.description())
            .apply { set<JsonNode>("input_schema", schema) }
    }
}

/**
 * Reads one answer of the Messages API, see [AnswerReader]. The blocks of a stream are keyed on the `index` of their
 * event: the one inside `content_block` is always 0 on Requesty.
 *
 * Only the text is streamed. The thinking is recorded with the tool calls, see [MessagesThinking], unless
 * [keepReasoning] says at the end of the answer that the provider refused to have it back.
 */
internal class MessagesReader(
    private val model: String,
    private val providerCost: ProviderReportedCost?,
    private val keepReasoning: () -> Boolean = { true },
) : AnswerReader {
    /** A content block as it builds up. */
    private class Block(
        val type: String,
        val id: String = "",
        val name: String = "",
        val data: String = "",
    ) {
        val text = StringBuilder()
        val thinking = StringBuilder()
        val signature = StringBuilder()
        val input = StringBuilder()

        /** The block as the API gives it, without its tool input, which may be cut. */
        fun toNode(): JsonNode =
            json.createObjectNode().apply {
                put("type", type)
                when (type) {
                    "text" -> put("text", text.toString())
                    "thinking" -> put("thinking", thinking.toString()).put("signature", signature.toString())
                    "redacted_thinking" -> put("data", data)
                    "tool_use" -> put("id", id).put("name", name)
                }
            }
    }

    private val blocks = TreeMap<Int, Block>()
    private val streamed = StringBuilder()
    private var textIndex: Int? = null
    private var start: JsonNode = EMPTY
    private var stopReason: String? = null
    private var finalUsage: JsonNode = EMPTY

    override var finished = false
        private set

    override val text: String get() = streamed.toString()

    override fun read(response: JsonNode): ChatResponse {
        if (response.path("type").asText() == "error" || response.path("error").isObject) throw failure(response.path("error"))
        val content = response.path("content").map(::blockOf)
        val stopReason = response.path("stop_reason").asText("")
        return toChatResponse(response, content, stopReason, response.path("usage"), EMPTY, textOf(content))
    }

    override fun accept(event: JsonNode): ChatResponse? =
        when (event.path("type").asText()) {
            "message_start" -> {
                start = event.path("message")
                null
            }

            "content_block_start" -> {
                blocks[event.path("index").asInt(blocks.size)] = blockOf(event.path("content_block"))
                null
            }

            "content_block_delta" -> {
                val index = event.path("index").asInt(-1)
                blocks[index]?.let { addDelta(index, it, event.path("delta")) }
            }

            "message_delta" -> {
                stopReason = event.path("delta").path("stop_reason").asText("")
                finalUsage = event.path("usage")
                null
            }

            "message_stop" -> {
                finished = true
                toChatResponse(start, blocks.values.toList(), stopReason.orEmpty(), finalUsage, start.path("usage"), "")
            }

            "error" -> {
                throw failure(event.path("error").takeIf { it.isObject } ?: event)
            }

            // `ping` and `content_block_stop` carry nothing to forward. A router may report its own errors without a type.
            else -> {
                if (event.path("error").isObject && !event.has("type")) throw failure(event.path("error"))
                null
            }
        }

    private fun blockOf(node: JsonNode): Block =
        Block(
            node.path("type").asText(),
            node.path("id").asText(""),
            node.path("name").asText(""),
            node.path("data").asText(""),
        ).also { block ->
            block.text.append(node.path("text").asText(""))
            block.thinking.append(node.path("thinking").asText(""))
            block.signature.append(node.path("signature").asText(""))
            // A whole answer holds the input as an object, a stream builds it from the deltas.
            node.path("input").takeIf { it.isObject }?.let { block.input.append(it.toString()) }
        }

    /** Each delta carries every field, empty but the one its type names. Only text is forwarded. */
    private fun addDelta(
        index: Int,
        block: Block,
        delta: JsonNode,
    ): ChatResponse? =
        when (delta.path("type").asText()) {
            "text_delta" -> {
                textChunk(index, block, delta.path("text").asText(""))
            }

            "thinking_delta" -> {
                block.thinking.append(delta.path("thinking").asText(""))
                null
            }

            "signature_delta" -> {
                block.signature.append(delta.path("signature").asText(""))
                null
            }

            "input_json_delta" -> {
                block.input.append(delta.path("partial_json").asText(""))
                null
            }

            else -> {
                null
            }
        }

    private fun textChunk(
        index: Int,
        block: Block,
        delta: String,
    ): ChatResponse? {
        if (delta.isEmpty()) return null
        block.text.append(delta)
        // Two text blocks of one answer (a comment, then the answer) are two paragraphs, not one sentence.
        val separator = if (textIndex != null && textIndex != index) PARAGRAPH else ""
        textIndex = index
        streamed.append(separator).append(delta)
        return ChatResponse(listOf(Generation(AssistantMessage(separator + delta))))
    }

    /** [usage] field by field, [fallback] (the usage of `message_start`) for the fields it does not hold. */
    private fun toChatResponse(
        message: JsonNode,
        content: List<Block>,
        stopReason: String,
        usage: JsonNode,
        fallback: JsonNode,
        text: String,
    ): ChatResponse {
        val toolCalls =
            content
                .filter { it.type == "tool_use" }
                .map { AssistantMessage.ToolCall(it.id, "function", it.name, it.input.toString().ifBlank { "{}" }) }
        val reasoning =
            if (toolCalls.isNotEmpty() && keepReasoning()) MessagesThinking.encode(model, content.map { it.toNode() }) else null
        val answer =
            AssistantMessage
                .builder()
                .content(text)
                .toolCalls(toolCalls)
                .properties(reasoning?.let { mapOf<String, Any>(RecordedReasoning.METADATA_KEY to it) } ?: emptyMap())
                .build()
        val generation = ChatGenerationMetadata.builder().finishReason(finishReason(stopReason)).build()
        val metadata =
            ChatResponseMetadata
                .builder()
                .id(message.path("id").asText(""))
                .model(message.path("model").asText(model))
        usageOf(usage, fallback)?.let { metadata.usage(it) }
        return ChatResponse(listOf(Generation(answer, generation)), metadata.build())
    }

    private fun finishReason(stopReason: String): String =
        when (stopReason) {
            "tool_use" -> "tool_calls"
            "max_tokens", "model_context_window_exceeded" -> "length"
            "refusal" -> "content_filter"
            else -> "stop"
        }

    /**
     * Here `input_tokens` leaves out the cached tokens, which are counted apart: the prompt is all of them, and
     * [CostCalculator] takes the cache reads from the native usage. The cost and the cache writes go to [providerCost].
     */
    private fun usageOf(
        usage: JsonNode,
        fallback: JsonNode,
    ): DefaultUsage? {
        fun field(name: String): JsonNode =
            usage.path(name).takeUnless { it.isMissingNode || it.isNull } ?: fallback.path(name)

        if (USAGE_FIELDS.all { field(it).isMissingNode }) return null
        field("cost")
            .takeIf { it.isNumber }
            ?.doubleValue()
            ?.takeIf { it.isFinite() && it >= 0 }
            ?.let { providerCost?.report(it) }
        field("cache_creation_input_tokens")
            .takeIf { it.isIntegralNumber }
            ?.longValue()
            ?.takeIf { it >= 0 }
            ?.let { providerCost?.reportCacheWrites(it) }
        val read = field("cache_read_input_tokens").asInt(0)
        val prompt = field("input_tokens").asInt(0) + read + field("cache_creation_input_tokens").asInt(0)
        val output = field("output_tokens").asInt(0)
        val native =
            OpenAiApi.Usage(
                output,
                prompt,
                prompt + output,
                OpenAiApi.Usage.PromptTokensDetails(0, read),
                OpenAiApi.Usage.CompletionTokenDetails(0, 0, 0, 0),
            )
        return DefaultUsage(prompt, output, prompt + output, native)
    }

    private fun textOf(content: List<Block>): String =
        content
            .filter { it.type == "text" }
            .map { it.text.toString() }
            .filter { it.isNotEmpty() }
            .joinToString(PARAGRAPH)

    private fun failure(error: JsonNode): WireFailure {
        val status =
            when (error.path("type").asText("")) {
                "invalid_request_error" -> 400
                "not_found_error" -> 404
                "request_too_large" -> 413
                "authentication_error" -> 401
                "permission_error" -> 403
                "rate_limit_error" -> 429
                "overloaded_error" -> 529
                else -> 500
            }
        return WireFailure(status, error.toString())
    }

    private companion object {
        const val PARAGRAPH = "\n\n"
        val EMPTY: JsonNode = json.createObjectNode()
        val USAGE_FIELDS =
            listOf("input_tokens", "output_tokens", "cache_read_input_tokens", "cache_creation_input_tokens", "cost")
    }
}
