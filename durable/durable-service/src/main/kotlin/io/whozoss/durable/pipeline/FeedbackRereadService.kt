package io.whozoss.durable.pipeline

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.durable.domain.FeedbackAdditions
import io.whozoss.durable.domain.FeedbackClass
import io.whozoss.durable.domain.FeedbackConfidence
import io.whozoss.durable.domain.FeedbackCorrection
import io.whozoss.durable.domain.FeedbackDecision
import io.whozoss.durable.domain.FeedbackRoutePhase
import io.whozoss.durable.domain.FeedbackRoutingMode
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
import io.whozoss.durable.slack.SlackChannelAdapter
import io.whozoss.durable.slack.SlackReader
import io.whozoss.durable.slack.SlackThreadReplies
import io.whozoss.durable.store.IncidentRepository
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.Clock
import java.time.Duration
import java.time.Instant
import mu.KLogging

/**
 * The re-read of a Slack feedback channel at the start of each sweep: the triagers' corrections (docs/slack-feedback-design.md § 8, lot
 * 4a) and what the authors added to their messages (§ 7.4). One `conversations.history` read per channel for both.
 *
 * **Additions** (routing not OFF): an edited message replaces the text of its item; the author's own replies in its thread (read with
 * `conversations.replies`, only when the thread moved, at most [MAX_THREAD_READS] threads per sweep) are kept with the item
 * ([FeedbackAdditions]). Replies posted after durable's question to the author are its answer (§ 7.3), not additions. The routing hands
 * them over ([FeedbackRoutingService]): in the question while nothing went yet, to the architect's case while it works.
 *
 * **Corrections**:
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
class FeedbackRereadService(
    private val slack: SlackReader,
    private val incidents: IncidentRepository,
    private val notifier: Notifier,
    private val clock: Clock,
    private val threads: SlackThreadReplies,
    /** Keeps the corrections in coday-memory for the watches that name its integration; null in fixtures without memory. */
    private val memory: FeedbackMemory? = null,
) {
    /** What this sweep corrected and found added, for the RECONCILE note; null when there is nothing to re-read for. */
    fun reconcile(watch: Watch): String? {
        val triagers = watch.actions.feedbackRouting.triagers.toSet()
        val additions = watch.actions.feedbackRouting.mode != FeedbackRoutingMode.OFF
        if (triagers.isEmpty() && !additions) return null
        val sources = watch.sources.filter { it.kind == SourceKind.SLACK_CHANNEL }
        if (sources.isEmpty()) return null
        val now = clock.instant()
        val pass = Pass(watch, triagers, additions, now)
        for (source in sources) {
            try {
                reconcile(pass, source)
            } catch (e: SlackReadException) {
                logger.warn { "[Feedback] re-read of ${watch.id}: ${e.message}" }
                pass.errors += e.message.orEmpty().take(160)
            }
        }
        return buildString {
            append("${pass.corrected} triage correction(s)")
            if (additions) append(", ${pass.added} message(s) with additions")
            if (pass.errors.isNotEmpty()) append(", not read: ${pass.errors.joinToString("; ")}")
        }
    }

    private class Pass(val watch: Watch, val triagers: Set<String>, val additions: Boolean, val now: Instant) {
        var corrected = 0
        var added = 0
        var threadReads = 0
        val errors = mutableListOf<String>()
    }

    private fun reconcile(pass: Pass, source: WatchSource) {
        val watch = pass.watch
        val items = incidents.findByWatch(watch.id, CORRECTABLE)
            .filter { it.sourceKind == SourceKind.SLACK_CHANNEL && it.sourceId == source.id && it.firstSeen >= pass.now.minus(WINDOW) }
            .filter { FeedbackState.of(it.attributes) != null && tsOf(it) != null }
        if (items.isEmpty()) return
        val oldest = items.minOf { BigDecimal(tsOf(it)!!) }.subtract(ONE_MICRO).toPlainString()
        val byTs = read(watch, source.query.trim(), oldest)
        for (item in items) {
            val message = byTs[tsOf(item)] ?: continue
            var current = item
            apply(watch, item, message, pass.triagers, pass.now)?.let { (saved, changed) ->
                current = saved
                if (changed) pass.corrected++
            }
            if (pass.additions && add(pass, current, message)) pass.added++
        }
    }

    /**
     * Records what the author added to [item]: an edit of the message, their replies in its thread (before durable's question, if any).
     * True when something new was found.
     */
    private fun add(pass: Pass, item: WorkItem, message: JsonNode): Boolean {
        val before = FeedbackAdditions.of(item.attributes) ?: FeedbackAdditions()
        var adds = before
        var samples = item.samples
        val stamp = pass.now.toString()
        if (message.has("edited")) {
            val text = Scrubber.scrub(message.path("text").asText("")).trim().take(EVIDENCE_MAX)
            val first = samples.firstOrNull()
            if (text.isNotEmpty() && first != null && text != first.message) {
                val editTs = message.path("edited").path("ts").asText("").ifEmpty { SlackChannelAdapter.tsOf(pass.now) }
                adds = adds.with(FeedbackAdditions.Entry(editTs, FeedbackAdditions.Kind.EDIT, text, stamp))
                samples = listOf(first.copy(message = text)) + samples.drop(1)
            }
        }
        val root = tsOf(item)!!
        val author = item.attributes["author"] as? String
        val channel = item.attributes["channel"] as? String
        val readTs = before.threadReadTs ?: root
        val latest = message.path("latest_reply").textValue()?.takeIf { TS.matches(it) }
        if (author != null && channel != null && latest != null && BigDecimal(latest) > BigDecimal(readTs) && pass.threadReads < MAX_THREAD_READS) {
            pass.threadReads++
            val routing = pass.watch.actions.feedbackRouting
            when (val thread = threads.thread(pass.watch.namespaceId, pass.watch.owner, routing.slackIntegration, channel, root, readTs)) {
                is SlackThreadReplies.Thread.Failed -> pass.errors += thread.error.take(160)
                is SlackThreadReplies.Thread.Read -> {
                    // After durable's question, the author's replies are its answer (read by the routing), not additions.
                    val asked = FeedbackRoutingState.of(item.attributes)?.questionAt?.let(Instant::parse)
                    thread.messages
                        .filter { it.path("user").asText() == author && !it.hasNonNull("bot_id") && it.path("text").asText().isNotBlank() }
                        .filter { m -> TS.matches(m.path("ts").asText()) && (asked == null || SlackChannelAdapter.instantOf(m.path("ts").asText()) < asked) }
                        .forEach { m ->
                            adds = adds.with(FeedbackAdditions.Entry(m.path("ts").asText(), FeedbackAdditions.Kind.REPLY, Scrubber.scrub(m.path("text").asText()).trim(), stamp))
                        }
                    val newest = thread.messages.mapNotNull { it.path("ts").asText().takeIf { ts -> TS.matches(ts) } }.maxByOrNull { BigDecimal(it) }
                    adds = adds.copy(threadReadTs = listOfNotNull(newest, latest).maxBy { BigDecimal(it) })
                }
            }
        }
        if (adds == before && samples == item.samples) return false
        val found = adds.entries.size > before.entries.size
        var next = item.copy(samples = samples, attributes = adds.toAttributes(item.attributes), updatedAt = pass.now)
        if (found) next = next.withStatus(next.status, pass.now, "feedback: the author added to the message")
        incidents.save(next)
        return found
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

    /** Applies the correction a message carries, if any and new: the saved item, and whether it changed class; null when nothing changed. */
    private fun apply(watch: Watch, item: WorkItem, message: JsonNode, triagers: Set<String>, now: Instant): Pair<WorkItem, Boolean>? {
        val reactions = message.path("reactions").map { r -> r.path("name").asText() to r.path("users").map { it.asText() } }
        val correction = FeedbackCorrection.of(reactions, triagers) ?: return null
        val state = FeedbackState.of(item.attributes) ?: return null
        if (state.classifiedBy == FeedbackState.HUMAN && state.classification == correction.classification) return null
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
        val stored = incidents.save(saved)
        if (late && next.corrected) tellLate(watch, item, state.classification, correction.classification)
        when {
            next.corrected -> memory?.remember(watch, stored, next)
            state.corrected -> memory?.forget(watch, stored)
        }
        return stored to (state.classification != correction.classification)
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
        /** Threads read per sweep for the authors' additions (only threads that moved): the others wait for the next sweep. */
        const val MAX_THREAD_READS = 10
        private const val EVIDENCE_MAX = 4000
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
