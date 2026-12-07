package io.whozoss.agentos.caseEvent

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import java.util.UUID

/**
 * The reasoning of a model response is kept for the next turns, not for clients: it is large, opaque, and must not
 * leave through the API or the SSE stream. The SDK has no JSON module for dates, so this lives in the service, with
 * the mapper configured as Spring Boot does (dates as text, unknown properties such as the derived `id` skipped).
 */
class ToolRequestEventJsonSpec :
    StringSpec({
        val mapper =
            jacksonObjectMapper()
                .findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        val event =
            ToolRequestEvent(
                namespaceId = UUID.randomUUID(),
                caseId = UUID.randomUUID(),
                toolRequestId = "req-1",
                toolName = "repo__readFile",
                args = """{"filePath":"a"}""",
                roundId = "round-1",
                roundText = "Let me look.",
                providerCallId = "call_a",
                agentId = UUID.randomUUID(),
                roundReasoning = "opaque-reasoning",
            )

        fun json(event: CaseEvent) = mapper.writerFor(CaseEvent::class.java).writeValueAsString(event)

        "a ToolRequestEvent is serialized without its reasoning and with its other fields" {
            val serialized = json(event)

            serialized shouldNotContain "roundReasoning"
            serialized shouldNotContain "opaque-reasoning"
            mapper.readTree(serialized) shouldBe mapper.readTree(json(event.copy(roundReasoning = null)))
            mapper.readTree(serialized).let {
                it["type"].asText() shouldBe "ToolRequestEvent"
                it["toolRequestId"].asText() shouldBe "req-1"
                it["args"].asText() shouldBe """{"filePath":"a"}"""
                it["roundId"].asText() shouldBe "round-1"
                it["roundText"].asText() shouldBe "Let me look."
                it["providerCallId"].asText() shouldBe "call_a"
                it["agentId"].asText() shouldBe event.agentId.toString()
            }
        }

        "a serialized ToolRequestEvent deserializes with no reasoning" {
            val read = mapper.readValue(json(event), CaseEvent::class.java)

            read shouldBe event.copy(roundReasoning = null)
        }
    })
