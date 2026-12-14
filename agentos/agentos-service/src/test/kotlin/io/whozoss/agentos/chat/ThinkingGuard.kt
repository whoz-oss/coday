package io.whozoss.agentos.chat

import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.util.concurrent.ConcurrentHashMap

/**
 * Anthropic's prefix check, for [ProviderStubServer]: a thinking block is accepted only after the very system, tools and
 * messages it was produced after, and after the same thinking block unless it is the first one sent. The cache markers
 * do not count, nor the form of a text. A signature must be used once among the answers of a test.
 * https://platform.claude.com/docs/en/build-with-claude/preserved-thinking/prefix-checks
 */
internal class ThinkingGuard {
    private data class Prefix(
        val content: List<JsonNode>,
        val previousSignature: String?,
    )

    private val mapper = ObjectMapper()
    private val recorded = ConcurrentHashMap<String, Prefix>()

    /** The body of the 400 for [request], as Requesty gives it, or null when its thinking is accepted. */
    fun refusal(request: String): String? {
        val refused =
            prefixes(mapper.readTree(request)).firstOrNull { (_, signature, sent) ->
                val produced = recorded[signature]
                produced?.content != sent.content || (sent.previousSignature ?: produced.previousSignature) != produced.previousSignature
            }
        return refused?.let { (path) -> """{"error":{"origin":"provider","message":${mapper.writeValueAsString(path + REFUSAL)}}}""" }
    }

    /** Remembers what the thinking of [sse], the answer to [request], was produced after. */
    fun answered(
        request: String,
        sse: String,
    ) {
        val exchange = mapper.readTree(request) as ObjectNode
        exchange.withArray("messages").addObject().put("role", "assistant").set("content", mapper.valueToTree(blocks(sse)))
        prefixes(exchange).forEach { (_, signature, prefix) -> recorded.putIfAbsent(signature, prefix) }
    }

    private fun prefixes(request: JsonNode): List<Triple<String, String, Prefix>> {
        val before = listOf(request.path("system"), request.path("tools")).map(::plain).toMutableList()
        var previous: String? = null
        return request.path("messages").values().flatMapIndexed { index, message ->
            val content = message.path("content")
            val blocks = if (content.isString) listOf(mapper.createObjectNode().put("type", "text").put("text", content.asString())) else content.toList()
            before.add(message.path("role"))
            blocks.mapIndexedNotNull { position, block ->
                if (block.path("type").asString() != "thinking") {
                    before.add(plain(block))
                    null
                } else {
                    val signature = block.path("signature").asString()
                    Triple("messages.$index.content.$position", signature, Prefix(before.toList(), previous)).also { previous = signature }
                }
            }
        }
    }

    private fun plain(node: JsonNode): JsonNode = mapper.readTree(node.toString().replace(CACHE_MARKER, ""))

    /** The content blocks that the stream [sse] builds up. */
    private fun blocks(sse: String): List<JsonNode> {
        val blocks = sortedMapOf<Int, ObjectNode>()
        val inputs = mutableMapOf<Int, String>()
        sse.lineSequence().filter { it.startsWith("data:") }.map { mapper.readTree(it.removePrefix("data:")) }.forEach { event ->
            val index = event.path("index").asInt(-1)
            val delta = event.path("delta")
            when (event.path("type").asString()) {
                "content_block_start" -> blocks[index] = event.path("content_block") as ObjectNode
                "content_block_delta" ->
                    when (delta.path("type").asString()) {
                        "text_delta" -> blocks.getValue(index).put("text", blocks.getValue(index).path("text").asString() + delta.path("text").asString())
                        "signature_delta" -> blocks.getValue(index).put("signature", delta.path("signature").asString())
                        "input_json_delta" -> inputs.merge(index, delta.path("partial_json").asString(), String::plus)
                    }
            }
        }
        inputs.forEach { (index, input) -> blocks.getValue(index).set("input", mapper.readTree(input)) }
        return blocks.values.toList()
    }

    private companion object {
        val CACHE_MARKER = Regex(""""cache_control":\{[^}]*},?|,"cache_control":\{[^}]*}""")

        /** Received from Requesty on 2026-12-14. */
        const val REFUSAL =
            ": Invalid `signature` in `thinking` block. The block is bound to a different conversation. Remove the block, or set " +
                "`thinking.block_binding.prefix_mismatch_behavior` to \"drop_block\"."
    }
}
