package io.whozoss.agentos.casePlugin

import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.tool.ToolContext
import java.util.UUID

/**
 * Unit tests for [FreeCaseStarterForUserTool], the starter for a user the caller names: its required `userId`, its
 * fixed schema and the hand-off to [CaseStarterService]. What it shares with [FreeCaseStarterTool] (allowlist,
 * origin case, output) lives in `CaseStarter`, whose behaviour each tool exposes and is therefore checked in both
 * specs. The ADMIN right of the caller and the access of the target are owned by [CaseStarterServiceUnitSpec].
 */
class FreeCaseStarterForUserToolUnitSpec :
    StringSpec({

        val mapper = jacksonObjectMapper()
        val namespaceId: UUID = UUID.randomUUID()
        val callerCaseId: UUID = UUID.randomUUID()
        val userId: UUID = UUID.randomUUID()
        val targetId: UUID = UUID.randomUUID()
        val newCaseId: UUID = UUID.randomUUID()

        fun caseEvents(): List<CaseEvent> = listOf(WarnEvent(namespaceId = namespaceId, caseId = callerCaseId, message = "x"))

        fun context(events: List<CaseEvent> = caseEvents()) =
            ToolContext(namespaceId = namespaceId, userId = userId, userExternalId = "ext", caseEvents = events)

        fun started() = StartedCase(caseId = newCaseId, userId = targetId, agentName = "Reporter")

        fun service() = mockk<CaseStarterService> { every { start(any()) } returns started() }

        fun refusingService(reason: CaseStarterRefusal) =
            mockk<CaseStarterService> { every { start(any()) } throws CaseStarterRefusedException(reason, "No.") }

        fun tool(
            starter: CaseStarterService = service(),
            configName: String? = null,
            allowedAgents: List<String> = listOf("*"),
            deniedAgents: Set<String> = emptySet(),
        ) = FreeCaseStarterForUserTool(
            configName = configName,
            caseStarterService = starter,
            allowedAgents = allowedAgents,
            deniedAgents = deniedAgents,
        )

        fun input(
            user: String = targetId.toString(),
            agent: String = "Reporter",
            project: String? = null,
            namespaceLevel: Boolean? = null,
        ) = FreeCaseStarterForUserTool.Input(
            agentName = agent,
            prompt = "prompt",
            userId = user,
            project = project,
            namespaceLevel = namespaceLevel,
        )

        "is named FreeCaseStarterForUser, prefixed by the integration config name when there is one" {
            tool().name shouldBe "FreeCaseStarterForUser"
            tool(configName = "CASE").name shouldBe "CASE__FreeCaseStarterForUser"
        }

        // -------------------------------------------------------------------------
        // userId is required, and handed to the service
        // -------------------------------------------------------------------------

        "the userId is handed to the service, which owns the ADMIN and target user checks" {
            val request = slot<CaseStarterRequest>()
            val starter = mockk<CaseStarterService> { every { start(capture(request)) } returns started() }

            tool(starter).execute(input(), context())

            request.captured.also {
                it.targetUserId shouldBe targetId
                it.callerUserId shouldBe userId
                it.callerNamespaceId shouldBe namespaceId
                it.callerCaseId shouldBe callerCaseId
            }
        }

        "a blank userId is MISSING_INPUT, and nothing is started" {
            val starter = service()

            tool(starter).execute(input(user = "  "), context()).errorType shouldBe "MISSING_INPUT"
            verify(exactly = 0) { starter.start(any()) }
        }

        "a userId absent from the JSON fails the deserialization, like a missing agentName or prompt, and nothing is started" {
            val starter = service()

            shouldThrow<Exception> {
                tool(starter).executeWithJson("""{"agentName": "Reporter", "prompt": "go"}""", context())
            }
            verify(exactly = 0) { starter.start(any()) }
        }

        "a userId that is not a UUID is INVALID_INPUT, and nothing is started" {
            val starter = service()

            val result = tool(starter).execute(input(user = "alice@example.com"), context())

            result.errorType shouldBe "INVALID_INPUT"
            verify(exactly = 0) { starter.start(any()) }
        }

        "null input is MISSING_INPUT" {
            tool().execute(null, context()).errorType shouldBe "MISSING_INPUT"
        }

        "a caller who is not an ADMIN of the namespace gets the refusal of the service" {
            val result = tool(refusingService(CaseStarterRefusal.FORBIDDEN)).execute(input(), context())

            result.success shouldBe false
            result.errorType shouldBe "FORBIDDEN"
        }

        "every refusal reason reaches the caller as its errorType" {
            CaseStarterRefusal.entries.forEach { reason ->
                tool(refusingService(reason)).execute(input(), context()).errorType shouldBe reason.name
            }
        }

        "a failure of the service is not caught by the tool: it is left to the agent layer" {
            val starter = mockk<CaseStarterService> { every { start(any()) } throws IllegalStateException("Neo4j unavailable") }

            shouldThrow<IllegalStateException> { tool(starter).execute(input(), context()) }
        }

        // -------------------------------------------------------------------------
        // What the tool still checks itself
        // -------------------------------------------------------------------------

        "a run without a case to record as the origin is refused, before anything is started" {
            val starter = service()

            tool(starter).execute(input(), context(events = emptyList())).errorType shouldBe "MISSING_CASE_CONTEXT"
            verify(exactly = 0) { starter.start(any()) }
        }

        "an agent outside the allowed patterns, or denied, is UNAUTHORIZED_AGENT, before anything is started" {
            val starter = service()

            tool(starter, allowedAgents = listOf("Profile*")).execute(input(), context()).errorType shouldBe "UNAUTHORIZED_AGENT"
            tool(starter, deniedAgents = setOf("reporter")).execute(input(), context()).errorType shouldBe "UNAUTHORIZED_AGENT"
            verify(exactly = 0) { starter.start(any()) }
        }

        "the output is the case id, as for the other starter, so that a caller reads either the same way" {
            val result = tool().execute(input(), context())

            result.success shouldBe true
            result.metadata["caseId"] shouldBe newCaseId.toString()
            mapper.treeToValue(result.structuredOutput, CaseStarterOutput::class.java) shouldBe
                CaseStarterOutput(caseId = newCaseId)
        }

        "in a project, the text, the metadata and the structured output say which one" {
            val projectId = UUID.randomUUID()
            val starter =
                mockk<CaseStarterService> {
                    every { start(any()) } returns started().copy(projectId = projectId, projectName = "Alpha")
                }

            val result = tool(starter).execute(input(), context())

            result.output shouldContain "in project 'Alpha'"
            result.metadata["projectId"] shouldBe projectId.toString()
            mapper.treeToValue(result.structuredOutput, CaseStarterOutput::class.java) shouldBe
                CaseStarterOutput(caseId = newCaseId, projectId = projectId)
        }

        // -------------------------------------------------------------------------
        // Destination
        // -------------------------------------------------------------------------

        "without project nor namespaceLevel the destination is the one of the calling case" {
            val request = slot<CaseStarterRequest>()
            val starter = mockk<CaseStarterService> { every { start(capture(request)) } returns started() }

            tool(starter).execute(input(), context())

            request.captured.destination shouldBe CaseDestination.SameAsCaller
        }

        "a project, trimmed, or the namespace level, is handed to the service as the destination" {
            val request = slot<CaseStarterRequest>()
            val starter = mockk<CaseStarterService> { every { start(capture(request)) } returns started() }

            tool(starter).execute(input(project = " Alpha "), context())
            request.captured.destination shouldBe CaseDestination.Project("Alpha")

            tool(starter).execute(input(namespaceLevel = true), context())
            request.captured.destination shouldBe CaseDestination.NamespaceLevel
        }

        "a project together with namespaceLevel true, or a blank project, is INVALID_INPUT, and nothing is started" {
            val starter = service()

            tool(starter).execute(input(project = "Alpha", namespaceLevel = true), context()).errorType shouldBe "INVALID_INPUT"
            tool(starter).execute(input(project = " "), context()).errorType shouldBe "INVALID_INPUT"
            verify(exactly = 0) { starter.start(any()) }
        }

        // -------------------------------------------------------------------------
        // Schema and description
        // -------------------------------------------------------------------------

        "the input schema declares exactly the fields of Input, and requires the userId" {
            val everyField = FreeCaseStarterForUserTool.Input("agent", "prompt", "user", "title", emptyMap(), "project", true)
            val inputFields = mapper.valueToTree<JsonNode>(everyField).propertyNames().asSequence().toList()
            val schema = mapper.readTree(tool().inputSchema)

            schema["properties"].propertyNames().asSequence().toList() shouldContainExactlyInAnyOrder inputFields
            schema["required"].values().map { it.asText() } shouldContainExactlyInAnyOrder listOf("agentName", "prompt", "userId")
        }

        "the schema is the same whatever the configuration: it is fixed by the tool" {
            listOf(tool(), tool(allowedAgents = listOf("Profile*"), deniedAgents = setOf("x")), tool(configName = "CASE"))
                .map { it.inputSchema }
                .toSet()
                .size shouldBe 1
        }

        "the description says the case runs for the given user, and that only an administrator can name another one" {
            tool().description shouldContain "given by userId"
            tool().description shouldContain "administrator of the namespace"
        }

        "the description says the case lands in the project of the current case, and that the user must access the chosen project" {
            tool().description shouldContain "in the project of the current case"
            tool().description shouldContain "`project`"
            tool().description shouldContain "`namespaceLevel`"
            tool().description shouldContain "to that project"
        }

        "the description lists the allowed and the denied agents, each only when they restrict something" {
            tool().description shouldNotContain "Agents that can be started"
            tool().description shouldNotContain "can never be started"
            tool(allowedAgents = listOf("Profile*"), deniedAgents = setOf("ProfileAdmin")).description.also {
                it shouldContain "Agents that can be started: Profile*."
                it shouldContain "Agents that can never be started: ProfileAdmin."
            }
        }
    })
