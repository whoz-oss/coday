package io.whozoss.agentos.casePlugin

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.agent.AgentInterrupt
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.sdk.api.membership.MemberItem
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionType
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.tool.ToolContext
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

/**
 * Unit tests for [ShareCaseTool]: input validation, the target case, the hand-off to [CaseSharingService] and the
 * output. The sharing rules themselves are in [CaseSharingServiceUnitSpec].
 */
class ShareCaseToolUnitSpec :
    StringSpec({

        val mapper = jacksonObjectMapper()
        val namespaceId: UUID = UUID.randomUUID()
        val currentCaseId: UUID = UUID.randomUUID()
        val userId: UUID = UUID.randomUUID()
        val aliceId: UUID = UUID.randomUUID()

        fun caseEvents(): List<CaseEvent> = listOf(WarnEvent(namespaceId = namespaceId, caseId = currentCaseId, message = "x"))

        fun context(
            user: UUID? = userId,
            events: List<CaseEvent> = caseEvents(),
        ) = ToolContext(namespaceId = namespaceId, userId = user, userExternalId = "ext", caseEvents = events)

        val alice =
            MemberItem(id = aliceId, externalId = "alice@example.com", email = "alice@example.com", role = "MEMBER")

        fun service(members: List<MemberItem> = listOf(alice)) = mockk<CaseSharingService> { every { share(any()) } returns members }

        fun tool(
            sharing: CaseSharingService = service(),
            configName: String? = null,
        ) = ShareCaseTool(configName, sharing)

        fun member(
            externalId: String? = "alice@example.com",
            userId: String? = null,
            role: String? = null,
        ) = ShareCaseTool.Member(userId = userId, externalId = externalId, role = role)

        "is named ShareCase, prefixed by the integration config name when there is one" {
            tool().name shouldBe "ShareCase"
            tool(configName = "CASE").name shouldBe "CASE__ShareCase"
            ShareCaseTool.buildToolName("CASE") shouldBe "CASE__ShareCase"
        }

        // -------------------------------------------------------------------------
        // Input validation
        // -------------------------------------------------------------------------

        "a run without a user is MISSING_USER_CONTEXT, and nothing is shared" {
            val sharing = service()

            val result = tool(sharing).execute(ShareCaseTool.Input(members = listOf(member())), context(user = null))

            result.success shouldBe false
            result.errorType shouldBe "MISSING_USER_CONTEXT"
            verify(exactly = 0) { sharing.share(any()) }
        }

        "null input, null members and empty members are MISSING_INPUT" {
            val sharing = service()
            val t = tool(sharing)

            t.execute(null, context()).errorType shouldBe "MISSING_INPUT"
            t.execute(ShareCaseTool.Input(members = null), context()).errorType shouldBe "MISSING_INPUT"
            t.execute(ShareCaseTool.Input(members = emptyList()), context()).errorType shouldBe "MISSING_INPUT"
            verify(exactly = 0) { sharing.share(any()) }
        }

        "a member with neither userId nor externalId, blank counting as absent, is INVALID_INPUT" {
            val sharing = service()
            val t = tool(sharing)

            t
                .execute(
                    ShareCaseTool.Input(members = listOf(member(externalId = null))),
                    context(),
                ).errorType shouldBe "INVALID_INPUT"
            t
                .execute(
                    ShareCaseTool.Input(members = listOf(member(externalId = "  "))),
                    context(),
                ).errorType shouldBe "INVALID_INPUT"
            verify(exactly = 0) { sharing.share(any()) }
        }

        "a member with both userId and externalId is INVALID_INPUT" {
            val sharing = service()

            val result =
                tool(sharing).execute(
                    ShareCaseTool.Input(members = listOf(member(externalId = "a@b.c", userId = aliceId.toString()))),
                    context(),
                )

            result.errorType shouldBe "INVALID_INPUT"
            verify(exactly = 0) { sharing.share(any()) }
        }

        "a userId that is not a UUID is INVALID_INPUT" {
            val result =
                tool().execute(
                    ShareCaseTool.Input(members = listOf(member(externalId = null, userId = "nope"))),
                    context(),
                )

            result.errorType shouldBe "INVALID_INPUT"
        }

        "a role other than MEMBER or ADMIN is INVALID_INPUT, and one bad member refuses the whole call" {
            val sharing = service()

            val result =
                tool(sharing).execute(
                    ShareCaseTool.Input(members = listOf(member(), member(externalId = "b@b.c", role = "OWNER"))),
                    context(),
                )

            result.errorType shouldBe "INVALID_INPUT"
            verify(exactly = 0) { sharing.share(any()) }
        }

        "a caseId that is not a UUID is INVALID_INPUT" {
            val result = tool().execute(ShareCaseTool.Input(caseId = "nope", members = listOf(member())), context())

            result.errorType shouldBe "INVALID_INPUT"
        }

        "without a caseId and without case events, it is MISSING_CASE_CONTEXT" {
            val sharing = service()

            val result =
                tool(sharing).execute(ShareCaseTool.Input(members = listOf(member())), context(events = emptyList()))

            result.errorType shouldBe "MISSING_CASE_CONTEXT"
            verify(exactly = 0) { sharing.share(any()) }
        }

        // -------------------------------------------------------------------------
        // Hand-off
        // -------------------------------------------------------------------------

        "without a caseId, the case shared is the one the tool runs in" {
            val request = slot<CaseShareRequest>()
            val sharing = mockk<CaseSharingService> { every { share(capture(request)) } returns listOf(alice) }

            tool(sharing).execute(ShareCaseTool.Input(members = listOf(member())), context())

            request.captured.caseId shouldBe currentCaseId
        }

        "the case the tool runs in is handed to the service as runCaseId, even when another case is shared" {
            val request = slot<CaseShareRequest>()
            val sharing = mockk<CaseSharingService> { every { share(capture(request)) } returns listOf(alice) }
            val other = UUID.randomUUID()

            tool(sharing).execute(ShareCaseTool.Input(caseId = other.toString(), members = listOf(member())), context())

            request.captured.caseId shouldBe other
            request.captured.runCaseId shouldBe currentCaseId
        }

        "an explicit caseId wins over the current case" {
            val request = slot<CaseShareRequest>()
            val sharing = mockk<CaseSharingService> { every { share(capture(request)) } returns listOf(alice) }
            val other = UUID.randomUUID()

            tool(sharing).execute(ShareCaseTool.Input(caseId = other.toString(), members = listOf(member())), context())

            request.captured.caseId shouldBe other
        }

        "an explicit caseId needs no case events" {
            val request = slot<CaseShareRequest>()
            val sharing = mockk<CaseSharingService> { every { share(capture(request)) } returns listOf(alice) }
            val other = UUID.randomUUID()

            val result =
                tool(sharing).execute(
                    ShareCaseTool.Input(caseId = other.toString(), members = listOf(member())),
                    context(events = emptyList()),
                )

            result.success shouldBe true
            request.captured.caseId shouldBe other
        }

        "identity and namespace come from the ToolContext, never from the LLM's JSON" {
            val request = slot<CaseShareRequest>()
            val sharing = mockk<CaseSharingService> { every { share(capture(request)) } returns listOf(alice) }

            val result =
                tool(sharing).executeWithJson(
                    """{"members": [{"externalId": "alice@example.com"}], "callerUserId": "forged", "namespaceId": "forged"}""",
                    context(),
                )

            result.success shouldBe true
            request.captured.callerUserId shouldBe userId
            request.captured.callerNamespaceId shouldBe namespaceId
        }

        "the role defaults to MEMBER, is read in any casing, and the designation is handed over as given" {
            val request = slot<CaseShareRequest>()
            val sharing = mockk<CaseSharingService> { every { share(capture(request)) } returns listOf(alice) }

            tool(sharing).execute(
                ShareCaseTool.Input(
                    members =
                        listOf(
                            member(externalId = "a@b.c"),
                            member(externalId = null, userId = aliceId.toString(), role = "admin"),
                            member(externalId = "c@b.c", role = "Member"),
                        ),
                ),
                context(),
            )

            request.captured.members shouldBe
                listOf(
                    CaseShareEntry(userId = null, externalId = "a@b.c", role = PermissionRelation.MEMBER),
                    CaseShareEntry(userId = aliceId, externalId = null, role = PermissionRelation.ADMIN),
                    CaseShareEntry(userId = null, externalId = "c@b.c", role = PermissionRelation.MEMBER),
                )
        }

        // -------------------------------------------------------------------------
        // Output and refusals
        // -------------------------------------------------------------------------

        "the output summarises the members, and the structured output is the array of MemberItem" {
            val bob =
                MemberItem(
                    id = UUID.randomUUID(),
                    externalId = "bob@example.com",
                    email = "bob@example.com",
                    role = "ADMIN",
                )
            val result =
                tool(service(listOf(alice, bob))).execute(ShareCaseTool.Input(members = listOf(member())), context())

            result.success shouldBe true
            result.output shouldContain currentCaseId.toString()
            result.output shouldContain "2 user(s)"
            result.output shouldContain "alice@example.com (MEMBER)"
            result.output shouldContain "bob@example.com (ADMIN)"
            val structured = result.structuredOutput!!
            structured.isArray shouldBe true
            structured.size() shouldBe 2
            mapper.treeToValue(structured[0], MemberItem::class.java) shouldBe alice
        }

        "the output schema is an array of members" {
            val schema = tool().outputSchema()!!

            schema["type"].asText() shouldBe "array"
            schema["items"]["properties"].propertyNames().toList() shouldBe
                listOf("id", "externalId", "email", "firstname", "lastname", "role", "guest")
        }

        "every refusal reason reaches the LLM as its errorType, with the message of the service" {
            CaseShareRefusal.entries.forEach { reason ->
                val sharing =
                    mockk<CaseSharingService> { every { share(any()) } throws CaseShareRefusedException(reason, "No.") }

                val result = tool(sharing).execute(ShareCaseTool.Input(members = listOf(member())), context())

                result.success shouldBe false
                result.errorType shouldBe reason.name
                result.output shouldBe "No."
                result.structuredOutput shouldBe null
            }
        }

        "a failure of the service is not caught by the tool: it is left to the agent layer" {
            val sharing =
                mockk<CaseSharingService> { every { share(any()) } throws IllegalStateException("Neo4j unavailable") }

            shouldThrow<IllegalStateException> {
                tool(sharing).execute(ShareCaseTool.Input(members = listOf(member())), context())
            }
        }

        // -------------------------------------------------------------------------
        // Guest confirmation
        // -------------------------------------------------------------------------

        "a share that needs the confirmation of the requester suspends the run on a SINGLE_CHOICE question to them" {
            val proposal =
                CaseGuestShareProposal(
                    questionId = UUID.randomUUID(),
                    caseId = currentCaseId,
                    askedInCaseId = currentCaseId,
                    callerUserId = userId,
                    entries = listOf(CaseGuestShareEntry(aliceId, "MEMBER")),
                    guestUserIds = listOf(aliceId),
                    createdAtEpochMillis = 42L,
                )
            val sharing =
                mockk<CaseSharingService> {
                    every { share(any()) } throws CaseGuestConfirmationRequiredException(proposal, "Share it with Alice?")
                }

            val interrupt =
                shouldThrow<AgentInterrupt.AwaitAnswer> {
                    tool(sharing).execute(ShareCaseTool.Input(members = listOf(member())), context())
                }

            interrupt.question shouldBe "Share it with Alice?"
            interrupt.options shouldBe listOf("Share with guest", "Cancel")
            interrupt.questionType shouldBe QuestionType.SINGLE_CHOICE
            interrupt.userId shouldBe userId
            interrupt.questionId shouldBe proposal.questionId
            val structured = interrupt.structuredOutput!!
            structured["schema"].asText() shouldBe GUEST_SHARE_SCHEMA
            mapper.treeToValue(structured, CaseGuestShareProposal::class.java) shouldBe proposal
        }

        // -------------------------------------------------------------------------
        // Schema
        // -------------------------------------------------------------------------

        "the input schema requires members, and declares caseId and the member fields" {
            val schema = mapper.readTree(tool().inputSchema)

            // Jackson 3: JsonNode has its own map(Function) member, which wins over Iterable.map.
            schema["required"].toList().map { it.asString() } shouldBe listOf("members")
            schema["properties"].propertyNames().toList() shouldBe listOf("caseId", "members")
            schema["properties"]["members"]["items"]["properties"].propertyNames().toList() shouldBe
                listOf("userId", "externalId", "role")
        }

        "the description says it never removes anyone and ignores the current user" {
            tool().description shouldContain "never removes anyone"
            tool().description shouldContain "ignores the current user"
        }

        "the description tells the LLM how the guest warning works" {
            tool().description shouldContain "Share with guest"
            tool().description shouldContain "Cancel"
            tool().description shouldContain "call ShareCase again with exactly the same members"
        }
    })
