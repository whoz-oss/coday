package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import tools.jackson.databind.DeserializationFeature
import tools.jackson.module.kotlin.jacksonMapperBuilder
import java.util.UUID

/** The reasoning of a model is kept for its next calls: it must not leave through the API or the event stream. */
class ToolRequestEventJsonSpec :
    StringSpec({
        "a ToolRequestEvent is written without its reasoning, and reads back without it" {
            // Like Spring Boot's: the derived properties of an event, such as its id, are skipped on reading.
            val mapper = jacksonMapperBuilder().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build()
            val event =
                ToolRequestEvent(
                    namespaceId = UUID.randomUUID(),
                    caseId = UUID.randomUUID(),
                    toolRequestId = "req-1",
                    toolName = "repo__readFile",
                    args = """{"filePath":"a"}""",
                    roundId = "round-1",
                    roundText = "Let me look.",
                    roundReasoning = "opaque-reasoning",
                )

            val json = mapper.writerFor(CaseEvent::class.java).writeValueAsString(event)

            json shouldContain "Let me look."
            json shouldNotContain "opaque-reasoning"
            json shouldNotContain "roundReasoning"
            mapper.readValue(json, CaseEvent::class.java) shouldBe event.copy(roundReasoning = null)
        }
    })
