package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.tool.ToolContext
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

class CurrentCaseToolUnitSpec :
    StringSpec({
        val namespaceId: UUID = UUID.randomUUID()
        val caseId: UUID = UUID.randomUUID()
        val mapper = jacksonObjectMapper()

        fun context(
            userId: UUID? = UUID.randomUUID(),
            runCaseId: UUID? = caseId,
            events: List<WarnEvent> = emptyList(),
        ) = ToolContext(
            namespaceId = namespaceId,
            userId = userId,
            userExternalId = null,
            caseEvents = events,
            runCaseId = runCaseId,
        )

        "is named CurrentCase, prefixed by the integration config name when there is one" {
            CurrentCaseTool(null).name shouldBe "CurrentCase"
            CurrentCaseTool("CASE").name shouldBe "CASE__CurrentCase"
            CurrentCaseTool.buildToolName("CASE") shouldBe "CASE__CurrentCase"
        }

        "returns the ids of the running case and of its namespace" {
            val result = CurrentCaseTool("CASE").execute(null, context())

            result.success shouldBe true
            result.output shouldContain caseId.toString()
            result.output shouldContain namespaceId.toString()
            result.structuredOutput!!["caseId"].asText() shouldBe caseId.toString()
            result.structuredOutput!!["namespaceId"].asText() shouldBe namespaceId.toString()
            result.metadata shouldBe emptyMap()
        }

        "falls back to the case of the events when the runtime gave no explicit case id" {
            val eventCaseId = UUID.randomUUID()
            val events = listOf(WarnEvent(namespaceId = namespaceId, caseId = eventCaseId, message = "x"))

            val result = CurrentCaseTool(null).execute(null, context(runCaseId = null, events = events))

            result.success shouldBe true
            result.structuredOutput!!["caseId"].asText() shouldBe eventCaseId.toString()
        }

        "returns MISSING_CASE_CONTEXT when there is no case" {
            val result = CurrentCaseTool(null).execute(null, context(runCaseId = null))

            result.success shouldBe false
            result.errorType shouldBe "MISSING_CASE_CONTEXT"
        }

        "needs no user: an anonymous run still gets the ids" {
            CurrentCaseTool(null).execute(null, context(userId = null)).success shouldBe true
        }

        "needs no input" {
            val tool = CurrentCaseTool(null)

            tool.executeWithJson("{}", context()).success shouldBe true
            tool.executeWithJson(null, context()).success shouldBe true
        }

        "the input schema declares no property and refuses any, the output schema requires both ids" {
            val tool = CurrentCaseTool(null)
            val input = mapper.readTree(tool.inputSchema)

            input["type"].asText() shouldBe "object"
            input["properties"].size() shouldBe 0
            input["additionalProperties"].asBoolean() shouldBe false
            tool.outputSchema()!!["required"].values().map { it.asText() } shouldBe listOf("caseId", "namespaceId")
        }
    })
