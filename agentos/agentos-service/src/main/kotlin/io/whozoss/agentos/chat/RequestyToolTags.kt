package io.whozoss.agentos.chat

import mu.KLogging
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Names, in the Requesty dashboard, the tools that were just called: a chat completions request that follows a tool
 * execution gets one tag `tool:<name>` per distinct tool of that round in the `tags` of its top-level `requesty`
 * object (Requesty's request metadata, an array of strings used to group requests).
 *
 * The name comes from the body itself, so nothing has to be carried from the tool loop: a request is a tool-result
 * round when its trailing messages are `role: "tool"` and the `assistant` message just before them has `tool_calls`;
 * the tags are the `function.name` of those calls, deduplicated, in the order of the calls. Any other request, the
 * first of a run included, is left as it is.
 *
 * It merges, never overwrites: the other `requesty` fields and the tags already there are kept, and a tag already
 * present is not added again. A `requesty` that is not an object, or a `tags` that is not an array, leaves the body
 * unchanged. It is a [RequestyBodyStep] independent from the prompt cache: it applies to any model reached through
 * Requesty.
 */
internal object RequestyToolTags : RequestyBodyStep, KLogging() {
    private const val TAG_PREFIX = "tool:"
    private const val TOOL_ROLE = "tool"
    private const val ASSISTANT_ROLE = "assistant"

    override fun apply(body: ObjectNode): Boolean = addToolTags(body)

    /**
     * Adds the tool tags of the round the request follows to `requesty.tags` of [body], in place.
     *
     * Returns true when a tag was added; false, with the body untouched, when there is nothing to add or when
     * `requesty` or `requesty.tags` has an unexpected type.
     */
    fun addToolTags(body: ObjectNode): Boolean {
        val requesty = body.get("requesty")
        val existingTags = requesty?.get("tags")
        val tagsCanBeMerged =
            (requesty == null || requesty.isNull || requesty.isObject) &&
                (existingTags == null || existingTags.isNull || existingTags.isArray)
        val newTags =
            when {
                tagsCanBeMerged -> toolNamesOfLastRound(body.get("messages")).map { TAG_PREFIX + it } - existingTagNames(existingTags)
                else -> emptyList()
            }
        return newTags.isNotEmpty().also { hasTags ->
            when {
                hasTags -> appendTags(body = body, tags = newTags)
                !tagsCanBeMerged -> logger.debug { "Requesty tool tags: unexpected requesty field, sent unchanged" }
            }
        }
    }

    private fun existingTagNames(existingTags: JsonNode?): Set<String> =
        (existingTags as? ArrayNode)
            ?.values()
            ?.filter { it.isString }
            ?.map { it.asString() }
            ?.toSet()
            .orEmpty()

    /** Distinct names of the tool calls the trailing `tool` messages answer; empty when the request is not such a round. */
    private fun toolNamesOfLastRound(messages: JsonNode?): List<String> {
        val all = (messages as? ArrayNode)?.values()?.toList().orEmpty()
        val trailingToolMessages = all.asReversed().takeWhile { it.role() == TOOL_ROLE }.size
        val callingMessage = all.getOrNull(all.size - trailingToolMessages - 1)
        return when {
            trailingToolMessages > 0 && callingMessage?.role() == ASSISTANT_ROLE -> {
                callingMessage
                    .get("tool_calls")
                    ?.values()
                    ?.mapNotNull { call ->
                        call
                            .get("function")
                            ?.get("name")
                            ?.takeIf { it.isString }
                            ?.asString()
                    }?.filter { it.isNotBlank() }
                    ?.distinct()
                    .orEmpty()
            }

            else -> {
                emptyList()
            }
        }
    }

    private fun appendTags(
        body: ObjectNode,
        tags: List<String>,
    ) {
        val requesty = body.get("requesty") as? ObjectNode ?: body.putObject("requesty")
        val tagsNode = requesty.get("tags") as? ArrayNode ?: requesty.putArray("tags")
        tags.forEach { tagsNode.add(it) }
    }

    private fun JsonNode.role(): String? = get("role")?.takeIf { it.isString }?.asString()
}
