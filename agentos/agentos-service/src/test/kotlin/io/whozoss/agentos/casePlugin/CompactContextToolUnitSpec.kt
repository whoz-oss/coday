package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.caseEvent.CONTEXT_RESET_METADATA_KEY
import io.whozoss.agentos.caseEvent.ContextResetKind
import io.whozoss.agentos.sdk.tool.ToolContext
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

class CompactContextToolUnitSpec :
    StringSpec({
        val context =
            ToolContext(namespaceId = UUID.randomUUID(), userId = null, userExternalId = null, caseEvents = emptyList())
        val mapper = jacksonObjectMapper()
        val tool = CompactContextTool("CASE")

        "is named CompactContext, prefixed by the integration config name when there is one" {
            CompactContextTool(null).name shouldBe "CompactContext"
            tool.name shouldBe "CASE__CompactContext"
            CompactContextTool.buildToolName("CASE") shouldBe "CASE__CompactContext"
        }

        "a missing or blank summary is MISSING_INPUT, and is not a reset" {
            listOf(
                null,
                CompactContextTool.Input(),
                CompactContextTool.Input(""),
                CompactContextTool.Input("  \n "),
            ).forEach { input ->
                val result = tool.execute(input, context)

                result.success shouldBe false
                result.errorType shouldBe "MISSING_INPUT"
                result.metadata shouldBe emptyMap()
            }
        }

        "a summary longer than the maximum is INVALID_INPUT, never truncated" {
            val result = tool.execute(CompactContextTool.Input("x".repeat(20_001)), context)

            result.success shouldBe false
            result.errorType shouldBe "INVALID_INPUT"
            result.output shouldContain "20001"
            result.metadata shouldBe emptyMap()
        }

        "a summary of exactly the maximum is accepted" {
            val result = tool.execute(CompactContextTool.Input("x".repeat(20_000)), context)

            result.success shouldBe true
        }

        "the output carries the summary verbatim and the response is marked as a COMPACT reset" {
            val summary = "Goal: ship #1824.\nDecided: stateless tools.\nTodo: tests."

            val result = tool.execute(CompactContextTool.Input("  $summary  "), context)

            result.success shouldBe true
            result.output shouldContain summary
            result.metadata shouldBe mapOf(CONTEXT_RESET_METADATA_KEY to ContextResetKind.COMPACT.name)
        }

        "the summary is read from the JSON of the LLM, unknown properties being ignored" {
            val result = tool.executeWithJson("""{"summary": "the gist", "extra": 1}""", context)

            result.success shouldBe true
            result.output shouldContain "the gist"
        }

        "no JSON at all is MISSING_INPUT" {
            tool.executeWithJson(null, context).errorType shouldBe "MISSING_INPUT"
        }

        "the input schema requires summary" {
            val schema = mapper.readTree(tool.inputSchema)

            // Jackson 3: JsonNode has its own map(Function) member, which wins over Iterable.map.
            schema["required"].toList().map { it.asString() } shouldBe listOf("summary")
            schema["properties"]["summary"]["maxLength"].asInt() shouldBe 20_000
            schema["additionalProperties"].asBoolean() shouldBe false
        }
    })
