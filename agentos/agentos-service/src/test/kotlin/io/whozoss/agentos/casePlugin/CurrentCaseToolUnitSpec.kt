package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.tool.ToolContext
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

class CurrentCaseToolUnitSpec :
    StringSpec({
        val namespaceId: UUID = UUID.randomUUID()
        val caseId: UUID = UUID.randomUUID()
        val mapper = jacksonObjectMapper()

        /** A service whose current case belongs to [project] (none: a namespace-level case). */
        fun service(project: Project? = null): CaseToolService =
            mockk<CaseToolService>().also { every { it.findCurrentCaseProject(any()) } returns project }

        fun tool(
            configName: String? = null,
            project: Project? = null,
        ) = CurrentCaseTool(configName, service(project))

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
            tool(null).name shouldBe "CurrentCase"
            tool("CASE").name shouldBe "CASE__CurrentCase"
            CurrentCaseTool.buildToolName("CASE") shouldBe "CASE__CurrentCase"
        }

        "returns the ids of the running case and of its namespace" {
            val result = tool("CASE").execute(null, context())

            result.success shouldBe true
            result.output shouldContain caseId.toString()
            result.output shouldContain namespaceId.toString()
            result.structuredOutput!!["caseId"].asText() shouldBe caseId.toString()
            result.structuredOutput!!["namespaceId"].asText() shouldBe namespaceId.toString()
            result.metadata shouldBe emptyMap()
        }

        "gives the project of a project case, in the text and the structured output" {
            val project = Project(namespaceId = namespaceId, name = "Alpha")

            val result = tool(project = project).execute(null, context())

            result.output shouldContain "Current project: Alpha (${project.id})"
            result.structuredOutput!!["projectId"].asText() shouldBe project.id.toString()
            result.structuredOutput!!["projectName"].asText() shouldBe "Alpha"
        }

        "says there is no project, with null fields, for a namespace-level case" {
            val result = tool().execute(null, context())

            result.output shouldContain "Current project: none (namespace level)"
            result.structuredOutput!!["projectId"].isNull shouldBe true
            result.structuredOutput!!["projectName"].isNull shouldBe true
        }

        "falls back to the case of the events when the runtime gave no explicit case id" {
            val eventCaseId = UUID.randomUUID()
            val events = listOf(WarnEvent(namespaceId = namespaceId, caseId = eventCaseId, message = "x"))

            val result = tool().execute(null, context(runCaseId = null, events = events))

            result.success shouldBe true
            result.structuredOutput!!["caseId"].asText() shouldBe eventCaseId.toString()
        }

        "returns MISSING_CASE_CONTEXT when there is no case" {
            val result = tool().execute(null, context(runCaseId = null))

            result.success shouldBe false
            result.errorType shouldBe "MISSING_CASE_CONTEXT"
        }

        "needs no user: an anonymous run still gets the ids" {
            tool().execute(null, context(userId = null)).success shouldBe true
        }

        "needs no input" {
            val tool = tool()

            tool.executeWithJson("{}", context()).success shouldBe true
            tool.executeWithJson(null, context()).success shouldBe true
        }

        "the input schema declares no property and refuses any, the output schema requires both ids and offers the project" {
            val tool = tool()
            val input = mapper.readTree(tool.inputSchema)

            input["type"].asText() shouldBe "object"
            input["properties"].size() shouldBe 0
            input["additionalProperties"].asBoolean() shouldBe false
            tool.outputSchema()!!["required"].values().map { it.asText() } shouldBe listOf("caseId", "namespaceId")
            tool.outputSchema()!!["properties"].propertyNames().toList() shouldBe
                listOf("caseId", "namespaceId", "projectId", "projectName")
        }
    })
