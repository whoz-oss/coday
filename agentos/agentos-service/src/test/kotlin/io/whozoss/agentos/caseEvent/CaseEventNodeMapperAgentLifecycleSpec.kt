package io.whozoss.agentos.caseEvent

import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.api.usageRecord.CostBreakdownDto
import io.whozoss.agentos.sdk.api.usageRecord.CostWindowDto
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.time.Instant
import java.util.UUID

class CaseEventNodeMapperAgentLifecycleSpec :
    StringSpec({

        val mapper: ObjectMapper = jacksonObjectMapper()
        val nodeMapper = CaseEventNodeMapper(MessageContentSerializer(mapper))

        "AgentSelectedEvent survives the fromDomain/toDomain round-trip" {
            val agentId = UUID.randomUUID()
            val original =
                AgentSelectedEvent(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    timestamp = Instant.parse("2026-05-19T15:00:00Z"),
                    agentId = agentId,
                    agentName = "RouterAgent",
                )

            val node = nodeMapper.fromDomain(original)
            val roundTripped = nodeMapper.toDomain(node) as AgentSelectedEvent

            roundTripped.metadata.id shouldBe original.metadata.id
            roundTripped.namespaceId shouldBe original.namespaceId
            roundTripped.caseId shouldBe original.caseId
            roundTripped.timestamp shouldBe original.timestamp
            roundTripped.agentId shouldBe agentId
            roundTripped.agentName shouldBe "RouterAgent"
        }

        "AgentRunningEvent survives the fromDomain/toDomain round-trip" {
            val agentId = UUID.randomUUID()
            val original =
                AgentRunningEvent(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    timestamp = Instant.parse("2026-05-19T15:01:00Z"),
                    agentId = agentId,
                    agentName = "WorkerAgent",
                    llmProvider = "anthropic",
                    llmModel = "claude-sonnet-4-20250514",
                )

            val node = nodeMapper.fromDomain(original)
            val roundTripped = nodeMapper.toDomain(node) as AgentRunningEvent

            roundTripped.metadata.id shouldBe original.metadata.id
            roundTripped.namespaceId shouldBe original.namespaceId
            roundTripped.caseId shouldBe original.caseId
            roundTripped.timestamp shouldBe original.timestamp
            roundTripped.agentId shouldBe agentId
            roundTripped.agentName shouldBe "WorkerAgent"
            roundTripped.llmProvider shouldBe "anthropic"
            roundTripped.llmModel shouldBe "claude-sonnet-4-20250514"
        }

        "AgentFinishedEvent survives the fromDomain/toDomain round-trip" {
            val agentId = UUID.randomUUID()
            val original =
                AgentFinishedEvent(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    timestamp = Instant.parse("2026-05-19T15:02:00Z"),
                    agentId = agentId,
                    agentName = "WorkerAgent",
                    llmProvider = "anthropic",
                    llmModel = "claude-sonnet-4-20250514",
                )

            val node = nodeMapper.fromDomain(original)
            val roundTripped = nodeMapper.toDomain(node) as AgentFinishedEvent

            roundTripped.metadata.id shouldBe original.metadata.id
            roundTripped.namespaceId shouldBe original.namespaceId
            roundTripped.caseId shouldBe original.caseId
            roundTripped.timestamp shouldBe original.timestamp
            roundTripped.agentId shouldBe agentId
            roundTripped.agentName shouldBe "WorkerAgent"
            roundTripped.llmProvider shouldBe "anthropic"
            roundTripped.llmModel shouldBe "claude-sonnet-4-20250514"
            roundTripped.maxIterationsReached shouldBe null
            roundTripped.contextTokens shouldBe null
            roundTripped.contextWindow shouldBe null
            roundTripped.costWindow shouldBe null
        }

        "AgentFinishedEvent keeps its cost window, also through a soft delete" {
            val window = CostWindowDto(1.48, 2L, 2.0, CostBreakdownDto(0.9, 0.5, 0.08))
            val original =
                AgentFinishedEvent(
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    agentId = UUID.randomUUID(),
                    agentName = "WorkerAgent",
                    costWindow = window,
                )

            val node = nodeMapper.fromDomain(original)

            (nodeMapper.toDomain(node) as AgentFinishedEvent).costWindow shouldBe window
            (nodeMapper.toDomain(nodeMapper.withRemoved(node, true)) as AgentFinishedEvent).costWindow shouldBe window
        }

        "AgentFinishedEvent keeps a cost window without threshold" {
            val window = CostWindowDto(0.5, 0L, null, CostBreakdownDto(0.3, 0.2, 0.0))
            val original =
                AgentFinishedEvent(
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    agentId = UUID.randomUUID(),
                    agentName = "WorkerAgent",
                    costWindow = window,
                )

            (nodeMapper.toDomain(nodeMapper.fromDomain(original)) as AgentFinishedEvent).costWindow shouldBe window
        }

        "AgentFinishedEvent keeps its context figures, also through a soft delete" {
            val original =
                AgentFinishedEvent(
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    agentId = UUID.randomUUID(),
                    agentName = "WorkerAgent",
                    contextTokens = 42_000,
                    contextWindow = 200_000,
                )

            val node = nodeMapper.fromDomain(original)
            val removed = nodeMapper.toDomain(nodeMapper.withRemoved(node, true)) as AgentFinishedEvent

            (nodeMapper.toDomain(node) as AgentFinishedEvent).contextTokens shouldBe 42_000L
            (nodeMapper.toDomain(node) as AgentFinishedEvent).contextWindow shouldBe 200_000L
            removed.contextTokens shouldBe 42_000L
            removed.contextWindow shouldBe 200_000L
        }

        "AgentFinishedEvent keeps the iteration limit it reached, also through a soft delete" {
            val original =
                AgentFinishedEvent(
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    agentId = UUID.randomUUID(),
                    agentName = "WorkerAgent",
                    maxIterationsReached = 20,
                )

            val node = nodeMapper.fromDomain(original)

            (nodeMapper.toDomain(node) as AgentFinishedEvent).maxIterationsReached shouldBe 20
            (nodeMapper.toDomain(nodeMapper.withRemoved(node, true)) as AgentFinishedEvent).maxIterationsReached shouldBe 20
        }
    })
