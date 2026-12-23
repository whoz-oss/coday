package io.whozoss.agentos.scheduledPrompt

import tools.jackson.databind.ObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.data.forAll
import io.kotest.data.row
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerEndType
import io.whozoss.agentos.sdk.api.scheduledPrompt.SchedulerUnit
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.UUID

/**
 * Unit tests for [ScheduledPromptNode].
 *
 * Covers:
 * - [ScheduledPromptNode.computeTripleKey]: slugification and scope encoding
 * - [ScheduledPromptNode.fromDomain] / [ScheduledPromptNode.toDomain]: externalMetadata round-trip
 */
class ScheduledPromptNodeUnitSpec : StringSpec({

    val nsId: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")
    val userId: UUID = UUID.fromString("00000000-0000-0000-0000-000000000002")

    /** Builds a minimal [ScheduledPrompt] with all required fields populated. */
    fun minimalPrompt(
        externalMetadata: Map<String, Any?>? = null,
        worktree: Boolean = false,
    ) = ScheduledPrompt(
        metadata = EntityMetadata(id = UUID.randomUUID()),
        agentConfigId = UUID.randomUUID(),
        promptTemplateId = UUID.randomUUID(),
        name = "test-prompt",
        recurrence = Recurrence(
            unit = SchedulerUnit.WEEK,
            timeUtc = LocalTime.of(8, 0),
        ),
        planning = Planning(
            startDate = LocalDate.of(2026, 1, 1),
            endType = SchedulerEndType.NEVER,
        ),
        nextRunAt = Instant.parse("2026-01-01T08:00:00Z"),
        externalMetadata = externalMetadata,
        worktree = worktree,
    )

    // -------------------------------------------------------------------------
    // Platform scope (null, null)
    // -------------------------------------------------------------------------

    "computeTripleKey with free-form name slugifies to lowercase-hyphenated key" {
        ScheduledPromptNode.computeTripleKey(null, null, "Daily Digest") shouldBe "_:_:daily-digest"
    }

    "computeTripleKey with same name different casing produces identical key" {
        val key1 = ScheduledPromptNode.computeTripleKey(null, null, "Daily Digest")
        val key2 = ScheduledPromptNode.computeTripleKey(null, null, "daily digest")
        key1 shouldBe key2
    }

    "computeTripleKey with diacritics normalizes correctly" {
        ScheduledPromptNode.computeTripleKey(null, null, "café") shouldBe "_:_:cafe"
    }

    "computeTripleKey with already-valid slug is unchanged" {
        ScheduledPromptNode.computeTripleKey(null, null, "daily-digest") shouldBe "_:_:daily-digest"
    }

    // -------------------------------------------------------------------------
    // Namespace scope
    // -------------------------------------------------------------------------

    "computeTripleKey with namespace scope encodes namespaceId" {
        val key = ScheduledPromptNode.computeTripleKey(nsId, null, "Weekly Sync")
        key shouldBe "${nsId}:_:weekly-sync"
    }

    // -------------------------------------------------------------------------
    // User × namespace scope
    // -------------------------------------------------------------------------

    "computeTripleKey with user and namespace scope encodes both ids" {
        val key = ScheduledPromptNode.computeTripleKey(nsId, userId, "Réunion hebdo")
        key shouldBe "${nsId}:${userId}:reunion-hebdo"
    }

    // -------------------------------------------------------------------------
    // Collision detection
    // -------------------------------------------------------------------------

    "computeTripleKey 'Daily Digest' and 'daily digest' collide in same scope" {
        ScheduledPromptNode.computeTripleKey(nsId, null, "Daily Digest") shouldBe
            ScheduledPromptNode.computeTripleKey(nsId, null, "daily digest")
    }

    "computeTripleKey 'Daily Digest' and 'Weekly Report' do not collide" {
        val k1 = ScheduledPromptNode.computeTripleKey(nsId, null, "Daily Digest")
        val k2 = ScheduledPromptNode.computeTripleKey(nsId, null, "Weekly Report")
        (k1 == k2) shouldBe false
    }

    // -------------------------------------------------------------------------
    // externalMetadata — fromDomain / toDomain round-trip
    // -------------------------------------------------------------------------

    "fromDomain with non-null externalMetadata serializes to non-null externalMetadataJson" {
        val metadata = mapOf("isStandard" to true, "source" to "integration")
        val node = ScheduledPromptNode.fromDomain(minimalPrompt(externalMetadata = metadata))
        node.externalMetadataJson shouldNotBe null
    }

    "toDomain restores externalMetadata map correctly from serialized node" {
        val metadata = mapOf("isStandard" to true, "source" to "integration")
        val restored = ScheduledPromptNode.fromDomain(minimalPrompt(externalMetadata = metadata)).toDomain()
        restored.externalMetadata shouldBe metadata
    }

    "fromDomain with null externalMetadata produces null externalMetadataJson" {
        val node = ScheduledPromptNode.fromDomain(minimalPrompt(externalMetadata = null))
        node.externalMetadataJson shouldBe null
    }

    "toDomain with null externalMetadataJson produces null externalMetadata" {
        val restored = ScheduledPromptNode.fromDomain(minimalPrompt(externalMetadata = null)).toDomain()
        restored.externalMetadata shouldBe null
    }

    // -------------------------------------------------------------------------
    // worktree opt-in (#1862) — fromDomain / toDomain round-trip and legacy nodes
    // -------------------------------------------------------------------------

    "worktree = true round-trips through the node" {
        val node = ScheduledPromptNode.fromDomain(minimalPrompt(worktree = true))
        node.worktree shouldBe true
        node.toDomain().worktree shouldBe true
    }

    "worktree = false round-trips through the node" {
        val node = ScheduledPromptNode.fromDomain(minimalPrompt(worktree = false))
        node.worktree shouldBe false
        node.toDomain().worktree shouldBe false
    }

    "a legacy node written before the option existed (worktree = null) reads as no worktree" {
        val legacy = ScheduledPromptNode.fromDomain(minimalPrompt(worktree = true)).copy(worktree = null)
        legacy.toDomain().worktree shouldBe false
    }

    "a ScheduledPrompt built without the option has no worktree" {
        minimalPrompt().worktree shouldBe false
    }

    // -------------------------------------------------------------------------
    // targetUserIds (#2227) — fromDomain / toDomain round-trip and legacy nodes
    // -------------------------------------------------------------------------

    "targetUserIds round-trips through the node" {
        val selection = listOf(UUID.randomUUID(), UUID.randomUUID())
        val node = ScheduledPromptNode.fromDomain(minimalPrompt().copy(targetUserIds = selection))
        node.targetUserIds shouldBe selection.map { it.toString() }
        node.toDomain().targetUserIds shouldBe selection
    }

    "a legacy node written before the selection existed (targetUserIds = null) reads as every member" {
        val legacy = ScheduledPromptNode.fromDomain(minimalPrompt()).copy(targetUserIds = null)
        legacy.toDomain().targetUserIds shouldBe emptyList()
    }

    "a ScheduledPrompt built without a selection targets every member" {
        minimalPrompt().targetUserIds shouldBe emptyList()
    }

    // -------------------------------------------------------------------------
    // interval (#1935) — fromDomain / toDomain round-trip and legacy nodes
    // -------------------------------------------------------------------------

    "a MINUTE recurrence with its interval round-trips through the node" {
        val prompt = minimalPrompt().let {
            it.copy(recurrence = Recurrence(unit = SchedulerUnit.MINUTE, interval = 15, timeUtc = LocalTime.of(8, 0)))
        }
        val node = ScheduledPromptNode.fromDomain(prompt)
        node.unit shouldBe "MINUTE"
        node.interval shouldBe 15
        val restored = node.toDomain()
        restored.recurrence.unit shouldBe SchedulerUnit.MINUTE
        restored.recurrence.interval shouldBe 15
    }

    "a legacy node written before the interval existed (interval = null) reads as 1" {
        val legacy = ScheduledPromptNode.fromDomain(minimalPrompt()).copy(interval = null)
        legacy.toDomain().recurrence.interval shouldBe 1
    }

    "a Recurrence built without an interval has interval 1" {
        Recurrence(unit = SchedulerUnit.WEEK, timeUtc = LocalTime.of(8, 0)).interval shouldBe 1
    }

    // -------------------------------------------------------------------------
    // flowConfiguration — fromDomain / toDomain
    // -------------------------------------------------------------------------

    val mapper = ObjectMapper()

    "flowConfiguration round-trips through its JSON column: an object, none" {
        forAll(
            row(mapper.readTree("""{"search": {"tool": "searchAgentUsers", "params": {"a": [1, 2]}}, "act": {"agentName": "Caretaker"}}""")),
            row(null),
        ) { config ->
            val node = ScheduledPromptNode.fromDomain(minimalPrompt().copy(flowConfiguration = config))
            (node.flowConfigurationJson == null) shouldBe (config == null)
            node.toDomain().flowConfiguration shouldBe config
        }
    }
})
