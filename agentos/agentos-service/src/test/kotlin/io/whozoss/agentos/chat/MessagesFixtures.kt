package io.whozoss.agentos.chat

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.TreeMap

/**
 * The streams of Anthropic's Messages API through Requesty recorded in `src/test/resources/anthropic-messages`, as text
 * and as events. Signatures and encrypted data were replaced by short placeholders, and the ids of Requesty by `msg_1`.
 */
internal object MessagesFixtures {
    private val mapper = ObjectMapper()

    /** The stream `name`.sse as the provider sent it. */
    fun sse(name: String): String =
        checkNotNull(javaClass.getResourceAsStream("/anthropic-messages/$name.sse")) { "No fixture $name" }
            .use { it.readAllBytes().toString(Charsets.UTF_8) }

    /** The JSON of each `data:` line of [sse], in order. */
    fun events(sse: String): List<JsonNode> =
        sse
            .lineSequence()
            .filter { it.startsWith("data:") }
            .map { mapper.readTree(it.removePrefix("data:").trim()) }
            .toList()

    /**
     * The body a blocking call would have received for the stream [sse]: its blocks put together, the stop reason and
     * the usage of its last event over the one of its first. A tool input that was cut is left as `{}`: a blocking
     * answer always holds an object.
     */
    fun blockingBody(sse: String): JsonNode {
        val events = events(sse)
        val message = events.first { it.path("type").asText() == "message_start" }.path("message").deepCopy<ObjectNode>()
        val blocks = TreeMap<Int, ObjectNode>()
        val inputs = TreeMap<Int, StringBuilder>()
        events.forEach { event ->
            val index = event.path("index").asInt()
            val delta = event.path("delta")
            when (event.path("type").asText()) {
                "content_block_start" -> {
                    val block = event.path("content_block")
                    blocks[index] = mapper.createObjectNode().put("type", block.path("type").asText())
                    when (block.path("type").asText()) {
                        "text" -> blocks.getValue(index).put("text", "")
                        "thinking" -> blocks.getValue(index).put("thinking", "").put("signature", "")
                        "redacted_thinking" -> blocks.getValue(index).put("data", block.path("data").asText())
                        "tool_use" -> blocks.getValue(index).put("id", block.path("id").asText()).put("name", block.path("name").asText())
                    }
                    inputs[index] = StringBuilder()
                }

                "content_block_delta" -> {
                    val block = blocks.getValue(index)
                    when (delta.path("type").asText()) {
                        "text_delta" -> block.put("text", block.path("text").asText() + delta.path("text").asText())
                        "thinking_delta" -> block.put("thinking", block.path("thinking").asText() + delta.path("thinking").asText())
                        "signature_delta" -> block.put("signature", block.path("signature").asText() + delta.path("signature").asText())
                        "input_json_delta" -> inputs.getValue(index).append(delta.path("partial_json").asText())
                    }
                }

                "message_delta" -> {
                    message.put("stop_reason", delta.path("stop_reason").asText())
                    (message.get("usage") as ObjectNode).setAll<ObjectNode>(event.path("usage") as ObjectNode)
                }
            }
        }
        val content = message.putArray("content")
        blocks.forEach { (index, block) ->
            if (block.path("type").asText() == "tool_use") {
                block.set<JsonNode>("input", runCatching { mapper.readTree(inputs.getValue(index).toString()) }.getOrNull()?.takeIf { it.isObject } ?: mapper.createObjectNode())
            }
            content.add(block)
        }
        return message
    }
}
