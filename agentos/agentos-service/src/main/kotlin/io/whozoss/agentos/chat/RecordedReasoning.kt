package io.whozoss.agentos.chat

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import mu.KLogging

/**
 * The reasoning a model returned before its tool calls, as an opaque string shared by the APIs [HttpChatModel] speaks.
 *
 * The provider does not keep it, so it must be sent back with the tool results for the model to go on from it. It
 * travels in the metadata of the [org.springframework.ai.chat.messages.AssistantMessage] under [METADATA_KEY], and
 * [io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent.roundReasoning] keeps it for the next turns: a prompt that held it
 * once must hold it every time, or the provider no longer finds the prefix it cached.
 *
 * It is encrypted or signed for one model family: [unpack] answers nothing for another model. Nor does an API get
 * the items of another: each asks for the item types it knows, so a value recorded by one never reaches the other.
 */
internal object RecordedReasoning : KLogging() {
    const val METADATA_KEY = "agentos.reasoning"
    private val mapper = jacksonObjectMapper()

    /** [items], as returned by [model], in the envelope `{"model":…,"items":[…]}`. */
    fun pack(
        model: String,
        items: List<JsonNode>,
    ): String {
        val root = mapper.createObjectNode().put("model", model)
        root.putArray("items").addAll(items)
        return mapper.writeValueAsString(root)
    }

    /** The items of [packed] whose type is in [types], when it was recorded for [model]; nothing otherwise. */
    fun unpack(
        model: String,
        packed: String?,
        types: Set<String>,
    ): List<JsonNode> {
        if (packed.isNullOrBlank()) return emptyList()
        val root =
            runCatching { mapper.readTree(packed) }.getOrElse {
                logger.debug { "Recorded reasoning is not readable JSON, left out" }
                return emptyList()
            }
        return if (root.path("model").asText() == model) root.path("items").filter { it.path("type").asText() in types } else emptyList()
    }
}
