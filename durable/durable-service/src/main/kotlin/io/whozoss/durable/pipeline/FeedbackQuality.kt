package io.whozoss.durable.pipeline

import io.whozoss.durable.domain.FeedbackClass
import io.whozoss.durable.domain.FeedbackConfidence
import io.whozoss.durable.domain.FeedbackState
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.WorkItem

/**
 * How good the judge's triage of a Slack feedback watch is, measured against the triagers (docs/slack-feedback-design.md § 8): a message a
 * triager reacted on is "checked", and the judge "agreed" when the triager gave the class it had said. Only checked messages count: the
 * others say nothing about the judge. Read in every mode, so the figures exist before the watch is switched On.
 *
 * [agreement] is null while nothing is checked. [byClass]: per class the triagers gave, how many were checked and how many the judge had
 * right. [byConfidence]: per confidence the judge had. [mistakes]: the most frequent (judge said, triager said) pairs. [examples]: the last
 * corrected messages, newest first. [late]: corrections that came after the hand-over (to check by hand).
 */
data class FeedbackQuality(
    val triaged: Int,
    val checked: Int,
    val agreed: Int,
    val agreement: Double?,
    val late: Int,
    val byClass: List<Row>,
    val byConfidence: List<Row>,
    val mistakes: List<Mistake>,
    val examples: List<Example>,
) {
    data class Row(val key: String, val checked: Int, val agreed: Int)

    data class Mistake(val judgeSaid: FeedbackClass, val triagerSaid: FeedbackClass, val count: Int)

    data class Example(val itemId: String, val title: String?, val judgeSaid: FeedbackClass, val triagerSaid: FeedbackClass, val at: String?, val late: Boolean)

    companion object {
        private const val MISTAKES = 5
        private const val EXAMPLES = 10

        /** The figures of the Slack feedback items of a watch. Pure. */
        fun of(items: List<WorkItem>): FeedbackQuality {
            val triaged = items.filter { it.sourceKind == SourceKind.SLACK_CHANNEL }
                .mapNotNull { item -> FeedbackState.of(item.attributes)?.let { item to it } }
            val checked = triaged.filter { (_, st) -> st.classifiedBy == FeedbackState.HUMAN && st.judgeClassification != null }
            fun agreed(st: FeedbackState) = st.judgeClassification == st.classification
            val agreed = checked.count { agreed(it.second) }
            val wrong = checked.filter { !agreed(it.second) }
            return FeedbackQuality(
                triaged = triaged.size,
                checked = checked.size,
                agreed = agreed,
                agreement = if (checked.isEmpty()) null else agreed.toDouble() / checked.size,
                late = wrong.count { it.second.correctedLate },
                byClass = FeedbackClass.entries.map { cls ->
                    val of = checked.filter { it.second.classification == cls }
                    Row(cls.name, of.size, of.count { agreed(it.second) })
                },
                byConfidence = FeedbackConfidence.entries.map { level ->
                    val of = checked.filter { it.second.judgeConfidence == level }
                    Row(level.name, of.size, of.count { agreed(it.second) })
                },
                mistakes = wrong.groupingBy { it.second.judgeClassification!! to it.second.classification }.eachCount()
                    .entries.sortedByDescending { it.value }.take(MISTAKES)
                    .map { Mistake(it.key.first, it.key.second, it.value) },
                examples = wrong.sortedByDescending { it.second.correctedAt.orEmpty() }.take(EXAMPLES).map { (item, st) ->
                    Example(item.id, item.title, st.judgeClassification!!, st.classification, st.correctedAt, st.correctedLate)
                },
            )
        }
    }
}
