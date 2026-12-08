package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentSimple
import io.whozoss.agentos.caseEvent.CaseEventRepository
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.neo4j.driver.Driver
import org.springframework.ai.chat.client.ChatClient
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import java.util.UUID

/**
 * Shared case-event persistence contract tests.
 *
 * Subclasses activate a specific persistence mode (Testcontainers or embedded)
 * and inherit all test cases, ensuring both modes satisfy the same contract.
 *
 * A [Case] node must exist before events are saved because
 * [io.whozoss.agentos.caseEvent.CaseEventNodeNeo4jRepository.linkEventToCase] does a MATCH on the Case node
 * to create the BELONGS_TO edge. [caseRepo] and [namespaceRepo] are used to
 * pre-create the required parent nodes.
 */
abstract class AbstractCaseEventPersistenceSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired
    lateinit var repo: CaseEventRepository

    @Autowired
    lateinit var caseRepo: CaseRepository

    @Autowired
    lateinit var namespaceRepo: NamespaceRepository

    @Autowired
    lateinit var driver: Driver

    fun namespace() = Namespace(metadata = EntityMetadata(), name = "test-ns")

    fun case(namespaceId: UUID) = Case(metadata = EntityMetadata(), namespaceId = namespaceId, status = CaseStatus.CREATED)

    fun msgEvent(
        caseId: UUID,
        text: String = "hello",
    ) = MessageEvent(
        metadata = EntityMetadata(),
        namespaceId = UUID.randomUUID(),
        caseId = caseId,
        actor = Actor(id = "u1", displayName = "User", role = ActorRole.USER),
        content = listOf(MessageContent.Text(text)),
    )

    fun statusEvent(
        caseId: UUID,
        status: CaseStatus = CaseStatus.RUNNING,
    ) = CaseStatusEvent(
        metadata = EntityMetadata(),
        namespaceId = UUID.randomUUID(),
        caseId = caseId,
        status = status,
    )

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "save and findByIds returns the same MessageEvent" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val e = repo.save(msgEvent(case.id))
            val found = repo.findByIds(listOf(e.id))
            found shouldHaveSize 1
            found.first().id shouldBe e.id
            found.first().shouldBeInstanceOf<MessageEvent>()
            (found.first() as MessageEvent).actor.id shouldBe "u1"
        }

        "CaseStatusEvent round-trips correctly" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val e = repo.save(statusEvent(case.id, status = CaseStatus.IDLE))
            val found = repo.findByIds(listOf(e.id))
            found.first().shouldBeInstanceOf<CaseStatusEvent>()
            (found.first() as CaseStatusEvent).status shouldBe CaseStatus.IDLE
        }

        "ToolRequestEvent and ToolResponseEvent round-trip correctly" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            repo.save(
                ToolRequestEvent(
                    metadata = EntityMetadata(),
                    namespaceId = ns.id,
                    caseId = case.id,
                    toolRequestId = "req-1",
                    toolName = "get_time",
                    args = "{\"timezone\":\"UTC\"}",
                ),
            )
            repo.save(
                ToolResponseEvent(
                    metadata = EntityMetadata(),
                    namespaceId = ns.id,
                    caseId = case.id,
                    toolRequestId = "req-1",
                    toolName = "get_time",
                    output = MessageContent.Text("2026-01-01T00:00:00Z"),
                    success = true,
                ),
            )
            val found = repo.findByParent(case.id)
            found shouldHaveSize 2
            found.filterIsInstance<ToolRequestEvent>() shouldHaveSize 1
            found.filterIsInstance<ToolResponseEvent>() shouldHaveSize 1
        }

        "findByParent returns events ordered by timestamp then id" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val saved = (1..5).map { repo.save(msgEvent(case.id, "message $it")) }
            val found = repo.findByParent(case.id)
            found shouldHaveSize 5
            val expectedIds = saved.sortedWith(compareBy({ it.timestamp }, { it.id })).map { it.id }
            found.map { it.id } shouldBe expectedIds
        }

        "findByParent isolates events between cases" {
            val ns = namespaceRepo.save(namespace())
            val case1 = caseRepo.save(case(ns.id))
            val case2 = caseRepo.save(case(ns.id))
            repo.save(msgEvent(case1.id))
            repo.save(msgEvent(case1.id))
            repo.save(msgEvent(case2.id))
            repo.findByParent(case1.id) shouldHaveSize 2
            repo.findByParent(case2.id) shouldHaveSize 1
        }

        "soft delete removes event from findByIds and findByParent" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val e = repo.save(msgEvent(case.id))
            repo.delete(e.id).shouldBeTrue()
            repo.findByIds(listOf(e.id)).shouldBeEmpty()
            repo.findByParent(case.id).shouldBeEmpty()
        }

        "double delete returns false" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val e = repo.save(msgEvent(case.id))
            repo.delete(e.id).shouldBeTrue()
            repo.delete(e.id).shouldBeFalse()
        }

        "saving events does not overwrite Case node properties" {
            // Regression: previously CaseNode.stub() wrote empty status/title onto
            // the existing Case node when saving via the @Relationship field.
            val ns = namespaceRepo.save(namespace())
            val savedCase = caseRepo.save(case(ns.id).copy(status = CaseStatus.RUNNING))
            repo.save(msgEvent(savedCase.id))
            repo.save(msgEvent(savedCase.id))
            val found = caseRepo.findByIds(listOf(savedCase.id))
            found shouldHaveSize 1
            found.first().status shouldBe CaseStatus.RUNNING
        }

        "findLastMessageTimestamps returns the most recent MessageEvent timestamp per case" {
            val ns = namespaceRepo.save(namespace())
            val case1 = caseRepo.save(case(ns.id))
            val case2 = caseRepo.save(case(ns.id))
            val case3 = caseRepo.save(case(ns.id))
            // case1: two messages — only the later one should be returned
            val early = repo.save(msgEvent(case1.id, "first"))
            val late = repo.save(msgEvent(case1.id, "second"))
            // case2: one message
            val only = repo.save(msgEvent(case2.id, "only"))
            // case3: no messages — should be absent from the result

            val result = repo.findLastMessageTimestamps(listOf(case1.id, case2.id, case3.id))

            result.keys shouldBe setOf(case1.id, case2.id)
            result[case1.id] shouldBe late.timestamp
            result[case2.id] shouldBe only.timestamp
        }

        "findLastMessageTimestamps returns empty map when caseIds is empty" {
            repo.findLastMessageTimestamps(emptyList()).values.shouldBeEmpty()
        }

        "searchMessages is a case-insensitive literal match, restricted to the given cases" {
            val ns = namespaceRepo.save(namespace())
            val case1 = caseRepo.save(case(ns.id))
            val case2 = caseRepo.save(case(ns.id))
            val other = caseRepo.save(case(ns.id))
            val upper = repo.save(msgEvent(case1.id, "We run on KUBERNETES in prod"))
            val lower = repo.save(msgEvent(case2.id, "kubernetes is hard"))
            repo.save(msgEvent(case1.id, "nothing to see"))
            repo.save(msgEvent(other.id, "kubernetes in another case"))

            val found = repo.searchMessages(listOf(case1.id, case2.id), "Kubernetes", 10)

            found.map { it.id }.toSet() shouldBe setOf(upper.id, lower.id)
        }

        "searchMessages treats the term literally, not as a pattern" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val dotted = repo.save(msgEvent(case.id, "version 1.2.3 is out"))
            repo.save(msgEvent(case.id, "version 1x2y3 is out"))

            repo.searchMessages(listOf(case.id), "1.2.3", 10).map { it.id } shouldBe listOf(dotted.id)
        }

        "searchMessages ignores removed messages and the tool outputs that contain the term" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val kept = repo.save(msgEvent(case.id, "the needle is here"))
            val removed = repo.save(msgEvent(case.id, "the needle was removed"))
            repo.delete(removed.id).shouldBeTrue()
            repo.save(
                ToolResponseEvent(
                    metadata = EntityMetadata(),
                    namespaceId = ns.id,
                    caseId = case.id,
                    toolRequestId = "req-1",
                    toolName = "get_time",
                    output = MessageContent.Text("a needle in a tool output"),
                ),
            )

            repo.searchMessages(listOf(case.id), "needle", 10).map { it.id } shouldBe listOf(kept.id)
        }

        "searchMessages returns the newest first and respects maxRows" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val start = Instant.parse("2026-01-01T00:00:00Z")
            val saved =
                (1..5).map {
                    repo.save(msgEvent(case.id, "needle $it").copy(timestamp = start.plusSeconds(it.toLong())))
                }

            val all = repo.searchMessages(listOf(case.id), "needle", 10)
            val two = repo.searchMessages(listOf(case.id), "needle", 2)

            all.map { it.id } shouldBe saved.reversed().map { it.id }
            two.map { it.id } shouldBe saved.reversed().take(2).map { it.id }
        }

        "searchMessages returns an empty list for no case or a blank term" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            repo.save(msgEvent(case.id, "needle"))

            repo.searchMessages(emptyList(), "needle", 10).shouldBeEmpty()
            repo.searchMessages(listOf(case.id), "  ", 10).shouldBeEmpty()
        }

        "deleteFrom soft-deletes the event and every later one, and keeps the head" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val other = caseRepo.save(case(ns.id))
            val saved = (1..5).map { repo.save(msgEvent(case.id, "message $it")) }
            val otherEvent = repo.save(msgEvent(other.id))
            val ordered = repo.findByParent(case.id)
            val target = ordered[2]

            repo.deleteFrom(case.id, target.id) shouldBe 3

            repo.findByParent(case.id).map { it.id } shouldBe ordered.take(2).map { it.id }
            repo.findByIds(ordered.drop(2).map { it.id }).shouldBeEmpty()
            repo.findByIds(ordered.drop(2).map { it.id }, withRemoved = true) shouldHaveSize 3
            repo.findByParent(other.id).map { it.id } shouldBe listOf(otherEvent.id)
            saved shouldHaveSize 5
        }

        "deleteFrom returns 0 and changes nothing for an unknown, removed or foreign event" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val other = caseRepo.save(case(ns.id))
            repo.save(msgEvent(case.id))
            val removed = repo.save(msgEvent(case.id))
            val foreign = repo.save(msgEvent(other.id))
            repo.delete(removed.id).shouldBeTrue()

            repo.deleteFrom(case.id, UUID.randomUUID()) shouldBe 0
            repo.deleteFrom(case.id, removed.id) shouldBe 0
            repo.deleteFrom(case.id, foreign.id) shouldBe 0

            repo.findByParent(case.id) shouldHaveSize 1
            repo.findByParent(other.id) shouldHaveSize 1
        }

        "hardDelete physically removes the events, even from withRemoved reads, and leaves the others" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val kept = repo.save(msgEvent(case.id, "kept"))
            val gone = repo.save(msgEvent(case.id, "gone"))
            val softDeletedGone = repo.save(msgEvent(case.id, "soft-deleted then gone"))
            repo.delete(softDeletedGone.id).shouldBeTrue()

            repo.hardDelete(case.id, listOf(gone.id, softDeletedGone.id)) shouldBe 2

            repo.findByParent(case.id).map { it.id } shouldBe listOf(kept.id)
            repo.findByIds(listOf(gone.id, softDeletedGone.id), withRemoved = true).shouldBeEmpty()
            repo.findByIds(listOf(kept.id), withRemoved = true) shouldHaveSize 1
        }

        "hardDelete ignores an unknown id and an id of another case" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val other = caseRepo.save(case(ns.id))
            val own = repo.save(msgEvent(case.id))
            val foreign = repo.save(msgEvent(other.id))

            repo.hardDelete(case.id, listOf(UUID.randomUUID(), foreign.id)) shouldBe 0
            repo.hardDelete(case.id, emptyList()) shouldBe 0

            repo.findByParent(case.id).map { it.id } shouldBe listOf(own.id)
            repo.findByParent(other.id).map { it.id } shouldBe listOf(foreign.id)
        }

        "deleteByParent removes all events for a case" {
            val ns = namespaceRepo.save(namespace())
            val case1 = caseRepo.save(case(ns.id))
            val case2 = caseRepo.save(case(ns.id))
            repo.save(msgEvent(case1.id))
            repo.save(msgEvent(case1.id))
            repo.save(msgEvent(case2.id))
            val deleted = repo.deleteByParent(case1.id)
            deleted shouldBe 2
            repo.findByParent(case1.id).shouldBeEmpty()
            repo.findByParent(case2.id) shouldHaveSize 1
        }

        "a recorded turn reads back in its order and replays as it was recorded" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val agentId = UUID.randomUUID()
            val start = Instant.parse("2026-12-01T10:00:00Z")
            var tick = 0L

            fun at() = start.plusMillis(tick++)

            fun request(
                id: String,
                round: String,
                text: String? = null,
                reasoning: String? = null,
            ) = ToolRequestEvent(
                namespaceId = ns.id,
                caseId = case.id,
                timestamp = at(),
                toolRequestId = id,
                toolName = "repo__readFile",
                args = """{"filePath":"$id"}""",
                roundId = round,
                roundText = text,
                providerCallId = "toolu_$id",
                agentId = agentId,
                roundReasoning = reasoning,
            )

            fun response(id: String) =
                ToolResponseEvent(
                    namespaceId = ns.id,
                    caseId = case.id,
                    timestamp = at(),
                    toolRequestId = id,
                    toolName = "repo__readFile",
                    output = MessageContent.Text("content of $id"),
                )

            fun message(
                actor: Actor,
                text: String,
            ) = MessageEvent(
                namespaceId = ns.id,
                caseId = case.id,
                timestamp = at(),
                actor = actor,
                content = listOf(MessageContent.Text(text)),
            )
            val user = Actor("u1", "User", ActorRole.USER)
            // The calls of one response run one after the other: request, response, request, response.
            val recorded =
                listOf(
                    message(user, "Read a, b and c"),
                    request("a", "round-1", "Let me look.", reasoning = "opaque-1"),
                    response("a"),
                    request("b", "round-1"),
                    response("b"),
                    request("c", "round-2", reasoning = "opaque-2"),
                    response("c"),
                    message(Actor(agentId.toString(), "dev", ActorRole.AGENT), "Let me look.Done."),
                    message(user, "And now?"),
                )
            recorded.forEach { repo.save(it) }

            val readBack = repo.findByParent(case.id)

            readBack.map { it.id } shouldBe recorded.map { it.id }
            fun rounds(events: List<CaseEvent>) =
                events.filterIsInstance<ToolRequestEvent>().map {
                    listOf(it.roundId, it.roundText, it.providerCallId, it.agentId, it.roundReasoning)
                }
            rounds(readBack) shouldBe rounds(recorded)
            val agent =
                AgentSimple(
                    metadata = EntityMetadata(id = agentId),
                    name = "dev",
                    chatClient = mockk<ChatClient>(relaxed = true),
                    tools = emptyList(),
                    llmProvider = "test",
                    llmModel = "test",
                )
            fun replay(events: List<CaseEvent>) = agent.convertEventsToMessages(events).map { it.toString() }
            replay(readBack) shouldBe replay(recorded)
        }

        "a ToolRequestEvent stored before the reasoning was recorded reads back without it" {
            val ns = namespaceRepo.save(namespace())
            val case = caseRepo.save(case(ns.id))
            val request =
                ToolRequestEvent(
                    namespaceId = ns.id,
                    caseId = case.id,
                    toolRequestId = "req-1",
                    toolName = "repo__readFile",
                    args = null,
                    roundId = "round-1",
                    roundText = "Let me look.",
                    roundReasoning = "opaque",
                )
            repo.save(request)
            driver.session().use { it.run("MATCH (n:ToolRequestEvent) REMOVE n.roundReasoning").consume() }

            val read = repo.findByIds(listOf(request.id)).single() as ToolRequestEvent

            read.roundReasoning shouldBe null
            read.roundText shouldBe "Let me look."
        }
    }
}
