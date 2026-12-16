package io.whozoss.agentos.chat

import mu.KLogging
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Request metadata for the Requesty dashboard, which groups requests by `extra` fields and by metadata, and filters
 * them by tag. Requesty reads its options from the top-level `requesty` object of the body, on chat completions, the
 * Responses API and the Messages API; a request gets, there:
 * - `trace_id` and `extra.case_id`: the id of the case (conversation) of the request, on every request of the case,
 *   the first of a run included;
 * - `extra.TOOL` (upper case, the key the dashboard already groups by) and `tags`: the tool(s) just called, on a
 *   request that follows a tool execution.
 *
 * The case id is a constant of one chat model, so it is given to [step]. The tools come from the body itself, so
 * nothing has to be carried from the tool loop: a request follows a tool execution when its trailing messages are
 * `role: "tool"` and the `assistant` message just before them has `tool_calls`. `extra.TOOL` is then the distinct
 * `function.name` of those calls, sorted alphabetically and joined by a comma (`readFile,searchFiles`), so the same
 * combination of tools always falls in the same dashboard group, whatever the order of the calls. `tags` gets one
 * `tool:<name>` per distinct name, in the order of the calls. Any other request gets neither. With no case id (null or
 * blank) no case metadata is added.
 *
 * It merges, never overwrites: the other `requesty` and `extra` fields are kept, a `trace_id`, `extra.case_id` or
 * `extra.TOOL` already there wins (a lowercase `extra.tool` is another key and is not looked at), the tags already
 * there are kept and a tag already present is not added again; `tags` is created only when there is a tag to add. A
 * `requesty` or `extra` that is not an object (null counts as absent) leaves the body unchanged. A `tags` that is not
 * an array (null counts as absent) only skips the tags: the other metadata is still added. It is a [RequestyBodyStep]
 * independent from the prompt cache: it applies to any model reached through Requesty.
 */
internal object RequestyMetadata : KLogging() {
    private const val REQUESTY = "requesty"
    private const val EXTRA = "extra"
    private const val TAGS = "tags"
    private const val TRACE_ID = "trace_id"
    private const val CASE_ID = "case_id"
    private const val TOOL_EXTRA_KEY = "TOOL"
    private const val TOOL_TAG_PREFIX = "tool:"
    private const val TOOL_ROLE = "tool"
    private const val ASSISTANT_ROLE = "assistant"
    private const val TOOL_SEPARATOR = ","

    /** The [RequestyBodyStep] adding the metadata of the case [caseId] and of the tool round with [addMetadata]. */
    fun step(caseId: String?): RequestyBodyStep = RequestyBodyStep { body -> addMetadata(body = body, caseId = caseId) }

    /**
     * Adds the case and tool metadata to `requesty` of [body], in place, creating what is missing.
     *
     * Returns true when something was added; false, with the body untouched, when there is nothing to add or when
     * `requesty` or `requesty.extra` has an unexpected type.
     */
    fun addMetadata(
        body: ObjectNode,
        caseId: String?,
    ): Boolean {
        val requesty = body.get(REQUESTY)
        val extra = (requesty as? ObjectNode)?.get(EXTRA)
        val canMerge = requesty.isAbsentOrObject() && extra.isAbsentOrObject()
        val existingRequesty = requesty as? ObjectNode
        val existingExtra = extra as? ObjectNode
        val existingTags = existingRequesty?.get(TAGS)
        val effectiveCaseId = caseId?.takeIf { it.isNotBlank() }
        val toolNames = toolNamesOfLastRound(body)
        val traceId = effectiveCaseId.takeIf { existingRequesty?.get(TRACE_ID).isAbsent() }
        val extraValues =
            listOfNotNull(
                effectiveCaseId?.takeIf { existingExtra?.get(CASE_ID).isAbsent() }?.let { CASE_ID to it },
                toolNames
                    .takeIf { it.isNotEmpty() && existingExtra?.get(TOOL_EXTRA_KEY).isAbsent() }
                    ?.let { TOOL_EXTRA_KEY to it.sorted().joinToString(separator = TOOL_SEPARATOR) },
            )
        val newTags =
            when {
                existingTags.isAbsent() || existingTags is ArrayNode -> {
                    toolNames.map { TOOL_TAG_PREFIX + it } -
                        existingTagNames(existingTags)
                }

                else -> {
                    emptyList()
                }
            }
        return when {
            !canMerge -> {
                logger.debug { "Requesty metadata: unexpected requesty field, sent unchanged" }
                false
            }

            traceId == null && extraValues.isEmpty() && newTags.isEmpty() -> {
                false
            }

            else -> {
                val target = existingRequesty ?: body.putObject(REQUESTY)
                traceId?.let { target.put(TRACE_ID, it) }
                extraValues.takeIf { it.isNotEmpty() }?.let { values ->
                    val extraTarget = existingExtra ?: target.putObject(EXTRA)
                    values.forEach { (name, value) -> extraTarget.put(name, value) }
                }
                newTags.takeIf { it.isNotEmpty() }?.let { tags ->
                    val tagsTarget = existingTags as? ArrayNode ?: target.putArray(TAGS)
                    tags.forEach { tagsTarget.add(it) }
                }
                true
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

    /**
     * Distinct names of the tool calls the last items of the request answer, in call order; empty when none. A Responses
     * request has its calls and results as `function_call` and `function_call_output` items of `input`, matched by
     * `call_id`; a Messages one as `tool_use` blocks of the assistant answered by the `tool_result` blocks of the last
     * message, matched by id; a chat completions one as an assistant message with `tool_calls` and trailing `tool`
     * messages.
     */
    private fun toolNamesOfLastRound(body: ObjectNode): List<String> {
        val input = body.get("input")
        if (input is ArrayNode) {
            val items = input.values().toList()
            val answered = items.asReversed().takeWhile { it.type() == "function_call_output" }.map { it.get("call_id") }
            return items
                .filter { it.type() == "function_call" && it.get("call_id") in answered }
                .mapNotNull { it.get("name")?.takeIf { name -> name.isString }?.asString() }
                .filter { it.isNotBlank() }
                .distinct()
        }
        val all = (body.get("messages") as? ArrayNode)?.values()?.toList().orEmpty()
        val answered = all.lastOrNull()?.get("content")?.values()?.filter { it.type() == "tool_result" }?.map { it.get("tool_use_id") }
        if (!answered.isNullOrEmpty()) {
            return all
                .flatMap { it.get("content")?.values().orEmpty() }
                .filter { it.type() == "tool_use" && it.get("id") in answered }
                .mapNotNull { it.get("name")?.takeIf { name -> name.isString }?.asString() }
                .filter { it.isNotBlank() }
                .distinct()
        }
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

    /** True for a missing field and for a JSON null, both of which count as absent. */
    private fun JsonNode?.isAbsent(): Boolean = this == null || isNull

    private fun JsonNode?.isAbsentOrObject(): Boolean = isAbsent() || this?.isObject == true

    private fun JsonNode.role(): String? = get("role")?.takeIf { it.isString }?.asString()

    private fun JsonNode.type(): String? = get("type")?.takeIf { it.isString }?.asString()
}
