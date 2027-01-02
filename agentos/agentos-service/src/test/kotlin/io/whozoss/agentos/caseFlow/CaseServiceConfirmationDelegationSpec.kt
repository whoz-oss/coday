package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentConfigProperties
import io.whozoss.agentos.agent.AgentService
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseEventServiceImpl
import io.whozoss.agentos.caseEvent.InMemoryCaseEventRepository
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.confirmation.ConfirmationAuthority
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ForbiddenException
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.prompt.PromptService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.agent.Agent
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegation
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegationMode.ALLOW
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegationMode.DISALLOW
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegationMode.PER_CASE
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.usage.InMemoryUsageRecordRepository
import io.whozoss.agentos.usage.UsageRecordServiceImpl
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.test.StandardTestDispatcher
import java.util.UUID

/**
 * Who may answer a tool confirmation, through the real [CaseServiceImpl.addMessage] and the real
 * [ConfirmationAuthority]: the refusal (403, naming the setting), the acceptance by the principal, and the validation
 * of the case setting against the namespace list.
 */
class CaseServiceConfirmationDelegationSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val alice = UUID.randomUUID()
        val admin = UUID.randomUUID()
        val aliceActor = Actor(alice.toString(), "Alice", ActorRole.USER)
        val adminActor = Actor(admin.toString(), "Admin", ActorRole.USER)
        val agentName = "helper"

        fun user(id: UUID) = User(metadata = EntityMetadata(id = id), externalId = "ext-$id", email = "$id@example.com")

        class Fixture(
            namespaceDelegation: ConfirmationDelegation?,
        ) {
            val events = CaseEventServiceImpl(InMemoryCaseEventRepository())
            val namespace =
                Namespace(
                    metadata = EntityMetadata(id = namespaceId),
                    name = "ns",
                    defaultAgentName = agentName,
                    confirmationDelegation = namespaceDelegation,
                )
            val agent =
                mockk<Agent> {
                    every { metadata } returns EntityMetadata(id = UUID.nameUUIDFromBytes(agentName.toByteArray()))
                    every { name } returns agentName
                    every { id } returns UUID.nameUUIDFromBytes(agentName.toByteArray())
                    every { llmProvider } returns "p"
                    every { llmModel } returns "m"
                    every { run(any<List<CaseEvent>>(), any()) } answers {
                        val caseId = firstArg<List<CaseEvent>>().first().caseId
                        flow {
                            emit(
                                AgentFinishedEvent(
                                    namespaceId = namespaceId,
                                    caseId = caseId,
                                    agentId = UUID.nameUUIDFromBytes(agentName.toByteArray()),
                                    agentName = agentName,
                                ),
                            )
                        }
                    }
                }
            val permissions =
                mockk<PermissionService>(relaxed = true) {
                    every { hasPermission(any(), EntityType.CASE, any(), Action.WRITE) } answers {
                        firstArg<String>() in setOf(alice.toString(), admin.toString())
                    }
                }
            val namespaceService =
                mockk<NamespaceService> {
                    every { findById(namespaceId) } returns namespace
                    every { resolveRunCostThreshold(any()) } returns null
                }
            val service =
                CaseServiceImpl(
                    agentService =
                        mockk<AgentService> {
                            every { resolveAgentName(any(), any(), any()) } returns agentName
                            coEvery { findAgentByName(agentName, any(), any()) } returns agent
                        },
                    agentConfigService =
                        mockk<AgentConfigService> {
                            every { findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) } answers {
                                listOf(AgentConfig(namespaceId = firstArg(), name = agentName))
                            }
                        },
                    agentConfigProperties = AgentConfigProperties(),
                    caseRepository = InMemoryCaseRepository(),
                    caseEventService = events,
                    userService =
                        mockk<UserService> {
                            every { findById(alice) } returns user(alice)
                            every { findById(admin) } returns user(admin)
                        },
                    namespaceService = namespaceService,
                    caseConfig = CaseConfigProperties(),
                    permissionService = permissions,
                    promptService = mockk<PromptService>(relaxed = true),
                    caseNamingService = mockk(relaxed = true),
                    limitsConfig = LimitsConfigProperties(),
                    usageRecordService = UsageRecordServiceImpl(InMemoryUsageRecordRepository()),
                    caseListUpdateBroadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true),
                    coroutineContext = StandardTestDispatcher(),
                    confirmationAuthority = ConfirmationAuthority(CaseConfigProperties(), permissions),
                )

            val case = service.create(Case(namespaceId = namespaceId))

            /** A confirmation Alice's run is waiting on, as the run stores it. */
            fun askConfirmation(
                tool: String = "GITHUB__push",
                personal: Boolean = false,
            ): PendingConfirmationEvent {
                val pending =
                    PendingConfirmationEvent(
                        namespaceId = namespaceId,
                        caseId = case.id,
                        toolRequestId = "req-1",
                        toolName = tool,
                        inputJson = "{}",
                        principalUserId = alice,
                        personalCredential = personal,
                    )
                events.create(pending)
                service.getCaseRuntime(case.id).pushEvents(listOf(pending))
                return pending
            }

            fun answer(
                actor: Actor,
                text: String = "yes",
            ) = service.addMessage(case.id, actor, listOf(MessageContent.Text(text)))

            fun messages() = events.findByParent(case.id).filterIsInstance<MessageEvent>()
        }

        "another member answering at DISALLOW gets a 403 that names the setting, and nothing is written" {
            val f = Fixture(ConfirmationDelegation(DISALLOW))
            f.askConfirmation()
            val before = f.messages().size

            val error = shouldThrow<ForbiddenException> { f.answer(adminActor) }

            error.message.orEmpty() shouldContain "confirmationDelegation"
            f.messages().size shouldBe before
        }

        "the principal can answer at DISALLOW" {
            val f = Fixture(ConfirmationDelegation(DISALLOW))
            f.askConfirmation()

            f.answer(aliceActor)

            f.messages().map { it.actor.id } shouldContain alice.toString()
        }

        "an admin's answer is accepted when the namespace allows it, and the run keeps acting for the principal" {
            val f = Fixture(ConfirmationDelegation(ALLOW, listOf("GITHUB__*")))
            f.askConfirmation("GITHUB__push")

            f.answer(adminActor)

            val reply = f.messages().last { it.actor.id == admin.toString() }
            reply.actingUserId shouldBe alice
        }

        "the principal's own answer records no substitute identity" {
            val f = Fixture(ConfirmationDelegation(ALLOW))
            f.askConfirmation()

            f.answer(aliceActor)

            f.messages().last { it.actor.id == alice.toString() }.actingUserId.shouldBeNull()
        }

        "a setting change applies to a confirmation that is already pending" {
            val f = Fixture(ConfirmationDelegation(DISALLOW))
            f.askConfirmation()
            shouldThrow<ForbiddenException> { f.answer(adminActor) }

            // The administrator of the namespace turns delegation on while the confirmation is still pending.
            every { f.namespaceService.findById(namespaceId) } returns
                f.namespace.copy(confirmationDelegation = ConfirmationDelegation(ALLOW))

            f.answer(adminActor)

            f.messages().any { it.actor.id == admin.toString() } shouldBe true
        }

        "a personal-account tool is refused to an admin under a wildcard, and accepted when named exactly" {
            val wildcard = Fixture(ConfirmationDelegation(ALLOW, listOf("GOOGLE__*")))
            wildcard.askConfirmation("GOOGLE__gmail_draft_create", personal = true)
            shouldThrow<ForbiddenException> { wildcard.answer(adminActor) }

            val exact = Fixture(ConfirmationDelegation(ALLOW, listOf("GOOGLE__gmail_draft_create")))
            exact.askConfirmation("GOOGLE__gmail_draft_create", personal = true)
            exact.answer(adminActor)
            exact.messages().any { it.actor.id == admin.toString() } shouldBe true
        }

        "a confirmation recorded before principals existed reads the principal from the history" {
            val f = Fixture(ConfirmationDelegation(DISALLOW))
            // Created in this order: the log is chronological, and the message that started the turn comes first.
            val started =
                MessageEvent(namespaceId = namespaceId, caseId = f.case.id, actor = aliceActor, content = listOf(MessageContent.Text("do it")))
            val legacy =
                PendingConfirmationEvent(
                    namespaceId = namespaceId,
                    caseId = f.case.id,
                    toolRequestId = "old",
                    toolName = "GITHUB__push",
                    inputJson = "{}",
                )
            f.events.create(started)
            f.events.create(legacy)
            f.service.getCaseRuntime(f.case.id).pushEvents(listOf(started, legacy))

            shouldThrow<ForbiddenException> { f.answer(adminActor) }
            f.answer(aliceActor)
        }

        "a message with no pending confirmation is never refused by the delegation rule" {
            val f = Fixture(ConfirmationDelegation(DISALLOW))

            f.answer(adminActor, "just a message")

            f.messages().any { it.actor.id == admin.toString() } shouldBe true
        }

        "PER_CASE: widening the namespace list is a 400, narrowing is accepted" {
            val f = Fixture(ConfirmationDelegation(PER_CASE, listOf("GITHUB__*")))

            shouldThrow<BadRequestException> {
                f.service.setConfirmationDelegation(f.case.id, ConfirmationDelegation(ALLOW, listOf("FILES__remove")))
            }
            shouldThrow<BadRequestException> {
                f.service.setConfirmationDelegation(f.case.id, ConfirmationDelegation(ALLOW))
            }
            val narrowed = f.service.setConfirmationDelegation(f.case.id, ConfirmationDelegation(ALLOW, listOf("GITHUB__push")))

            narrowed.confirmationDelegation.shouldNotBeNull().allowedTools shouldContainExactly listOf("GITHUB__push")
        }

        "PER_CASE: a case that allows lets an admin answer, and a case that disallows does not" {
            val f = Fixture(ConfirmationDelegation(PER_CASE))
            f.askConfirmation()
            shouldThrow<ForbiddenException> { f.answer(adminActor) }

            f.service.setConfirmationDelegation(f.case.id, ConfirmationDelegation(ALLOW))
            f.answer(adminActor)

            f.messages().any { it.actor.id == admin.toString() } shouldBe true
        }

        "PER_CASE: a change of the case setting applies to a confirmation already pending" {
            val f = Fixture(ConfirmationDelegation(PER_CASE))
            f.askConfirmation()
            f.service.setConfirmationDelegation(f.case.id, ConfirmationDelegation(ALLOW))
            f.answer(adminActor)
            val answered = f.messages().count { it.actor.id == admin.toString() }

            f.service.setConfirmationDelegation(f.case.id, ConfirmationDelegation(DISALLOW))
            f.askConfirmation()

            shouldThrow<ForbiddenException> { f.answer(adminActor) }
            f.messages().count { it.actor.id == admin.toString() } shouldBe answered
        }

        "a case setting can be removed" {
            val f = Fixture(ConfirmationDelegation(PER_CASE))
            f.service.setConfirmationDelegation(f.case.id, ConfirmationDelegation(ALLOW))

            f.service.setConfirmationDelegation(f.case.id, null).confirmationDelegation.shouldBeNull()
        }
    })
