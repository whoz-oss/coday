package io.whozoss.agentos.casePlugin

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.SessionContextKeys
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.persistence.neo4j.Neo4jContainerSpec
import io.whozoss.agentos.persistence.neo4j.Neo4jContainerSupport
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.time.Instant
import java.util.UUID

/**
 * The "no chain" rule of [CaseMessagingService] on the real stack: the origin key of a message that another case sent
 * is stored with the message and read back from the database, which is where the rule takes it from in production.
 */
@SpringBootTest
@ActiveProfiles("test", "neo4j")
class Neo4jCaseMessagingSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun registerNeo4jProperties(registry: DynamicPropertyRegistry) = Neo4jContainerSpec.registerProperties(registry)
    }

    @Autowired lateinit var messagingService: CaseMessagingService

    @Autowired lateinit var caseEventService: CaseEventService

    @Autowired lateinit var caseRepository: CaseRepository

    @Autowired lateinit var namespaceRepository: NamespaceRepository

    @Autowired lateinit var userRepository: UserRepository

    @Autowired lateinit var driver: Driver

    private fun turnStart(
        case: Case,
        user: User,
        at: Instant,
        fromCase: Boolean,
    ) = caseEventService.create(
        MessageEvent(
            namespaceId = case.namespaceId,
            caseId = case.id,
            timestamp = at,
            actor = Actor(id = user.id.toString(), displayName = "Alice", role = ActorRole.USER),
            content = listOf(MessageContent.Text("hello")),
            sessionContext = if (fromCase) mapOf(SessionContextKeys.FROM_CASE to mapOf("caseId" to UUID.randomUUID().toString())) else null,
            startsAgentTurn = true,
        ),
    )

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "a turn started by a message of another case is refused, from what the database returns" {
            val user = userRepository.save(User(metadata = EntityMetadata(), externalId = "alice", email = "alice"))
            val namespace = namespaceRepository.save(Namespace(metadata = EntityMetadata(), name = "ns"))
            val caller = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = namespace.id, title = "caller"))
            val request =
                CaseMessageRequest(
                    callerUserId = user.id,
                    callerNamespaceId = namespace.id,
                    callerCaseId = caller.id,
                    targetCaseId = UUID.randomUUID(),
                    text = "hello",
                    agentName = null,
                )
            val start = Instant.parse("2026-03-01T10:00:00Z")

            // Typed by the user: the chain rule does not apply, the (unknown) target is what is refused.
            turnStart(caller, user, start, fromCase = false)
            shouldThrow<CaseMessageRefusedException> { messagingService.send(request) }.reason shouldBe CaseMessageRefusal.NOT_FOUND

            // The turn now started from a message of another case.
            turnStart(caller, user, start.plusSeconds(60), fromCase = true)
            shouldThrow<CaseMessageRefusedException> { messagingService.send(request) }.reason shouldBe CaseMessageRefusal.CHAIN

            // The user speaks again: the case is free to send.
            turnStart(caller, user, start.plusSeconds(120), fromCase = false)
            shouldThrow<CaseMessageRefusedException> { messagingService.send(request) }.reason shouldBe CaseMessageRefusal.NOT_FOUND
        }

        "a case delegated from a case whose turn started from another case is refused too" {
            val user = userRepository.save(User(metadata = EntityMetadata(), externalId = "alice", email = "alice"))
            val namespace = namespaceRepository.save(Namespace(metadata = EntityMetadata(), name = "ns"))
            val parent = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = namespace.id, title = "parent"))
            val child = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = namespace.id, title = "child", parentCaseId = parent.id))
            val start = Instant.parse("2026-03-01T10:00:00Z")
            turnStart(parent, user, start, fromCase = true)
            turnStart(child, user, start.plusSeconds(5), fromCase = false)

            shouldThrow<CaseMessageRefusedException> {
                messagingService.send(
                    CaseMessageRequest(user.id, namespace.id, child.id, UUID.randomUUID(), "hello", null),
                )
            }.reason shouldBe CaseMessageRefusal.CHAIN
        }
    }
}
