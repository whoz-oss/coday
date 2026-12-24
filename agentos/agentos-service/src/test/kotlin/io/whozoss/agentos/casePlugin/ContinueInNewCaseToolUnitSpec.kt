package io.whozoss.agentos.casePlugin

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseContinuationService
import io.whozoss.agentos.caseFlow.ContinuedCase
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.user.PersonalNamespaceProvisioner
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.security.access.AccessDeniedException
import java.util.UUID

/**
 * Unit tests for [ContinueInNewCaseTool]: the context, the target namespace, the hand-off to
 * [CaseContinuationService] and the mapping of its refusals. The continuation rules themselves are in
 * `CaseContinuationServiceUnitSpec`.
 */
class ContinueInNewCaseToolUnitSpec :
    StringSpec({

        val namespaceId: UUID = UUID.randomUUID()
        val currentCaseId: UUID = UUID.randomUUID()
        val caller = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "cal@example.com")

        fun namespace(
            name: String,
            externalId: String? = null,
        ) = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = name, externalId = externalId)

        val current = Namespace(metadata = EntityMetadata(id = namespaceId), name = "Finance")
        val newCase = Case(namespaceId = namespaceId, title = "Continued: Billing", continuedFromCaseId = currentCaseId)

        fun context(
            user: UUID? = caller.id,
            case: UUID? = currentCaseId,
            toolRequestId: String? = null,
        ) = ToolContext(
            namespaceId = namespaceId,
            userId = user,
            userExternalId = null,
            caseEvents = emptyList(),
            toolRequestId = toolRequestId,
            runCaseId = case,
        )

        class Fixture(
            readable: List<Namespace> = listOf(current),
            handoff: Boolean = false,
        ) {
            val continuationService =
                mockk<CaseContinuationService> {
                    every { isAnsweringHandoff(any()) } returns handoff
                    every { readableNamespaces(any()) } returns readable
                    every { continueCase(any(), any(), any(), any(), any()) } returns ContinuedCase(newCase, created = true, copiedFiles = 0)
                }
            val userService = mockk<UserService> { every { findById(caller.id) } returns caller }
            val tool = ContinueInNewCaseTool(null, continuationService, userService)
        }

        "is named ContinueInNewCase, prefixed by the integration config name when there is one" {
            val f = Fixture()

            f.tool.name shouldBe "ContinueInNewCase"
            ContinueInNewCaseTool("CASE", f.continuationService, f.userService).name shouldBe "CASE__ContinueInNewCase"
            ContinueInNewCaseTool.buildToolName("CASE") shouldBe "CASE__ContinueInNewCase"
        }

        "the description tells when to use it, and what the new case receives" {
            val description = Fixture().tool.description

            description shouldContain "QueryUser"
            description shouldContain "CompactContext"
            description shouldContain "transcript.md"
            description shouldContain "agentos://case/<uuid>"
        }

        // -------------------------------------------------------------------------
        // Context
        // -------------------------------------------------------------------------

        "a run without a user is MISSING_USER_CONTEXT, and nothing is called" {
            val f = Fixture()

            val result = f.tool.execute(ContinueInNewCaseTool.Input(), context(user = null))

            result.success shouldBe false
            result.errorType shouldBe "MISSING_USER_CONTEXT"
            verify(exactly = 0) { f.continuationService.continueCase(any(), any(), any(), any(), any()) }
        }

        "a run without a current case is MISSING_CASE_CONTEXT, and nothing is called" {
            val f = Fixture()

            val result = f.tool.execute(ContinueInNewCaseTool.Input(), context(case = null))

            result.success shouldBe false
            result.errorType shouldBe "MISSING_CASE_CONTEXT"
            verify(exactly = 0) { f.continuationService.continueCase(any(), any(), any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // The target namespace
        // -------------------------------------------------------------------------

        "without targetNamespace the case is continued in the current namespace, from the current case" {
            val f = Fixture()

            val result = f.tool.execute(null, context())

            result.success shouldBe true
            verify(exactly = 1) { f.continuationService.continueCase(currentCaseId, namespaceId, null, false, caller) }
            result.output shouldContain "agentos://case/${newCase.id}"
            result.output shouldContain "Finance"
            val structured = result.structuredOutput!!
            structured["caseId"].asText() shouldBe newCase.id.toString()
            structured["reference"].asText() shouldBe "agentos://case/${newCase.id}"
            structured["title"].asText() shouldBe "Continued: Billing"
            structured["namespaceId"].asText() shouldBe namespaceId.toString()
            structured["namespaceName"].asText() shouldBe "Finance"
            structured["copiedFiles"].asInt() shouldBe 0
            structured["created"].asBoolean() shouldBe true
            structured["projectId"].isNull shouldBe true
            result.output shouldNotContain "project"
        }

        "a case continued in a project gives the project of the new case, in the text and the structured output" {
            val f = Fixture()
            val projectId = UUID.randomUUID()
            every { f.continuationService.continueCase(any(), any(), any(), any(), any()) } returns
                ContinuedCase(newCase.copy(projectId = projectId), created = true, copiedFiles = 0)

            val result = f.tool.execute(null, context())

            result.output shouldContain "project $projectId"
            result.structuredOutput!!["projectId"].asText() shouldBe projectId.toString()
        }

        "the output schema offers projectId without requiring it, and the description says a project case stays in its project" {
            val f = Fixture()

            ContinueInNewCaseTool.OUTPUT_SCHEMA["properties"].has("projectId") shouldBe true
            ("projectId" in ContinueInNewCaseTool.OUTPUT_SCHEMA["required"].values().map { it.asText() }) shouldBe false
            f.tool.description shouldContain "stays in its project"
        }

        "a blank targetNamespace is the current namespace" {
            val f = Fixture()

            f.tool.execute(ContinueInNewCaseTool.Input(targetNamespace = "  "), context()).success shouldBe true

            verify(exactly = 1) { f.continuationService.continueCase(currentCaseId, namespaceId, null, false, caller) }
        }

        "a targetNamespace that is a UUID is passed as is" {
            val f = Fixture()
            val other = UUID.randomUUID()

            f.tool.execute(ContinueInNewCaseTool.Input(targetNamespace = " $other "), context()).success shouldBe true

            verify(exactly = 1) { f.continuationService.continueCase(currentCaseId, other, null, false, caller) }
        }

        "a targetNamespace that is a name is resolved among the readable namespaces, ignoring the case and the spaces" {
            val hr = namespace("HR Team")
            val f = Fixture(readable = listOf(current, hr))

            f.tool.execute(ContinueInNewCaseTool.Input(targetNamespace = "  hr team "), context()).success shouldBe true

            verify(exactly = 1) { f.continuationService.continueCase(currentCaseId, hr.id, null, false, caller) }
        }

        "an unknown name is NAMESPACE_NOT_FOUND, lists the possible targets with the personal one flagged, and creates nothing" {
            val personal = namespace("cal", externalId = PersonalNamespaceProvisioner.namespaceExternalId(caller.externalId))
            val hr = namespace("HR")
            val f = Fixture(readable = listOf(hr, personal))

            val result = f.tool.execute(ContinueInNewCaseTool.Input(targetNamespace = "Nowhere"), context())

            result.success shouldBe false
            result.errorType shouldBe "NAMESPACE_NOT_FOUND"
            result.output shouldContain "Nowhere"
            result.output shouldContain "HR (${hr.id})"
            result.output shouldContain "cal (${personal.id}, personal)"
            result.output shouldNotContain "HR (${hr.id}, personal)"
            verify(exactly = 0) { f.continuationService.continueCase(any(), any(), any(), any(), any()) }
        }

        "an ambiguous name is NAMESPACE_NOT_FOUND and gives the ids of the candidates" {
            val first = namespace("Ops")
            val second = namespace("ops")
            val f = Fixture(readable = listOf(first, second))

            val result = f.tool.execute(ContinueInNewCaseTool.Input(targetNamespace = "OPS"), context())

            result.errorType shouldBe "NAMESPACE_NOT_FOUND"
            result.output shouldContain "Several namespaces"
            result.output shouldContain first.id.toString()
            result.output shouldContain second.id.toString()
            verify(exactly = 0) { f.continuationService.continueCase(any(), any(), any(), any(), any()) }
        }

        "more than 50 readable namespaces are listed up to 50, then counted" {
            val many = (1..53).map { namespace("ns-${it.toString().padStart(2, '0')}") }
            val f = Fixture(readable = many)

            val result = f.tool.execute(ContinueInNewCaseTool.Input(targetNamespace = "nope"), context())

            result.errorType shouldBe "NAMESPACE_NOT_FOUND"
            result.output shouldContain "ns-50 ("
            result.output shouldNotContain "ns-51 ("
            result.output shouldContain "and 3 more"
        }

        // -------------------------------------------------------------------------
        // includeFiles
        // -------------------------------------------------------------------------

        "includeFiles true is passed on, and the copied files are reported" {
            val f = Fixture()
            every { f.continuationService.continueCase(any(), any(), any(), true, any()) } returns
                ContinuedCase(newCase, created = true, copiedFiles = 3)

            val result = f.tool.execute(ContinueInNewCaseTool.Input(includeFiles = true), context())

            result.success shouldBe true
            result.output shouldContain "3 file(s) copied"
            result.structuredOutput!!["copiedFiles"].asInt() shouldBe 3
        }

        "includeFiles absent or false is passed as false" {
            val f = Fixture()

            f.tool.execute(ContinueInNewCaseTool.Input(), context())
            f.tool.execute(ContinueInNewCaseTool.Input(includeFiles = false), context())

            verify(exactly = 2) { f.continuationService.continueCase(any(), any(), any(), false, any()) }
            verify(exactly = 0) { f.continuationService.continueCase(any(), any(), any(), true, any()) }
        }

        // -------------------------------------------------------------------------
        // Refusals of the service
        // -------------------------------------------------------------------------

        "an AccessDeniedException is FORBIDDEN, with its message" {
            val f = Fixture()
            every { f.continuationService.continueCase(any(), any(), any(), any(), any()) } throws
                AccessDeniedException("No write access to the case $currentCaseId")

            val result = f.tool.execute(ContinueInNewCaseTool.Input(), context())

            result.success shouldBe false
            result.errorType shouldBe "FORBIDDEN"
            result.output shouldContain "No write access"
        }

        "a ResourceNotFoundException is NAMESPACE_NOT_FOUND, with the possible targets" {
            val hr = namespace("HR")
            val f = Fixture(readable = listOf(hr))
            val unknown = UUID.randomUUID()
            every { f.continuationService.continueCase(any(), any(), any(), any(), any()) } throws
                ResourceNotFoundException("Namespace not found: $unknown")

            val result = f.tool.execute(ContinueInNewCaseTool.Input(targetNamespace = unknown.toString()), context())

            result.errorType shouldBe "NAMESPACE_NOT_FOUND"
            result.output shouldContain "Namespace not found: $unknown"
            result.output shouldContain "HR (${hr.id})"
        }

        "the files-unavailable conflict is FILES_UNAVAILABLE" {
            val f = Fixture()
            every { f.continuationService.continueCase(any(), any(), any(), any(), any()) } throws
                ConflictException(CaseContinuationService.FILES_UNAVAILABLE_MESSAGE)

            val result = f.tool.execute(ContinueInNewCaseTool.Input(includeFiles = true), context())

            result.errorType shouldBe "FILES_UNAVAILABLE"
            result.output shouldBe CaseContinuationService.FILES_UNAVAILABLE_MESSAGE
        }

        "any other conflict is CONFLICT" {
            val f = Fixture()
            every { f.continuationService.continueCase(any(), any(), any(), any(), any()) } throws
                ConflictException("Case id already in use: ${UUID.randomUUID()}")

            val result = f.tool.execute(ContinueInNewCaseTool.Input(), context())

            result.errorType shouldBe "CONFLICT"
            result.output shouldContain "Case id already in use"
        }

        "files above the limit are FILES_TOO_LARGE" {
            val f = Fixture()
            every { f.continuationService.continueCase(any(), any(), any(), any(), any()) } throws
                UnprocessableEntityException("The files of this case total 51 MB, above the 50 MB limit. Continue without copying the files.")

            val result = f.tool.execute(ContinueInNewCaseTool.Input(includeFiles = true), context())

            result.errorType shouldBe "FILES_TOO_LARGE"
            result.output shouldContain "Continue without copying the files"
        }

        "any other failure is not caught" {
            val f = Fixture()
            every { f.continuationService.continueCase(any(), any(), any(), any(), any()) } throws IllegalStateException("boom")

            shouldThrow<IllegalStateException> { f.tool.execute(ContinueInNewCaseTool.Input(), context()) }.message shouldBe "boom"
        }

        // -------------------------------------------------------------------------
        // Idempotence
        // -------------------------------------------------------------------------

        "the same case and tool request give the same requested case id, another tool request another one" {
            val f = Fixture()
            val ids = mutableListOf<UUID?>()
            every { f.continuationService.continueCase(any(), any(), any(), any(), any()) } answers {
                ids += arg<UUID?>(2)
                ContinuedCase(newCase, created = true)
            }

            f.tool.execute(ContinueInNewCaseTool.Input(), context(toolRequestId = "call-1"))
            f.tool.execute(ContinueInNewCaseTool.Input(), context(toolRequestId = "call-1"))
            f.tool.execute(ContinueInNewCaseTool.Input(), context(toolRequestId = "call-2"))

            ids[0] shouldNotBe null
            ids[0] shouldBe UUID.nameUUIDFromBytes("$currentCaseId:call-1".toByteArray(Charsets.UTF_8))
            ids[1] shouldBe ids[0]
            ids[2] shouldNotBe ids[0]
        }

        "without a tool request there is no requested case id" {
            val f = Fixture()

            f.tool.execute(ContinueInNewCaseTool.Input(), context(toolRequestId = null))

            verify(exactly = 1) { f.continuationService.continueCase(currentCaseId, namespaceId, null, false, caller) }
        }

        "a replay that finds the case already created says so" {
            val f = Fixture()
            every { f.continuationService.continueCase(any(), any(), any(), any(), any()) } returns
                ContinuedCase(newCase, created = false)

            val result = f.tool.execute(ContinueInNewCaseTool.Input(), context(toolRequestId = "call-1"))

            result.success shouldBe true
            result.output shouldContain "Already continued in agentos://case/${newCase.id}"
            result.structuredOutput!!["created"].asBoolean() shouldBe false
        }

        // -------------------------------------------------------------------------
        // Depth guard
        // -------------------------------------------------------------------------

        "the turn answering a handoff cannot continue again: CONTINUE_DEPTH_EXCEEDED, and nothing is created" {
            val f = Fixture(handoff = true)

            val result = f.tool.execute(ContinueInNewCaseTool.Input(), context())

            result.success shouldBe false
            result.errorType shouldBe "CONTINUE_DEPTH_EXCEEDED"
            verify(exactly = 1) { f.continuationService.isAnsweringHandoff(currentCaseId) }
            verify(exactly = 0) { f.continuationService.continueCase(any(), any(), any(), any(), any()) }
        }

        "the output schema declares what the tool returns" {
            val properties = ContinueInNewCaseTool.OUTPUT_SCHEMA["properties"].propertyNames().asSequence().toList()

            properties shouldBe
                listOf("caseId", "reference", "title", "namespaceId", "namespaceName", "projectId", "copiedFiles", "created")
        }
    })
