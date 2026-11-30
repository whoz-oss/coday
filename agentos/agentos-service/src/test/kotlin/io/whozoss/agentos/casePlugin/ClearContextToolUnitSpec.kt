package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseEvent.CONTEXT_RESET_METADATA_KEY
import io.whozoss.agentos.caseEvent.ContextResetKind
import io.whozoss.agentos.sdk.tool.ToolContext
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

class ClearContextToolUnitSpec :
    StringSpec({
        val context =
            ToolContext(namespaceId = UUID.randomUUID(), userId = null, userExternalId = null, caseEvents = emptyList())
        val mapper = jacksonObjectMapper()

        "is named ClearContext, prefixed by the integration config name when there is one" {
            ClearContextTool(null).name shouldBe "ClearContext"
            ClearContextTool("CASE").name shouldBe "CASE__ClearContext"
            ClearContextTool.buildToolName("CASE") shouldBe "CASE__ClearContext"
        }

        "succeeds and marks its response as a CLEAR reset" {
            val result = ClearContextTool("CASE").execute(null, context)

            result.success shouldBe true
            result.metadata shouldBe mapOf(CONTEXT_RESET_METADATA_KEY to ContextResetKind.CLEAR.name)
        }

        "needs no user, no case and no input" {
            val tool = ClearContextTool(null)

            tool.executeWithJson("{}", context).success shouldBe true
            tool.executeWithJson(null, context).success shouldBe true
        }

        "the input schema declares no property and refuses any" {
            val schema = mapper.readTree(ClearContextTool(null).inputSchema)

            schema["type"].asText() shouldBe "object"
            schema["properties"].size() shouldBe 0
            schema["additionalProperties"].asBoolean() shouldBe false
        }
    })
