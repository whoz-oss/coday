package io.whozoss.durable.pipeline

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.durable.domain.FeedbackOutcome
import io.whozoss.durable.domain.FeedbackTask

/**
 * The architect's answer about a feedback message, read and CHECKED by code before anything reaches the author. The architect read a
 * message written by anybody: nothing it says is used as is.
 *
 * - one JSON object; its `outcome` must be one the task allows (an evolution: EXISTING, CREATED or NOT_A_REQUEST; a question: ANSWERED,
 *   CANNOT_ANSWER or NOT_A_REQUEST), anything else is [Parsed.Invalid];
 * - EXISTING / CREATED need a Jira key (`ABC-123`); the reply must then name it, or the key is appended;
 * - the reply is scrubbed of secrets, stripped of Slack broadcast mentions (`<!channel>`, `@here`...) and of user / group mentions, of code
 *   fences, and bounded; an empty reply is [Parsed.Invalid] (the author never gets an empty message).
 */
object FeedbackAnswers {
    sealed interface Parsed {
        data class Ok(val outcome: FeedbackOutcome, val ticket: String?, val reply: String) : Parsed

        data class Invalid(val reason: String) : Parsed
    }

    private val mapper = ObjectMapper()
    private val TICKET = Regex("^[A-Z][A-Z0-9_]{1,19}-\\d{1,7}$")
    private val ALLOWED = mapOf(
        FeedbackTask.EVOLUTION to setOf(FeedbackOutcome.EXISTING, FeedbackOutcome.CREATED, FeedbackOutcome.NOT_A_REQUEST),
        FeedbackTask.QUESTION to setOf(FeedbackOutcome.ANSWERED, FeedbackOutcome.CANNOT_ANSWER, FeedbackOutcome.NOT_A_REQUEST),
        FeedbackTask.BUG to setOf(FeedbackOutcome.EXISTING, FeedbackOutcome.CREATED, FeedbackOutcome.NOT_A_REQUEST),
    )
    private val MENTIONS = Regex("<[!@#][^>]*>|@(?:channel|here|everyone)\\b", RegexOption.IGNORE_CASE)
    const val REPLY_MAX = 1500

    /** [allowQuestion]: NEEDS_INFO (one question to the author, in `reply`) is allowed: only in round 1, when the watch asks authors. */
    fun parse(text: String, task: FeedbackTask, allowQuestion: Boolean = false, preview: Boolean = false): Parsed {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return Parsed.Invalid("the answer holds no JSON object")
        val node: JsonNode = try {
            mapper.readTree(text.substring(start, end + 1))
        } catch (e: Exception) {
            return Parsed.Invalid("the answer is not valid JSON")
        }
        if (!node.isObject) return Parsed.Invalid("the answer is not a JSON object")
        val declared = node.path("outcome").asText("").trim().uppercase().replace('-', '_').replace(' ', '_')
        val allowed = ALLOWED.getValue(task) + if (allowQuestion) setOf(FeedbackOutcome.NEEDS_INFO) else emptySet()
        val outcome = FeedbackOutcome.entries.firstOrNull { it.name == declared }?.takeIf { it in allowed }
            ?: return Parsed.Invalid("outcome '${declared.take(40)}' is not one of ${allowed.joinToString()}")
        val ticket = node.path("ticket").textValue()?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        // A preview creates nothing: CREATED comes without a key there (what it would create is in the reply).
        val needsTicket = (outcome == FeedbackOutcome.EXISTING || outcome == FeedbackOutcome.CREATED) && !(preview && outcome == FeedbackOutcome.CREATED && ticket == null)
        if (needsTicket && (ticket == null || !TICKET.matches(ticket))) return Parsed.Invalid("outcome $outcome without a valid Jira key")
        var reply = clean(node.path("reply").asText(""))
        if (reply.isEmpty()) return Parsed.Invalid("the answer has no reply for the author")
        if (needsTicket && ticket!! !in reply) reply = "$reply ($ticket)".take(REPLY_MAX)
        return Parsed.Ok(outcome, if (needsTicket) ticket else null, reply)
    }

    /** Scrubbed, no mention that pings people, no fence, bounded. Line breaks are kept (a reply may hold steps). */
    fun clean(text: String): String =
        Scrubber.scrub(text).replace(MENTIONS, "").replace("```", "").lines().joinToString("\n") { it.trimEnd() }.trim().take(REPLY_MAX)
}
