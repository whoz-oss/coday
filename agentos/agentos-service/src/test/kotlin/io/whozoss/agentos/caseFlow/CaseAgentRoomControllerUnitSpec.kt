package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigService
import io.whozoss.agentos.caseEvent.CaseHandRaiseRegistry
import io.whozoss.agentos.caseEvent.HandRaise
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.case.CaseHandRaiseItem
import io.whozoss.agentos.sdk.api.case.CaseInvitedAgentItem
import io.whozoss.agentos.sdk.api.case.UpdateCaseAgentsRequest
import io.whozoss.agentos.sdk.api.case.YieldFloorRequest
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.UUID

/** The controller checks, delegates and keeps the registry in step: what the observer decides is its own spec. */
class CaseAgentRoomControllerUnitSpec :
    StringSpec({
        val caseId = UUID.randomUUID()
        val namespaceId = UUID.randomUUID()
        val caller =
            User(
                metadata = EntityMetadata(id = UUID.randomUUID()),
                externalId = "ben@example.com",
                email = "ben@example.com",
                firstname = "Benjamin",
                lastname = "Valdes",
            )
        val t0 = Instant.parse("2026-01-01T10:00:00Z")

        fun config(
            name: String,
            description: String? = "Specialist of $name",
        ) = AgentConfig(namespaceId = namespaceId, name = name, description = description, enabled = true)

        class Fixture(
            invited: List<String> = emptyList(),
            available: List<AgentConfig> = listOf(config("qa"), config("architect"), config("security")),
            guest: Boolean = false,
        ) {
            val registry = CaseHandRaiseRegistry()
            val observer: CaseRoomObserverService = mockk(relaxed = true)
            val caseService: CaseService = mockk()
            val agentConfigService: AgentConfigService = mockk()
            private val case = Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId, invitedAgentNames = invited)

            init {
                every { caseService.getById(caseId) } returns case
                every { caseService.setInvitedAgents(caseId, any()) } answers { case.copy(invitedAgentNames = secondArg()) }
                every { caseService.yieldFloorToAgent(any(), any(), any(), any(), any()) } just Runs
                // Same rule as the real service: a prefix of the name, whatever its case.
                every { agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(namespaceId, caller.id, any()) } answers {
                    available.filter { it.name.startsWith(thirdArg<String?>().orEmpty(), ignoreCase = true) }
                }
                every { agentConfigService.findByName(namespaceId, any()) } answers {
                    available.firstOrNull { it.name.equals(secondArg<String>(), ignoreCase = true) }
                }
            }

            val controller =
                CaseAgentRoomController(
                    caseService = caseService,
                    agentConfigService = agentConfigService,
                    handRaiseRegistry = registry,
                    roomObserverService = observer,
                    caseGuestPolicy = mockk { every { isGuest(caller.id, caseId) } returns guest },
                    userService = mockk<UserService> { every { getCurrentUser() } returns caller },
                )
        }

        // -------------------------------------------------------------------------
        // The invited agents
        // -------------------------------------------------------------------------

        "lists the invited agents with the description of their configuration, null when it is gone" {
            val f = Fixture(invited = listOf("qa", "ghost"))

            f.controller.listAgents(caseId) shouldBe
                listOf(CaseInvitedAgentItem("qa", "Specialist of qa"), CaseInvitedAgentItem("ghost", null))
        }

        "replaces the invited agents: trimmed, without duplicates or blanks, in the order given" {
            val f = Fixture()

            val result = f.controller.updateAgents(caseId, UpdateCaseAgentsRequest(listOf(" qa ", "architect", "qa", "  ")))

            verify(exactly = 1) { f.caseService.setInvitedAgents(caseId, listOf("qa", "architect")) }
            result.map { it.name } shouldBe listOf("qa", "architect")
        }

        "an agent that leaves the room loses its raised hand, the others keep theirs" {
            val f = Fixture(invited = listOf("qa", "architect"))
            f.registry.replaceAll(caseId, listOf(HandRaise("qa", "Risk", t0), HandRaise("architect", "Other", t0)))

            f.controller.updateAgents(caseId, UpdateCaseAgentsRequest(listOf("architect")))

            f.registry.list(caseId).map { it.agentName } shouldBe listOf("architect")
            verify(exactly = 0) { f.observer.cancel(caseId) }
        }

        "emptying the room stops the observer and lowers every hand" {
            val f = Fixture(invited = listOf("qa"))
            f.registry.replaceAll(caseId, listOf(HandRaise("qa", "Risk", t0)))

            f.controller.updateAgents(caseId, UpdateCaseAgentsRequest(emptyList())).shouldBeEmpty()

            f.registry.list(caseId).shouldBeEmpty()
            verify(exactly = 1) { f.observer.cancel(caseId) }
        }

        "an agent that is unknown, or only a prefix or another case of a real name, is refused, and nothing is written" {
            val f = Fixture()

            listOf("ghost", "qa-architect", "Q", "QA").forEach { name ->
                val error = shouldThrow<BadRequestException> { f.controller.updateAgents(caseId, UpdateCaseAgentsRequest(listOf("architect", name))) }
                error.message shouldBe "Agent '$name' is not available in this namespace"
            }
            verify(exactly = 0) { f.caseService.setInvitedAgents(any(), any()) }
        }

        "more than the maximum number of agents is refused before any lookup" {
            val names = (1..CaseAgentRoomController.MAX_INVITED_AGENTS + 1).map { "agent-$it" }
            val f = Fixture(available = names.map { config(it) })

            shouldThrow<BadRequestException> { f.controller.updateAgents(caseId, UpdateCaseAgentsRequest(names)) }
            verify(exactly = 0) { f.agentConfigService.findDeployedByNamespaceIdAndUserIdAndName(any(), any(), any()) }

            // Duplicates do not count: the limit is on distinct agents.
            f.controller.updateAgents(caseId, UpdateCaseAgentsRequest(names.take(CaseAgentRoomController.MAX_INVITED_AGENTS) + names.first()))
            verify(exactly = 1) { f.caseService.setInvitedAgents(caseId, names.take(CaseAgentRoomController.MAX_INVITED_AGENTS)) }
        }

        // -------------------------------------------------------------------------
        // The raised hands
        // -------------------------------------------------------------------------

        "lists the raised hands, oldest first" {
            val f = Fixture()
            f.registry.replaceAll(caseId, listOf(HandRaise("qa", "Later", t0.plusSeconds(5)), HandRaise("architect", "First", t0)))

            f.controller.listHandRaises(caseId) shouldBe
                listOf(CaseHandRaiseItem("architect", "First", t0), CaseHandRaiseItem("qa", "Later", t0.plusSeconds(5)))
        }

        "dismissing a hand lowers it and remembers it, and is harmless when it is not up" {
            val f = Fixture()
            f.registry.replaceAll(caseId, listOf(HandRaise("qa", "Risk", t0)))

            f.controller.dismissHandRaise(caseId, "qa")
            f.controller.dismissHandRaise(caseId, "qa")

            f.registry.list(caseId).shouldBeEmpty()
            f.registry.dismissedOf(caseId).map { it.agentName to it.reason } shouldBe listOf("qa" to "Risk")
        }

        // -------------------------------------------------------------------------
        // Giving the floor
        // -------------------------------------------------------------------------

        "giving the floor starts a turn for the agent, on the point it raised, as the caller" {
            val f = Fixture()
            f.registry.replaceAll(caseId, listOf(HandRaise("qa-architect", "No rollback plan", t0)))

            f.controller.yieldFloor(caseId, "QA-Architect", YieldFloorRequest(guidance = "Be brief"))

            verify(exactly = 1) {
                f.caseService.yieldFloorToAgent(
                    caseId = caseId,
                    actor = match { it.id == caller.id.toString() && it.displayName == "Benjamin Valdes" && it.role == ActorRole.USER },
                    agentName = "qa-architect",
                    reason = "No rollback plan",
                    guidance = "Be brief",
                )
            }
        }

        "the body of a yield is optional" {
            val f = Fixture()
            f.registry.replaceAll(caseId, listOf(HandRaise("qa", "Risk", t0)))

            f.controller.yieldFloor(caseId, "qa", null)

            verify(exactly = 1) { f.caseService.yieldFloorToAgent(caseId, any(), "qa", "Risk", null) }
        }

        "an agent with no hand up gets a 409, and no turn starts" {
            val f = Fixture()
            f.registry.replaceAll(caseId, listOf(HandRaise("architect", "Risk", t0)))

            shouldThrow<ConflictException> { f.controller.yieldFloor(caseId, "qa", null) }

            verify(exactly = 0) { f.caseService.yieldFloorToAgent(any(), any(), any(), any(), any()) }
        }

        "a guest of the case gets a 403, the hand stays up and no turn starts" {
            val f = Fixture(guest = true)
            f.registry.replaceAll(caseId, listOf(HandRaise("qa", "Risk", t0)))

            val error = shouldThrow<ResponseStatusException> { f.controller.yieldFloor(caseId, "qa", null) }

            error.statusCode shouldBe HttpStatus.FORBIDDEN
            f.registry.list(caseId).size shouldBe 1
            verify(exactly = 0) { f.caseService.yieldFloorToAgent(any(), any(), any(), any(), any()) }
        }

        "a refused turn leaves the hand up, so that the caller can try again" {
            val f = Fixture()
            f.registry.replaceAll(caseId, listOf(HandRaise("qa", "Risk", t0)))
            every { f.caseService.yieldFloorToAgent(any(), any(), any(), any(), any()) } throws ConflictException("An agent turn is already active")

            shouldThrow<ConflictException> { f.controller.yieldFloor(caseId, "qa", null) }

            f.registry.list(caseId).map { it.agentName } shouldBe listOf("qa")
        }
    })
