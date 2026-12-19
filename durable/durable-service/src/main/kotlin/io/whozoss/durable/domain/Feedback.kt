package io.whozoss.durable.domain

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/** What a message of a Slack feedback channel is (docs/slack-feedback-design.md § 5). */
enum class FeedbackClass { BUG, EVOLUTION, QUESTION, NOISE }

/** How sure the judge is, by the thresholds of the `feedback` command's policy: the code decides the level, not the judge. */
enum class FeedbackConfidence { HIGH, MEDIUM, LOW }

/**
 * What the rules decide for a feedback message from the judge's class and confidence (§ 5). Durable never creates the ticket itself: the
 * routing ([FeedbackRoutingMode]) hands an evolution or a question to the architect and a bug to the Factory analysis run, who find or
 * create it; [TICKET_DOUBTFUL] tells them the triage is doubtful. [MUTE] only mutes the item in durable.
 */
enum class FeedbackDecision(val label: String) {
    MUTE("muted, no answer"),
    ANSWER("answer the author, no ticket"),
    TICKET("find or create its ticket, answer the author with it"),
    TICKET_DOUBTFUL("find or create its ticket, the triage being checked first"),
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

/**
 * What a watch of a Slack feedback channel does with a triaged message (docs/slack-feedback-design.md § 7, lot 3a). [OFF]: nothing, the
 * triage is only shown. [SIMULATE]: the cockpit shows what would be sent (to whom, what), nothing is sent to anybody. [ON]: evolutions and
 * questions go to the architect, and its answer goes back to the author in the message's thread.
 */
enum class FeedbackRoutingMode { OFF, SIMULATE, ON }

/**
 * The routing settings of a feedback watch. [architectAgent]: the agent that handles evolutions (looks for an existing ticket, creates one
 * otherwise) and answers questions; blank = the default architect of the Admin page. [slackIntegration]: the AgentOS integration the replies
 * go out through; blank = the one of the Admin page. [jiraProjectKey]: where the architect looks for and creates the tickets; blank = the
 * project its own configuration uses. [bugWorkflowType]: the Factory workflow that analyses a bug (finds or creates its ticket, or concludes
 * it is not one); blank = [DEFAULT_BUG_WORKFLOW]. [maxPerDay]: messages handed over per day (UTC), the rest waits for the next day.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class FeedbackRouting(
    val mode: FeedbackRoutingMode = FeedbackRoutingMode.OFF,
    val architectAgent: String? = null,
    val jiraProjectKey: String? = null,
    val slackIntegration: String? = null,
    val bugWorkflowType: String? = null,
    val maxPerDay: Int = 20,
) {
    companion object {
        const val DEFAULT_BUG_WORKFLOW = "bug-analysis"
    }
}

/** Who handles a triaged message: the architect for an evolution or a question, the Factory bug-analysis run for a bug. */
enum class FeedbackTask {
    EVOLUTION,
    QUESTION,
    BUG,
    ;

    companion object {
        /** NOISE the judge is not sure of is answered like a question: the author gets an answer rather than silence. Null = nothing to do. */
        fun of(state: FeedbackState): FeedbackTask? = when {
            state.decision == FeedbackDecision.MUTE -> null
            state.classification == FeedbackClass.BUG -> BUG
            state.classification == FeedbackClass.EVOLUTION -> EVOLUTION
            else -> QUESTION
        }
    }
}

/**
 * Where the routing of a message stands. QUEUED: nothing sent. ASKED: the question is (or may be) in the architect's case. ANSWERED: its
 * checked answer is stored, the reply is not sent yet. REPLIED: the author got it in the thread. SIMULATED: shown only (mode SIMULATE).
 * WAITING_FACTORY: a bug, with the Factory bug-analysis run (being started while [FeedbackRoutingState.workflowId] is null). UNAVAILABLE:
 * given up, with the reason; nothing more is sent.
 */
enum class FeedbackRoutePhase(val final: Boolean) {
    QUEUED(false),
    ASKED(false),
    ANSWERED(false),
    REPLIED(true),
    SIMULATED(true),
    WAITING_FACTORY(false),
    UNAVAILABLE(true),
}

/** What the architect concluded. EXISTING / CREATED carry a ticket key; the others only a reply. */
enum class FeedbackOutcome { EXISTING, CREATED, NOT_A_REQUEST, ANSWERED, CANNOT_ANSWER }

/**
 * The routing of one feedback item, stored in its `attributes` under [KEY]. Written by code only; every text in it is scrubbed and bounded.
 * The reply is sent AT MOST once: [replyAttemptedAt] is saved before the call, and a call whose outcome is unknown is never repeated
 * ([replyUncertain], to check by hand in the thread).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class FeedbackRoutingState(
    val task: FeedbackTask,
    val phase: FeedbackRoutePhase = FeedbackRoutePhase.QUEUED,
    val caseId: String,
    val agent: String? = null,
    val startedAt: String? = null,
    val postedAt: String? = null,
    val postUncertainSince: String? = null,
    val postChecks: Int = 0,
    val startAttempts: Int = 0,
    val outcome: FeedbackOutcome? = null,
    val ticket: String? = null,
    val reply: String? = null,
    val replyAttemptedAt: String? = null,
    val replyAttempts: Int = 0,
    val replyTs: String? = null,
    val replyUncertain: Boolean = false,
    /** A bug: the Factory bug-analysis run, and the status Factory gave at the last look. */
    val workflowId: String? = null,
    val workflowStatus: String? = null,
    /** Mode SIMULATE: who would get what. */
    val preview: String? = null,
    val unavailableReason: String? = null,
    /** The team was told in the watch's Slack channel that this message could not be routed (once). */
    val teamTold: Boolean = false,
    val lastError: String? = null,
) {
    fun toAttributes(attributes: Map<String, Any?>): Map<String, Any?> =
        attributes + (KEY to MAPPER.convertValue(this, object : TypeReference<Map<String, Any?>>() {}))

    companion object {
        const val KEY = "feedbackRouting"
        private val MAPPER = jacksonObjectMapper()

        fun of(attributes: Map<String, Any?>): FeedbackRoutingState? =
            (attributes[KEY] as? Map<*, *>)?.let { runCatching { MAPPER.convertValue(it, FeedbackRoutingState::class.java) }.getOrNull() }
    }
}
