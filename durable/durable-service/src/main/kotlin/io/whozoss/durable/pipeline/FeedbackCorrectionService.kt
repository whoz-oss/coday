package io.whozoss.durable.pipeline

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.domain.FeedbackClass
import io.whozoss.durable.domain.FeedbackConfidence
import io.whozoss.durable.domain.FeedbackCorrection
import io.whozoss.durable.domain.FeedbackDecision
import io.whozoss.durable.domain.FeedbackRoutePhase
import io.whozoss.durable.domain.FeedbackRoutingState
import io.whozoss.durable.domain.FeedbackState
import io.whozoss.durable.domain.IncidentCategory
import io.whozoss.durable.domain.IncidentStatus
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.Watch
import io.whozoss.durable.domain.WatchSource
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.notify.Notifier
import io.whozoss.durable.slack.SlackReadException
import io.whozoss.durable.slack.SlackReader
import io.whozoss.durable.store.IncidentRepository
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import mu.KLogging

/**
 * The triagers' corrections of a Slack feedback watch (docs/slack-feedback-design.md § 8, lot 4a), read at the start of each sweep.
 *
 * The triagers ([io.whozoss.durable.domain.FeedbackRouting.triagers]) react on a message: `:bug:`, `:bulb:`, `:question:`, `:x:`
 * ([FeedbackCorrection]). Durable reads the reactions again on the messages of the last [WINDOW] (one `conversations.history` read of at
 * most [MAX_MESSAGES] messages per channel, the reactions come with them) and the class a triager gave wins over the judge's, for good:
 * - before the message is handed over, the correction decides the routing (a `:x:` mutes the item, a correction of a muted item brings it
 *   back; a simulation is shown again with the new class);
 * - after it, nothing already done is undone (durable writes no ticket): the item says the correction came late and the team is told once
 *   in the watch's channel, to check the ticket by hand.
 *
 * Each correction where the judge was wrong is then given to the judge, as a precedent, at the next triages of the watch. A failed read
 * corrects nothing and is only noted: the sweep goes on.
 */
@Service
class FeedbackCorrectionService(
    private val slack: SlackReader,
    private val incidents: IncidentRepository,
    private val notifier: Notifier,
    private val clock: Clock,
) {
    /** What this sweep corrected, for the RECONCILE note; null when the watch has no triager or no Slack source. */
    fun reconcile(watch: Watch): String? {
        val triagers = watch.actions.feedbackRouting.triagers.toSet()
        if (triagers.isEmpty()) return null
        val sources = watch.sources.filter { it.kind == SourceKind.SLACK_CHANNEL }
        if (sources.isEmpty()) return null
        val now = clock.instant()
        var corrected = 0
        val errors = mutableListOf<String>()
        for (source in sources) {
            try {
                corrected += reconcile(watch, source, triagers, now)
            } catch (e: SlackReadException) {
                logger.warn { "[Feedback] corrections of ${watch.id}: ${e.message}" }
                errors += e.message.orEmpty().take(160)
            }
        }
        return buildString {
            append("$corrected triage correction(s)")
            if (errors.isNotEmpty()) append(", not read: ${errors.joinToString("; ")}")
        }
    }

    private fun reconcile(watch: Watch, source: WatchSource, triagers: Set<String>, now: Instant): Int {
        val items = incidents.findByWatch(watch.id, CORRECTABLE)
            .filter { it.sourceKind == SourceKind.SLACK_CHANNEL && it.sourceId == source.id && it.firstSeen >= now.minus(WINDOW) }
            .filter { FeedbackState.of(it.attributes) != null && tsOf(it) != null }
        if (items.isEmpty()) return 0
        val oldest = items.minOf { BigDecimal(tsOf(it)!!) }.subtract(ONE_MICRO).toPlainString()
        val byTs = read(watch, source.query.trim(), oldest)
        return items.count { item -> byTs[tsOf(item)]?.let { apply(watch, item, it, triagers, now) } == true }
    }

    private fun read(watch: Watch, channel: String, oldest: String): Map<String, JsonNode> {
        val read = ArrayList<JsonNode>()
        var cursor: String? = null
        do {
            val page = slack.history(watch.namespaceId, watch.owner, channel, oldest, PAGE, cursor)
            read += page.messages
            cursor = page.nextCursor.takeIf { page.hasMore }
        } while (cursor != null && read.size < MAX_MESSAGES)
        return read.associateBy { it.path("ts").asText() }
    }

    /** Applies the correction a message carries, if any and new. True when the item changed class. */
    private fun apply(watch: Watch, item: WorkItem, message: JsonNode, triagers: Set<String>, now: Instant): Boolean {
        val reactions = message.path("reactions").map { r -> r.path("name").asText() to r.path("users").map { it.asText() } }
        val correction = FeedbackCorrection.of(reactions, triagers) ?: return false
        val state = FeedbackState.of(item.attributes) ?: return false
        if (state.classifiedBy == FeedbackState.HUMAN && state.classification == correction.classification) return false
        val routing = FeedbackRoutingState.of(item.attributes)
        val late = handedOver(routing) || item.status !in BEFORE_HAND_OVER
        val next = state.copy(
            classification = correction.classification,
            confidence = FeedbackConfidence.HIGH,
            decision = FeedbackDecision.of(correction.classification, FeedbackConfidence.HIGH),
            classifiedBy = FeedbackState.HUMAN,
            judgeClassification = state.judgeClassification ?: state.classification,
            judgeConfidence = state.judgeConfidence ?: if (state.classifiedBy == FeedbackState.JUDGE) state.confidence else null,
            correctedBy = correction.by,
            correctedAt = now.toString(),
            correctedLate = late,
        )
        val note = "feedback: ${state.classification} corrected to ${correction.classification} by a triager" + if (late) ", after hand-over" else ""
        var saved = item.copy(attributes = next.toAttributes(item.attributes), updatedAt = now)
        if (!late) {
            // Not handed over yet: the correction decides. A simulation is shown again with the new class.
            saved = saved.copy(attributes = saved.attributes - FeedbackRoutingState.KEY)
            saved = when {
                correction.classification == FeedbackClass.NOISE ->
                    saved.copy(category = IncidentCategory.NOISE).withStatus(IncidentStatus.MUTED, now, note)
                item.status == IncidentStatus.MUTED ->
                    saved.copy(category = IncidentCategory.UNKNOWN).withStatus(IncidentStatus.DETECTED, now, note)
                else -> saved.withStatus(saved.status, now, note)
            }
        } else {
            saved = saved.withStatus(saved.status, now, note)
        }
        incidents.save(saved)
        if (late && next.corrected) tellLate(watch, item, state.classification, correction.classification)
        return state.classification != correction.classification
    }

    /** The team checks the ticket by hand: durable undoes nothing it handed over. */
    private fun tellLate(watch: Watch, item: WorkItem, was: FeedbackClass, now: FeedbackClass) {
        val url = item.attributes["url"] as? String
        val ticket = item.jiraKey?.let { " Its ticket: $it." }.orEmpty()
        notifier.send(
            watch.actions.slackChannel,
            ":pencil2: Feedback \"${item.title?.take(80)}\"${url?.let { " ($it)" }.orEmpty()} was handed over as $was, a triager says $now.$ticket " +
                "Nothing was changed: check the ticket and the answer by hand.",
            watch.namespaceId, watch.owner,
        )
    }

    companion object : KLogging() {
        /** How long after its posting a message can still be corrected. */
        val WINDOW: Duration = Duration.ofDays(7)
        const val MAX_MESSAGES = 200
        private const val PAGE = 100
        private val ONE_MICRO = BigDecimal("0.000001")
        private val CORRECTABLE = setOf(IncidentStatus.DETECTED, IncidentStatus.MUTED, IncidentStatus.TICKETED, IncidentStatus.RESOLVED)
        private val BEFORE_HAND_OVER = setOf(IncidentStatus.DETECTED, IncidentStatus.MUTED)

        private fun tsOf(item: WorkItem): String? = (item.attributes["ts"] as? String)?.takeIf { TS.matches(it) }
        private val TS = Regex("^\\d{9,11}\\.\\d{1,6}$")

        /**
         * True once something may have gone out for this message: a case opened or a question posted, a Factory run asked for, an answer
         * stored. Before that (nothing stored, a simulation, a queued state with no attempt) a correction still decides.
         */
        fun handedOver(routing: FeedbackRoutingState?): Boolean = when {
            routing == null -> false
            routing.phase == FeedbackRoutePhase.SIMULATED -> false
            routing.phase == FeedbackRoutePhase.QUEUED ->
                routing.startAttempts > 0 || routing.workflowId != null || routing.postedAt != null || routing.postUncertainSince != null
            else -> true
        }
    }
}
