package io.whozoss.durable.slack

import io.whozoss.durable.domain.FeedbackClass
import io.whozoss.durable.domain.FeedbackClass.BUG
import io.whozoss.durable.domain.FeedbackClass.EVOLUTION
import io.whozoss.durable.domain.FeedbackClass.QUESTION
import io.whozoss.durable.domain.FeedbackConfidence
import io.whozoss.durable.domain.FeedbackDecision
import io.whozoss.durable.domain.FeedbackState
import io.whozoss.durable.domain.SourceKind
import io.whozoss.durable.domain.WorkItem
import io.whozoss.durable.pipeline.FeedbackQuality
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The triage quality of a feedback watch: the judge against its triagers, on the checked messages only. */
class FeedbackQualityTest {
    private val at = Instant.parse("2026-12-01T10:00:00Z")
    private var n = 0

    private fun item(cls: FeedbackClass, judge: FeedbackClass? = null, confidence: FeedbackConfidence = FeedbackConfidence.HIGH, late: Boolean = false, day: Int = 1) =
        WorkItem(
            id = "i${++n}", watchId = "w1", fingerprint = "slack:C:$n", sourceKind = SourceKind.SLACK_CHANNEL, title = "m$n", firstSeen = at, lastSeen = at, createdAt = at, updatedAt = at,
            attributes = FeedbackState(
                classification = cls, confidence = if (judge != null) FeedbackConfidence.HIGH else confidence, probability = 0.9,
                decision = FeedbackDecision.TICKET, at = at.toString(),
                classifiedBy = if (judge != null) FeedbackState.HUMAN else FeedbackState.JUDGE,
                judgeClassification = judge, judgeConfidence = judge?.let { confidence },
                correctedAt = judge?.let { "2026-12-0${day}T10:00:00Z" }, correctedLate = late,
            ).toAttributes(emptyMap()),
        )

    @Test
    fun `agreement is measured on the checked messages only, by class, by confidence, with the frequent mistakes`() {
        val q = FeedbackQuality.of(
            listOf(
                item(BUG),                                                    // not checked
                item(BUG, judge = BUG),                                       // confirmed
                item(EVOLUTION, judge = EVOLUTION),
                item(EVOLUTION, judge = BUG, confidence = FeedbackConfidence.MEDIUM, day = 2),
                item(EVOLUTION, judge = BUG, confidence = FeedbackConfidence.LOW, day = 3, late = true),
                item(QUESTION, judge = BUG, day = 4),
                WorkItem(id = "x", watchId = "w1", fingerprint = "f", firstSeen = at, lastSeen = at, createdAt = at, updatedAt = at),   // not a feedback item
            ),
        )
        assertEquals(6, q.triaged)
        assertEquals(5, q.checked)
        assertEquals(2, q.agreed)
        assertEquals(0.4, q.agreement)
        assertEquals(1, q.late)
        assertEquals(FeedbackQuality.Row("EVOLUTION", 3, 1), q.byClass.single { it.key == "EVOLUTION" })
        assertEquals(FeedbackQuality.Row("HIGH", 3, 2), q.byConfidence.single { it.key == "HIGH" })
        assertEquals(FeedbackQuality.Mistake(BUG, EVOLUTION, 2), q.mistakes.first())
        assertEquals(listOf(QUESTION, EVOLUTION, EVOLUTION), q.examples.map { it.triagerSaid })
    }

    @Test
    fun `nothing checked, no agreement`() {
        assertNull(FeedbackQuality.of(listOf(item(BUG))).agreement)
    }
}
