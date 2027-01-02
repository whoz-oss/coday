package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseErasure
import io.whozoss.agentos.caseFlow.CaseHardDeleter
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.feedback.FeedbackRepository
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.permissions.PermissionNodeNeo4jRepository
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.feedback.Feedback
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * What is left of a message, and of a case, after it is hard-deleted, against the embedded Neo4j engine: a scan of
 * every node and relationship of the database for a marker string, and the exchange directories on disk.
 *
 * The scan reads the whole graph (every property of every node, relationship properties included), so it finds the
 * marker wherever it was stored: an event, a feedback comment, a case summary, a notification.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
@TestPropertySource(
    properties = [
        "agentos.exchange.mount-root=build/test-exchange-erasure",
        // The shipped application.yml turns Git workspaces on: off here, so that nothing can release a worktree.
        "agentos.git.workspaces.enabled=false",
    ],
)
class EmbeddedNeo4jCaseErasureSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var caseService: CaseService

    @Autowired lateinit var cases: CaseRepository

    @Autowired lateinit var events: CaseEventService

    @Autowired lateinit var feedback: FeedbackRepository

    @Autowired lateinit var namespaces: NamespaceRepository

    @Autowired lateinit var users: UserRepository

    @Autowired lateinit var permissions: PermissionNodeNeo4jRepository

    @Autowired lateinit var hardDeleter: CaseHardDeleter

    @Autowired lateinit var storage: ExchangeStorageService

    @Autowired lateinit var driver: Driver

    private fun actor() = Actor(id = UUID.randomUUID().toString(), displayName = "Someone", role = ActorRole.USER)

    private fun message(
        case: Case,
        text: String,
        actor: Actor = actor(),
    ) = events.create(
        MessageEvent(namespaceId = case.namespaceId, caseId = case.id, actor = actor, content = listOf(MessageContent.Text(text))),
    ) as MessageEvent

    /** Every node and relationship of the database, properties and labels rendered as one text. */
    private fun wholeGraph(): String =
        driver.session().use { session ->
            val nodes = session.run("MATCH (n) RETURN labels(n) AS labels, properties(n) AS props").list { "${it["labels"]} ${it["props"]}" }
            val edges = session.run("MATCH ()-[r]->() RETURN type(r) AS type, properties(r) AS props").list { "${it["type"]} ${it["props"]}" }
            (nodes + edges).joinToString("\n")
        }

    private fun countOf(label: String): Long =
        driver.session().use { it.run("MATCH (n:$label) RETURN count(n) AS n").single()["n"].asLong() }

    private fun caseDirectory(case: Case): Path = storage.caseRoot(case.namespaceId, case.id, case.metadata.created)

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        // ---------------------------------------------------------------------------------------------------------
        // deleteMessage
        // ---------------------------------------------------------------------------------------------------------

        "after deleteMessage, no node of the database holds the text of the message, nor a summary that quoted it" {
            val marker = "ERASURE-MARKER-${UUID.randomUUID()}"
            val ns = namespaces.save(Namespace(name = "erasure"))
            val author = actor()
            val case = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE, summary = "The user wrote $marker about billing", summaryMessageCount = 1))
            val kept = message(case, "an ordinary message", author)
            val doomed = message(case, "please remember $marker", author)
            // Feedback on the message, with a comment that repeats it, and the mention notification that quotes it.
            feedback.save(Feedback(namespaceId = ns.id, caseId = case.id, caseEventId = doomed.id, positive = false, comment = "the $marker was wrong"))
            driver.session().use {
                it.run(
                    "CREATE (:Notification {id: 'n1', typeId: 'case.mention', entityType: 'Case', entityId: \$case, variablesJson: \$json})",
                    mapOf(
                        "case" to case.id.toString(),
                        "json" to "{\"caseId\":\"${case.id}\",\"snippet\":\"please remember $marker\"}",
                    ),
                ).consume()
            }
            wholeGraph().contains(marker) shouldBe true

            caseService.deleteMessage(case.id, doomed.id, author.id)

            val graph = wholeGraph()
            graph shouldNotContain marker
            // What was not about the message is still there, and the summary is forgotten rather than left quoting it.
            events.findByIds(listOf(kept.id), withRemoved = true).size shouldBe 1
            cases.findByIds(listOf(case.id)).single().summary.shouldBeNull()
        }

        "deleteMessage removes a voice recording the message referenced, and keeps the other files of the case" {
            val ns = namespaces.save(Namespace(name = "erasure-files"))
            val author = actor()
            val case = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE))
            val root = caseDirectory(case)
            Files.createDirectories(root.resolve("voice-messages"))
            val recording = root.resolve("voice-messages/voice-1.webm").also { Files.writeString(it, "audio") }
            val report = root.resolve("report.md").also { Files.writeString(it, "keep me") }
            val doomed =
                events.create(
                    MessageEvent(
                        namespaceId = ns.id,
                        caseId = case.id,
                        actor = author,
                        content =
                            listOf(
                                MessageContent.Audio(path = "voice-messages/voice-1.webm", mimeType = "audio/webm"),
                                MessageContent.Text("spoken"),
                            ),
                    ),
                )

            caseService.deleteMessage(case.id, doomed.id, author.id)

            Files.exists(recording) shouldBe false
            Files.exists(report) shouldBe true
        }

        // ---------------------------------------------------------------------------------------------------------
        // CaseHardDeleter
        // ---------------------------------------------------------------------------------------------------------

        "hardDelete removes the case, its sub-cases at any depth, and everything stored for them, and a second call is a no-op" {
            val marker = "FAMILY-MARKER-${UUID.randomUUID()}"
            val ns = namespaces.save(Namespace(name = "erasure-family"))
            val user = users.save(User(externalId = "member-${UUID.randomUUID()}", email = "member@example.test"))
            val root = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE, title = "Root $marker", summary = "about $marker"))
            val child = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE, parentCaseId = root.id))
            val grandChild = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE, parentCaseId = child.id))
            cases.linkParentToChild(root.id, child.id)
            cases.linkParentToChild(child.id, grandChild.id)
            // Someone else's case, which must stay untouched.
            val other = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE, title = "Other"))
            val otherMessage = message(other, "stays")
            permissions.createAdminPermission(userId = user.id.toString(), entityId = root.id.toString(), entityLabel = "Case")

            val familyMessages = listOf(root, child, grandChild).map { message(it, "said $marker") }
            feedback.save(Feedback(namespaceId = ns.id, caseId = child.id, caseEventId = familyMessages[1].id, positive = true, comment = marker))
            events.create(AgentFinishedEvent(namespaceId = ns.id, caseId = grandChild.id, agentId = UUID.randomUUID(), agentName = "agent"))
            val directories = listOf(root, child, grandChild).map { caseDirectory(it) }
            directories.forEach { Files.createDirectories(it.resolve("notes")); Files.writeString(it.resolve("notes/a.txt"), marker) }
            driver.session().use {
                it.run(
                    "CREATE (n:Notification {id: 'n1', entityType: 'Case', entityId: \$case, variablesJson: \$json}) " +
                        "CREATE (:NotificationDelivery {id: 'd1', notificationId: 'n1', channelId: 'in-app'})",
                    mapOf("case" to child.id.toString(), "json" to "{\"snippet\":\"$marker\"}"),
                ).consume()
            }

            val first = hardDeleter.hardDelete(root.id)

            first.outcome shouldBe CaseErasure.Outcome.ERASED
            first.cases shouldBe 3
            first.events shouldBe 4
            listOf(root, child, grandChild).forEach { cases.findByIds(listOf(it.id), withRemoved = true).shouldBeEmpty() }
            wholeGraph() shouldNotContain marker
            countOf("Feedback") shouldBe 0
            countOf("Notification") shouldBe 0
            countOf("NotificationDelivery") shouldBe 0
            directories.forEach { Files.exists(it) shouldBe false }
            // The relationships of the case went with it; the user, the namespace and the other case are still there.
            users.findByIds(listOf(user.id)).size shouldBe 1
            namespaces.findByIds(listOf(ns.id)).size shouldBe 1
            cases.findByIds(listOf(other.id)).single().title shouldBe "Other"
            events.findByIds(listOf(otherMessage.id)).size shouldBe 1

            val second = hardDeleter.hardDelete(root.id)
            second.outcome shouldBe CaseErasure.Outcome.ABSENT
            second.cases shouldBe 0
            hardDeleter.hardDelete(UUID.randomUUID()).outcome shouldBe CaseErasure.Outcome.ABSENT
        }

        "hardDelete erases a case that was already soft-deleted, which the ordinary deletion had left readable in the store" {
            val marker = "SOFT-MARKER-${UUID.randomUUID()}"
            val ns = namespaces.save(Namespace(name = "erasure-soft"))
            val case = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE))
            message(case, "secret $marker")
            caseService.delete(case.id) shouldBe true
            wholeGraph().contains(marker) shouldBe true

            hardDeleter.hardDelete(case.id).outcome shouldBe CaseErasure.Outcome.ERASED

            wholeGraph() shouldNotContain marker
        }

        "hardDelete of a sub-case erases it and its descendants only" {
            val ns = namespaces.save(Namespace(name = "erasure-sub"))
            val root = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE))
            val child = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE, parentCaseId = root.id))
            val sibling = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE, parentCaseId = root.id))
            cases.linkParentToChild(root.id, child.id)
            cases.linkParentToChild(root.id, sibling.id)

            hardDeleter.hardDelete(child.id).outcome shouldBe CaseErasure.Outcome.ERASED

            cases.findByIds(listOf(child.id), withRemoved = true).shouldBeEmpty()
            cases.findByIds(listOf(root.id, sibling.id)).size shouldBe 2
        }

        "usage records are left: they hold tokens and costs, never content" {
            val ns = namespaces.save(Namespace(name = "erasure-usage"))
            val case = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE))
            driver.session().use {
                it.run("CREATE (:UsageRecord {id: 'u1', caseId: \$case, inputTokens: 10, cost: 0.5})", mapOf("case" to case.id.toString())).consume()
            }

            hardDeleter.hardDelete(case.id)

            countOf("UsageRecord") shouldBe 1
        }

        "a case family that holds a worktree the service cannot release is kept, and erased once the worktree is gone" {
            val ns = namespaces.save(Namespace(name = "erasure-worktree"))
            val case = cases.save(Case(namespaceId = ns.id, status = CaseStatus.IDLE))
            val marker = "WORKTREE-MARKER-${UUID.randomUUID()}"
            message(case, "said $marker")
            driver.session().use {
                it.run(
                    "CREATE (:CaseResourceBinding {id: 'b1', rootCaseId: \$case, namespaceId: \$ns, status: 'READY'})",
                    mapOf("case" to case.id.toString(), "ns" to ns.id.toString()),
                ).consume()
            }

            // Git workspaces are off in this context: nothing can release the worktree, so nothing is forced.
            hardDeleter.hardDelete(case.id).outcome shouldBe CaseErasure.Outcome.DEFERRED
            wholeGraph().contains(marker) shouldBe true

            // The worktree is gone (released by the cleanup, or never there): the next call finishes the job.
            driver.session().use { it.run("MATCH (b:CaseResourceBinding {id: 'b1'}) SET b.status = 'REMOVED'").consume() }
            hardDeleter.hardDelete(case.id).outcome shouldBe CaseErasure.Outcome.ERASED
            wholeGraph() shouldNotContain marker
            countOf("CaseResourceBinding") shouldBe 0
        }
    }
}
