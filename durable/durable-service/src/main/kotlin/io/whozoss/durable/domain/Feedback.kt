package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/** What a message of a Slack feedback channel is (docs/slack-feedback-design.md § 5). */
enum class FeedbackClass { BUG, EVOLUTION, QUESTION, NOISE }

/** How sure the judge is, by the thresholds of the `feedback` command's policy: the code decides the level, not the judge. */
enum class FeedbackConfidence { HIGH, MEDIUM, LOW }

/**
 * What durable would do with a feedback message, decided by the rules from the judge's class and confidence (§ 5). Lot 2 only
 * shows it: nothing is written in Slack or Jira yet, except [MUTE], which only mutes the item in durable.
 */
enum class FeedbackDecision(val label: String) {
    MUTE("muted, no answer"),
    ANSWER("answer in the thread, no ticket"),
    TICKET("ticket"),
    TICKET_DOUBTFUL("ticket labelled durable-triage-doubtful, triagers mentioned"),
    ;

    companion object {
        /** The table of § 5: the judge classifies, this decides. Pure. */
        fun of(classification: FeedbackClass, confidence: FeedbackConfidence): FeedbackDecision = when (classification) {
            FeedbackClass.NOISE -> if (confidence == FeedbackConfidence.HIGH) MUTE else ANSWER
            FeedbackClass.QUESTION -> ANSWER
            FeedbackClass.BUG, FeedbackClass.EVOLUTION -> if (confidence == FeedbackConfidence.LOW) TICKET_DOUBTFUL else TICKET
        }
    }
}

/** The judge's answer about one message: its class, the level of confidence and the probability it is based on. */
data class FeedbackAnswer(val classification: FeedbackClass, val confidence: FeedbackConfidence, val probability: Double)

/**
 * The triage of a feedback item, stored in its `attributes` under [KEY] (like `sequencing`). Written once, at the first answer
 * of the judge: a message read again keeps it. [at] is an ISO instant, kept as text so the state stays a plain map.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class FeedbackState(
    val classification: FeedbackClass,
    val confidence: FeedbackConfidence,
    val probability: Double,
    val decision: FeedbackDecision,
    val classifiedBy: String = JUDGE,
    val at: String,
) {
    fun toAttributes(attributes: Map<String, Any?>): Map<String, Any?> =
        attributes + (KEY to MAPPER.convertValue(this, object : TypeReference<Map<String, Any?>>() {}))

    companion object {
        const val KEY = "feedback"
        const val JUDGE = "JUDGE"
        private val MAPPER = jacksonObjectMapper()

        /** The triage stored on an item, or null when it has none yet (or it is unreadable: the item is then triaged again). */
        fun of(attributes: Map<String, Any?>): FeedbackState? =
            (attributes[KEY] as? Map<*, *>)?.let { runCatching { MAPPER.convertValue(it, FeedbackState::class.java) }.getOrNull() }
    }
}
