package io.whozoss.agentos.chat

import mu.KLogging
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode

/**
 * Request metadata for the Requesty dashboard, which groups requests by `extra` fields and by metadata but not by tag.
 * Requesty reads its options from the top-level `requesty` object of the chat completions body; a request gets, there:
 * - `trace_id` and `extra.case_id`: the id of the case (conversation) of the request, on every request of the case,
 *   the first of a run included;
 * - `extra.tool`: the tool(s) just called, on a request that follows a tool execution.
 *
 * The case id is a constant of one chat model, so it is given to [step]. The tool comes from the body itself, so
 * nothing has to be carried from the tool loop: a request follows a tool execution when its trailing messages are
 * `role: "tool"` and the `assistant` message just before them has `tool_calls`. `extra.tool` is then the distinct
 * `function.name` of those calls, sorted alphabetically and joined by a comma (`readFile,searchFiles`), so the same
 * combination of tools always falls in the same dashboard group, whatever the order of the calls. Any other request
 * gets no `extra.tool`. With no case id (null or blank) no case metadata is added.
 *
 * It merges, never overwrites: the other `requesty` and `extra` fields are kept, and a `trace_id`, `extra.case_id` or
 * `extra.tool` already there wins. A `requesty` or `extra` that is not an object (null counts as absent) leaves the body
 * unchanged. It is a [RequestyBodyStep] independent from the prompt cache: it applies to any model reached through
 * Requesty. It produces no `tags`, and does not touch the ones a caller put in the body.
 */
internal object RequestyMetadata : KLogging() {
    private const val REQUESTY = "requesty"
    private const val EXTRA = "extra"
    private const val TRACE_ID = "trace_id"
    private const val CASE_ID = "case_id"
    private const val TOOL = "tool"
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
        val effectiveCaseId = caseId?.takeIf { it.isNotBlank() }
        val traceId = effectiveCaseId.takeIf { existingRequesty?.get(TRACE_ID).isAbsent() }
        val extraValues =
            listOfNotNull(
                effectiveCaseId?.takeIf { existingExtra?.get(CASE_ID).isAbsent() }?.let { CASE_ID to it },
                toolsOfLastRound(body.get("messages"))?.takeIf { existingExtra?.get(TOOL).isAbsent() }?.let { TOOL to it },
            )
        return when {
            !canMerge -> {
                logger.debug { "Requesty metadata: unexpected requesty field, sent unchanged" }
                false
            }

            traceId == null && extraValues.isEmpty() -> {
                false
            }

            else -> {
                val target = existingRequesty ?: body.putObject(REQUESTY)
                traceId?.let { target.put(TRACE_ID, it) }
                extraValues.takeIf { it.isNotEmpty() }?.let { values ->
                    val extraTarget = existingExtra ?: target.putObject(EXTRA)
                    values.forEach { (name, value) -> extraTarget.put(name, value) }
                }
                true
            }
        }
    }

    /** Sorted, comma-joined distinct names of the tool calls the trailing `tool` messages answer; null when none. */
    private fun toolsOfLastRound(messages: JsonNode?): String? {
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
                    ?.sorted()
                    ?.takeIf { it.isNotEmpty() }
                    ?.joinToString(separator = TOOL_SEPARATOR)
            }

            else -> {
                null
            }
        }
    }

    /** True for a missing field and for a JSON null, both of which count as absent. */
    private fun JsonNode?.isAbsent(): Boolean = this == null || isNull

    private fun JsonNode?.isAbsentOrObject(): Boolean = isAbsent() || this?.isObject == true

    private fun JsonNode.role(): String? = get("role")?.takeIf { it.isString }?.asString()
}
