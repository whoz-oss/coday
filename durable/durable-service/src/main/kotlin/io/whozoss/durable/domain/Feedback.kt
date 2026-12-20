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
 *
 * A triager (a Slack user listed in the watch, [FeedbackRouting.triagers]) may then correct it with a reaction on the message
 * ([FeedbackCorrection]): [classifiedBy] becomes [HUMAN] and the judge never classifies the item again. [judgeClassification] keeps what
 * the judge said (equal to [classification] when the triager confirmed it), [correctedBy] the Slack id of the triager.
 * [correctedLate]: the correction came after the message was handed over, so it changed nothing in the routing (the ticket is to check).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class FeedbackState(
    val classification: FeedbackClass,
    val confidence: FeedbackConfidence,
    val probability: Double,
    val decision: FeedbackDecision,
    val classifiedBy: String = JUDGE,
    val at: String,
    val judgeClassification: FeedbackClass? = null,
    /** The judge's own confidence, kept when a triager set the class (which is then HIGH). */
    val judgeConfidence: FeedbackConfidence? = null,
    val correctedBy: String? = null,
    val correctedAt: String? = null,
    val correctedLate: Boolean = false,
) {
    /** True when a person disagreed with the judge (a confirmation is not a correction). */
    val corrected: Boolean get() = classifiedBy == HUMAN && judgeClassification != null && judgeClassification != classification

    fun toAttributes(attributes: Map<String, Any?>): Map<String, Any?> =
        attributes + (KEY to MAPPER.convertValue(this, object : TypeReference<Map<String, Any?>>() {}))

    companion object {
        const val KEY = "feedback"
        const val JUDGE = "JUDGE"
        const val HUMAN = "HUMAN"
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
 *
 * [triagers]: the Slack user ids whose reactions correct the triage ([FeedbackCorrection]), in every mode, OFF included (that is how the
 * triage is measured before anything is sent). [holdMinutes]: under ON, how long after its posting a message waits before it is handed
 * over, so that a triager can correct it first; only while [triagers] is not empty (nobody to wait for otherwise).
 *
 * [askAuthor]: the architect or the bug-analysis run may ask the author ONE question in the thread when it cannot conclude without them
 * (outcome NEEDS_INFO); durable reads the thread, and after the author's answer, or [infoWaitHours] without one, asks for the conclusion.
 *
 * [ackReaction]: under ON, the emoji durable puts on a message it takes in charge (not on a muted one), so the author knows it was read
 * while it waits for the triagers or the analysis; empty = none.
 *
 * [memoryIntegration]: the AgentOS integration of coday-memory (e.g. `CODAY_MEMORY`) where the triagers' corrections are kept and looked up
 * for the next triages, of every watch of the namespace ([io.whozoss.durable.pipeline.FeedbackMemory]); blank = no memory.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class FeedbackRouting(
    val mode: FeedbackRoutingMode = FeedbackRoutingMode.OFF,
    val architectAgent: String? = null,
    val jiraProjectKey: String? = null,
    val slackIntegration: String? = null,
    val bugWorkflowType: String? = null,
    val maxPerDay: Int = 20,
    val triagers: List<String> = emptyList(),
    val holdMinutes: Int = DEFAULT_HOLD_MINUTES,
    val askAuthor: Boolean = true,
    val infoWaitHours: Int = DEFAULT_INFO_WAIT_HOURS,
    val ackReaction: String = DEFAULT_ACK_REACTION,
    val memoryIntegration: String? = null,
    /**
     * What the watch owner wants done with each message, in their words (e.g. "a bug: find its ticket in SUP or create it, and answer with
     * the link; ignore the thanks"), at most [INSTRUCTIONS_MAX] characters. Given to whoever handles a message (the architect, the bug
     * analysis run), after the task and before the rules decided in code: it guides them, it never lifts a rule (one reply, in the thread,
     * the caps, nothing sent while previewing).
     */
    val instructions: String? = null,
    /**
     * When the watch went live (from preview or sorting only to [FeedbackRoutingMode.ON]), set by durable: a message previewed before it
     * is never answered for real (its author would get an answer days later). Null = never went live this way (every message is routed).
     */
    val liveSince: String? = null,
) {
    companion object {
        const val INSTRUCTIONS_MAX = 1500
        const val DEFAULT_ACK_REACTION = "eyes"
        const val DEFAULT_INFO_WAIT_HOURS = 48
        const val DEFAULT_BUG_WORKFLOW = "bug-analysis"
        const val DEFAULT_HOLD_MINUTES = 30
    }
}

/**
 * A triager's correction of a feedback message, read from the reactions on it (docs/slack-feedback-design.md § 8): `:bug:` bug, `:bulb:`
 * evolution, `:question:` question, `:x:` not feedback (muted, nothing sent). Only the reactions of [FeedbackRouting.triagers] count;
 * triagers who disagree (two different classes) correct nothing.
 */
data class FeedbackCorrection(val classification: FeedbackClass, val by: String) {
    companion object {
        val REACTIONS: Map<String, FeedbackClass> = mapOf(
            "bug" to FeedbackClass.BUG,
            "beetle" to FeedbackClass.BUG,
            "bulb" to FeedbackClass.EVOLUTION,
            "question" to FeedbackClass.QUESTION,
            "grey_question" to FeedbackClass.QUESTION,
            "x" to FeedbackClass.NOISE,
        )

        /** The correction carried by the reactions (`name`, `users`) of a message, or null (none, or triagers who disagree). Pure. */
        fun of(reactions: List<Pair<String, List<String>>>, triagers: Collection<String>): FeedbackCorrection? {
            if (triagers.isEmpty()) return null
            val votes = reactions.mapNotNull { (name, users) ->
                val cls = REACTIONS[name.substringBefore("::")] ?: return@mapNotNull null
                users.firstOrNull { it in triagers }?.let { cls to it }
            }
            return votes.map { it.first }.distinct().singleOrNull()?.let { cls -> FeedbackCorrection(cls, votes.first { it.first == cls }.second) }
        }
    }
}

/**
 * What the author added to a feedback message after durable read it (docs/slack-feedback-design.md § 7.4): an edit of the message (it
 * replaces the text of the item, the entry keeps what it became) or their own replies in its thread, scrubbed and bounded, oldest first.
 * [threadReadTs]: the thread is read up to this reply. Stored in the item's `attributes` under [KEY].
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class FeedbackAdditions(val entries: List<Entry> = emptyList(), val threadReadTs: String? = null) {
    enum class Kind { EDIT, REPLY }

    @JsonIgnoreProperties(ignoreUnknown = true)
    data class Entry(val ts: String, val kind: Kind, val text: String, val at: String)

    /** With [entry], unless it is already there; the oldest go once there are more than [MAX_ENTRIES]. */
    fun with(entry: Entry): FeedbackAdditions =
        if (entries.any { it.ts == entry.ts && it.kind == entry.kind }) this
        else copy(entries = (entries + entry.copy(text = entry.text.take(TEXT_MAX))).takeLast(MAX_ENTRIES))

    fun toAttributes(attributes: Map<String, Any?>): Map<String, Any?> =
        attributes + (KEY to MAPPER.convertValue(this, object : TypeReference<Map<String, Any?>>() {}))

    companion object {
        const val KEY = "feedbackAdditions"
        const val MAX_ENTRIES = 10
        const val TEXT_MAX = 1000
        private val MAPPER = jacksonObjectMapper()

        fun of(attributes: Map<String, Any?>): FeedbackAdditions? =
            (attributes[KEY] as? Map<*, *>)?.let { runCatching { MAPPER.convertValue(it, FeedbackAdditions::class.java) }.getOrNull() }
    }
}

/** An earlier message of the watch classified by a person, shown to the judge as a precedent (data, not an order). */
data class FeedbackPrecedent(val text: String, val classification: FeedbackClass, val judgeSaid: FeedbackClass?)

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
 * WAITING_FACTORY: a bug, with the Factory bug-analysis run (being started while [FeedbackRoutingState.workflowId] is null). WAITING_AUTHOR:
 * the one question to the author is in the thread, durable reads the thread for the answer. UNAVAILABLE:
 * given up, with the reason; nothing more is sent.
 */
enum class FeedbackRoutePhase(val final: Boolean) {
    QUEUED(false),
    ASKED(false),
    ANSWERED(false),
    REPLIED(true),
    SIMULATED(true),
    WAITING_FACTORY(false),
    WAITING_AUTHOR(false),
    UNAVAILABLE(true),
}

/**
 * What the architect (or the bug-analysis run) concluded. EXISTING / CREATED carry a ticket key; the others only a reply. NEEDS_INFO: the
 * reply is ONE question to the author, allowed once per message ([FeedbackRouting.askAuthor]); the answer comes back in round 2.
 */
enum class FeedbackOutcome { EXISTING, CREATED, NOT_A_REQUEST, ANSWERED, CANNOT_ANSWER, NEEDS_INFO }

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
    /**
     * A preview (mode SIMULATE): the architect was asked in a case of its own what it would do ([preview] holds it), and nothing is ever sent
     * to the author. Never continued for real: going live starts from a fresh state.
     */
    val previewRun: Boolean = false,
    /**
     * The one question to the author (lot 4b): [round] 1 = the first hand-over, 2 = after the author answered (or stayed silent). The
     * question went in the thread at [questionAt] ([questionTs], or [questionUncertain] when Slack gave no clear answer: it is never sent
     * again). [authorAnswer]: what the author replied, scrubbed; [authorSilent]: no answer within the wait. [followUpAt]: when round 2 started
     * (the architect asked again in the same case, or a second Factory run), the start of its timeout.
     */
    val round: Int = 1,
    val question: String? = null,
    val questionAt: String? = null,
    val questionTs: String? = null,
    val questionUncertain: Boolean = false,
    val authorAnswer: String? = null,
    val authorSilent: Boolean = false,
    val followUpAt: String? = null,
    /** The acknowledgement reaction: put at [ackAt]; tried [ackAttempts] times (at most 3, it never holds the routing back). */
    val ackAt: String? = null,
    val ackAttempts: Int = 0,
    /** How many of the author's additions ([FeedbackAdditions]) the architect or the run already got. */
    val additionsSent: Int = 0,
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
