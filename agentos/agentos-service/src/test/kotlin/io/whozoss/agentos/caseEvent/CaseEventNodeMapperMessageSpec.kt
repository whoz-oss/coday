package io.whozoss.agentos.caseEvent

import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.time.Instant
import java.util.UUID

class CaseEventNodeMapperMessageSpec :
    StringSpec({

        val mapper: ObjectMapper = jacksonObjectMapper()
        val nodeMapper = CaseEventNodeMapper(MessageContentSerializer(mapper))

        val userActor = Actor(id = "user-1", displayName = "Alice", role = ActorRole.USER)
        val agentActor = Actor(id = "agent-1", displayName = "Coday", role = ActorRole.AGENT)

        "passive message turn marker survives storage and soft delete" {
            val original = MessageEvent(namespaceId = UUID.randomUUID(), caseId = UUID.randomUUID(),
                actor = userActor, content = listOf(MessageContent.Text("Discussion")), startsAgentTurn = false)
            val roundTripped = nodeMapper.toDomain(nodeMapper.withRemoved(nodeMapper.fromDomain(original), true)) as MessageEvent
            roundTripped.startsAgentTurn shouldBe false
        }

        "MessageEvent with Text content and USER actor survives the round-trip" {
            val original =
                MessageEvent(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    timestamp = Instant.parse("2026-05-19T15:00:00Z"),
                    actor = userActor,
                    content = listOf(MessageContent.Text("Hello, can you help me?")),
                )

            val node = nodeMapper.fromDomain(original)
            val roundTripped = nodeMapper.toDomain(node) as MessageEvent

            roundTripped.metadata.id shouldBe original.metadata.id
            roundTripped.namespaceId shouldBe original.namespaceId
            roundTripped.caseId shouldBe original.caseId
            roundTripped.timestamp shouldBe original.timestamp
            roundTripped.actor.id shouldBe userActor.id
            roundTripped.actor.displayName shouldBe userActor.displayName
            roundTripped.actor.role shouldBe ActorRole.USER
            roundTripped.content shouldBe listOf(MessageContent.Text("Hello, can you help me?"))
            roundTripped.sessionContext shouldBe null
        }

        "MessageEvent with comments on passages survives the round-trip" {
            val content =
                listOf(
                    MessageContent.Annotation(eventId = UUID.randomUUID(), quote = "step 2", comment = "too vague"),
                    MessageContent.Text("Please fix it."),
                )
            val original =
                MessageEvent(
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    actor = userActor,
                    content = content,
                )

            val roundTripped = nodeMapper.toDomain(nodeMapper.fromDomain(original)) as MessageEvent

            roundTripped.content shouldBe content
        }

        "MessageEvent with Image content and AGENT actor survives the round-trip" {
            val imageContent = MessageContent.Image(
                content = "base64encodeddata==",
                mimeType = "image/png",
                width = 800,
                height = 600,
            )
            val original =
                MessageEvent(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    timestamp = Instant.parse("2026-05-19T15:01:00Z"),
                    actor = agentActor,
                    content = listOf(imageContent),
                )

            val node = nodeMapper.fromDomain(original)
            val roundTripped = nodeMapper.toDomain(node) as MessageEvent

            roundTripped.actor.role shouldBe ActorRole.AGENT
            val roundTrippedImage = roundTripped.content.single() as MessageContent.Image
            roundTrippedImage.content shouldBe imageContent.content
            roundTrippedImage.mimeType shouldBe imageContent.mimeType
            roundTrippedImage.width shouldBe imageContent.width
            roundTrippedImage.height shouldBe imageContent.height
        }

        "Agent MessageEvent preserves durable LLM attribution through persistence" {
            val original =
                MessageEvent(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    actor = agentActor,
                    content = listOf(MessageContent.Text("Done")),
                    llmProvider = "anthropic",
                    llmModel = "claude-sonnet",
                    reasoningEffort = ReasoningEffort.HIGH,
                    requestedReasoningEffort = ReasoningEffort.XHIGH,
                )

            val copied = nodeMapper.withRemoved(nodeMapper.fromDomain(original), true)
            val roundTripped = nodeMapper.toDomain(copied) as MessageEvent

            roundTripped.llmProvider shouldBe "anthropic"
            roundTripped.llmModel shouldBe "claude-sonnet"
            roundTripped.reasoningEffort shouldBe ReasoningEffort.HIGH
            roundTripped.requestedReasoningEffort shouldBe ReasoningEffort.XHIGH
            roundTripped.metadata.removed shouldBe true
        }

        "MessageEvent with non-null sessionContext survives the round-trip" {
            val sessionCtx = mapOf("page" to "dashboard", "entityId" to "42")
            val original =
                MessageEvent(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    timestamp = Instant.parse("2026-05-19T15:02:00Z"),
                    actor = userActor,
                    content = listOf(MessageContent.Text("Show me the report")),
                    sessionContext = sessionCtx,
                )

            val node = nodeMapper.fromDomain(original)
            val roundTripped = nodeMapper.toDomain(node) as MessageEvent

            roundTripped.sessionContext shouldBe sessionCtx
        }

        "MessageEvent rerunOf survives the round-trip and a soft delete, and is null by default" {
            val target = UUID.randomUUID()
            val original =
                MessageEvent(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    actor = userActor,
                    content = listOf(MessageContent.Text("edited")),
                    rerunOf = target,
                )

            val node = nodeMapper.fromDomain(original)

            (nodeMapper.toDomain(node) as MessageEvent).rerunOf shouldBe target
            (nodeMapper.toDomain(nodeMapper.withRemoved(node, true)) as MessageEvent).rerunOf shouldBe target
            (nodeMapper.toDomain(nodeMapper.fromDomain(original.copy(rerunOf = null))) as MessageEvent).rerunOf shouldBe null
        }

        "MessageEvent chosen model and effort survive the round-trip and a soft delete, and are null by default" {
            val original =
                MessageEvent(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    actor = userActor,
                    content = listOf(MessageContent.Text("think harder")),
                    chosenModelName = "BIG",
                    chosenReasoningEffort = ReasoningEffort.XHIGH,
                )

            val node = nodeMapper.fromDomain(original)

            (nodeMapper.toDomain(node) as MessageEvent).chosenModelName shouldBe "BIG"
            (nodeMapper.toDomain(node) as MessageEvent).chosenReasoningEffort shouldBe ReasoningEffort.XHIGH
            val removed = nodeMapper.toDomain(nodeMapper.withRemoved(node, true)) as MessageEvent
            removed.chosenModelName shouldBe "BIG"
            removed.chosenReasoningEffort shouldBe ReasoningEffort.XHIGH
            val none = nodeMapper.toDomain(nodeMapper.fromDomain(original.copy(chosenModelName = null, chosenReasoningEffort = null))) as MessageEvent
            none.chosenModelName shouldBe null
            none.chosenReasoningEffort shouldBe null
        }

        "MessageEvent with null sessionContext survives the round-trip" {
            val original =
                MessageEvent(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    timestamp = Instant.parse("2026-05-19T15:03:00Z"),
                    actor = userActor,
                    content = listOf(MessageContent.Text("No context here")),
                    sessionContext = null,
                )

            val node = nodeMapper.fromDomain(original)
            val roundTripped = nodeMapper.toDomain(node) as MessageEvent

            roundTripped.sessionContext shouldBe null
        }
    })
