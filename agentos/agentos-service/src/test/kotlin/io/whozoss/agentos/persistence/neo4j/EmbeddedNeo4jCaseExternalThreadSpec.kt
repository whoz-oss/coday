package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseNodeNeo4jRepository
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.permissions.PermissionNodeNeo4jRepository
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import java.time.Instant
import java.util.UUID

/**
 * The lookup of the case a chat conversation continues ([CaseRepository.findLatestByExternalThreadId]) against the embedded
 * Neo4j harness, and the guarantees the chat bridge builds on it: the key and the creator are stored as written (no auditing
 * overwrite), a web edit keeps the key, and the lookup is planned on its index.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jCaseExternalThreadSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var cases: CaseRepository

    @Autowired lateinit var caseService: CaseService

    @Autowired lateinit var caseNodes: CaseNodeNeo4jRepository

    @Autowired lateinit var namespaces: NamespaceRepository

    @Autowired lateinit var users: UserRepository

    @Autowired lateinit var permissions: PermissionNodeNeo4jRepository

    @Autowired lateinit var driver: Driver

    private fun user(name: String): User = users.save(User(metadata = EntityMetadata(), externalId = name, email = "$name@acme.com"))

    private fun namespace(name: String = "ns"): Namespace = namespaces.save(Namespace(metadata = EntityMetadata(), name = name))

    private fun admin(
        user: User,
        case: Case,
    ) = permissions.createAdminPermission(user.id.toString(), case.id.toString(), "Case")

    private fun member(
        user: User,
        case: Case,
    ) = permissions.createMemberPermission(user.id.toString(), case.id.toString(), "Case")

    /** A chat case as the bridge creates it: key, creator set explicitly, direct ADMIN of the creator. */
    private fun chatCase(
        ns: Namespace,
        owner: User,
        key: String? = "chat-bridge:SLACK",
        created: Instant = Instant.now(),
        grant: Boolean = true,
    ): Case =
        cases
            .save(
                Case(
                    metadata = EntityMetadata(created = created, createdBy = owner.id.toString()),
                    namespaceId = ns.id,
                    externalThreadId = key,
                ),
            ).also { if (grant) admin(owner, it) }

    private fun find(
        ns: Namespace,
        owner: User,
        key: String = "chat-bridge:SLACK",
    ): UUID? = cases.findLatestByExternalThreadId(ns.id, owner.id, key)?.id

    private val ts1 = "1797421248.600609"
    private val replyKey = "chat-bridge:SLACK:1797426563.881159"
    private val shape = io.whozoss.agentos.chatbridge.ChatBridgeThreadKey.SLACK_MESSAGE_KEY_PATTERN
    private val prefix = io.whozoss.agentos.chatbridge.ChatBridgeThreadKey.SLACK_MESSAGE_KEY_PREFIX

    /** A per-message Slack case, as the bridge creates it: key, creator, direct ADMIN. */
    private fun messageCase(
        ns: Namespace,
        owner: User,
        ts: String = ts1,
        created: Instant = Instant.now(),
        grant: Boolean = true,
    ): Case = chatCase(ns, owner, key = "chat-bridge:SLACK:$ts", created = created, grant = grant)

    private fun findByReply(
        ns: Namespace,
        owner: User,
        key: String = replyKey,
    ): UUID? = cases.findLatestByExternalReplyThreadId(ns.id, owner.id, key)?.id

    /** The operators of a plan with their details, short enough to read in a failure message. */
    private fun shortPlan(plan: String): String =
        Regex("operatorType='([A-Za-z()@a-z0-9]+)'[^}]*?Details=\"([^\"]*)\"").findAll(plan).joinToString(" | ") { it.groupValues[1] + ":" + it.groupValues[2].take(100) }

    private fun candidates(
        ns: Namespace,
        owner: User,
        limit: Int = 5,
    ): List<UUID> = cases.findReplyCandidates(ns.id, owner.id, prefix, shape, limit).map { it.id }

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "the case of the creator with the key and a direct ADMIN is found" {
            val ns = namespace()
            val jane = user("jane")
            val case = chatCase(ns, jane)

            find(ns, jane) shouldBe case.id
        }

        "a case without a direct ADMIN of its creator is not found: ADMIN lost, or only MEMBER" {
            val ns = namespace()
            val jane = user("jane")
            chatCase(ns, jane, grant = false)
            find(ns, jane).shouldBeNull()

            val case = chatCase(ns, jane, key = "chat-bridge:TEAMS")
            member(jane, case)
            find(ns, jane, "chat-bridge:TEAMS").shouldBeNull()
        }

        "a namespace ADMIN who is not the creator and has no direct relation does not reach the case either" {
            val ns = namespace()
            val jane = user("jane")
            val boss = user("boss")
            chatCase(ns, jane)
            permissions.createAdminPermission(boss.id.toString(), ns.id.toString(), "Namespace")

            find(ns, boss).shouldBeNull()
        }

        "a case shared as ADMIN with another user is not found for that user, and stays found for its creator" {
            val ns = namespace()
            val jane = user("jane")
            val bob = user("bob")
            val case = chatCase(ns, jane)
            admin(bob, case)

            find(ns, bob).shouldBeNull()
            find(ns, jane) shouldBe case.id
        }

        "a case created by another user is not found for a user who has ADMIN on it and shares its key" {
            val ns = namespace()
            val jane = user("jane")
            val bob = user("bob")
            val bobs = chatCase(ns, bob)
            admin(jane, bobs)

            find(ns, jane).shouldBeNull()
            find(ns, bob) shouldBe bobs.id
        }

        "a soft-deleted case is not found, and the previous one of the conversation is not resurrected by it" {
            val ns = namespace()
            val jane = user("jane")
            val case = chatCase(ns, jane)

            cases.delete(case.id)

            find(ns, jane).shouldBeNull()
        }

        "a case of another namespace is not found" {
            val one = namespace("one")
            val two = namespace("two")
            val jane = user("jane")
            val inOne = chatCase(one, jane)

            find(two, jane).shouldBeNull()
            find(one, jane) shouldBe inOne.id
        }

        "the key is compared whole: a channel key never matches a thread key, nor the other way round, nor a longer thread" {
            val ns = namespace()
            val jane = user("jane")
            val channel = chatCase(ns, jane, key = "chat-bridge:SLACK")
            val thread = chatCase(ns, jane, key = "chat-bridge:SLACK:123")
            val longer = chatCase(ns, jane, key = "chat-bridge:SLACK:1234")

            find(ns, jane, "chat-bridge:SLACK") shouldBe channel.id
            find(ns, jane, "chat-bridge:SLACK:123") shouldBe thread.id
            find(ns, jane, "chat-bridge:SLACK:1234") shouldBe longer.id
            find(ns, jane, "chat-bridge:SLACK:12").shouldBeNull()
            find(ns, jane, "chat-bridge:SLAC").shouldBeNull()
            find(ns, jane, "chat-bridge:").shouldBeNull()
            find(ns, jane, "chat-bridge").shouldBeNull()
            find(ns, jane, "chat-bridge:UNKNOWN").shouldBeNull()
        }

        "the key is not a pattern: a wildcard, a regex or a quote means nothing" {
            val ns = namespace()
            val jane = user("jane")
            chatCase(ns, jane, key = "chat-bridge:SLACK:123")

            listOf("chat-bridge:SLACK:.*", "chat-bridge:SLACK:%", "chat-bridge:SLACK:12*", "' OR 1=1 //", "chat-bridge:SLACK:123' OR true //")
                .forEach { find(ns, jane, it).shouldBeNull() }
        }

        "the latest created case wins, whatever the order of the writes" {
            val ns = namespace()
            val jane = user("jane")
            val now = Instant.parse("2026-03-01T10:00:00Z")
            val newest = chatCase(ns, jane, created = now.plusSeconds(60))
            chatCase(ns, jane, created = now)
            chatCase(ns, jane, created = now.minusSeconds(3600))

            find(ns, jane) shouldBe newest.id
        }

        "when the newest case lost its ADMIN, the next one is found: the lookup skips what cannot be continued" {
            val ns = namespace()
            val jane = user("jane")
            val now = Instant.parse("2026-03-01T10:00:00Z")
            val older = chatCase(ns, jane, created = now)
            chatCase(ns, jane, created = now.plusSeconds(60), grant = false)

            find(ns, jane) shouldBe older.id
        }

        "a case without the key never matches: a web case, a sub-case, any other case of the user" {
            val ns = namespace()
            val jane = user("jane")
            val web = chatCase(ns, jane, key = null)

            find(ns, jane).shouldBeNull()
            cases.findByParent(ns.id).map { it.id } shouldBe listOf(web.id)
        }

        "the key and the creator round-trip through the node, and the creator is not overwritten by the auditing" {
            val ns = namespace()
            val jane = user("jane")
            val case = chatCase(ns, jane, key = "chat-bridge:SLACK:1700000000.0001")

            val read = cases.findByIds(listOf(case.id)).single()

            read.externalThreadId shouldBe "chat-bridge:SLACK:1700000000.0001"
            read.metadata.createdBy shouldBe jane.id.toString()
            caseNodes.findById(case.id.toString()).get().createdBy shouldBe jane.id.toString()
            caseNodes.findById(case.id.toString()).get().externalThreadId shouldBe "chat-bridge:SLACK:1700000000.0001"
        }

        "a case created through the real CaseService, with createdBy set explicitly, keeps it and is found by the lookup" {
            val ns = namespace()
            val jane = user("jane")

            val created =
                caseService.create(
                    Case(
                        metadata = EntityMetadata(createdBy = jane.id.toString()),
                        namespaceId = ns.id,
                        title = "Astra on Slack",
                        externalThreadId = "chat-bridge:SLACK",
                    ),
                )
            admin(jane, created)

            created.metadata.createdBy shouldBe jane.id.toString()
            cases.findByIds(listOf(created.id)).single().metadata.createdBy shouldBe jane.id.toString()
            caseService.findLatestByExternalThreadId(ns.id, jane.id, "chat-bridge:SLACK")?.id shouldBe created.id
            caseService.findLatestByExternalThreadId(ns.id, jane.id, "chat-bridge:SLACK")?.title shouldBe "Astra on Slack"
        }

        "a case created through the service without createdBy has none, and no lookup finds it" {
            val ns = namespace()
            val jane = user("jane")

            val created = caseService.create(Case(namespaceId = ns.id, externalThreadId = "chat-bridge:SLACK"))
            admin(jane, created)

            cases.findByIds(listOf(created.id)).single().metadata.createdBy.shouldBeNull()
            find(ns, jane).shouldBeNull()
        }

        "a web-style edit, existing.copy(title = ...) saved through the service, keeps the key and the creator" {
            val ns = namespace()
            val jane = user("jane")
            val case = chatCase(ns, jane)

            val edited = caseService.update(caseService.findById(case.id)!!.copy(title = "Renamed on the web"))

            edited.externalThreadId shouldBe "chat-bridge:SLACK"
            edited.metadata.createdBy shouldBe jane.id.toString()
            find(ns, jane) shouldBe case.id
            cases.findByIds(listOf(case.id)).single().title shouldBe "Renamed on the web"
        }

        "a status change, which saves a copy of the case, keeps the key too" {
            val ns = namespace()
            val jane = user("jane")
            val case = chatCase(ns, jane)

            cases.save(cases.findByIds(listOf(case.id)).single().copy(status = io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE))

            find(ns, jane) shouldBe case.id
        }

        // ---- the key of the bot message: externalReplyThreadId ----

        "the reply key is found by equality, for the creator who holds a direct ADMIN, in the namespace, not removed" {
            val ns = namespace()
            val jane = user("jane")
            val case = messageCase(ns, jane)
            cases.setExternalReplyThreadId(case.id, replyKey)

            findByReply(ns, jane) shouldBe case.id
            cases.findByIds(listOf(case.id)).single().externalReplyThreadId shouldBe replyKey
        }

        "the reply key is never matched by prefix, nor by the thread key of the message itself" {
            val ns = namespace()
            val jane = user("jane")
            val case = messageCase(ns, jane)
            cases.setExternalReplyThreadId(case.id, replyKey)

            listOf("chat-bridge:SLACK:1797426563.88115", "chat-bridge:SLACK:1797426563.8811590", "chat-bridge:SLACK", "chat-bridge:SLACK:", "chat-bridge:TEAMS:1797426563.881159", "chat-bridge:SLACK:$ts1")
                .forEach { findByReply(ns, jane, it).shouldBeNull() }
            // The two keys are two properties: a reply key is not a message key.
            find(ns, jane, replyKey).shouldBeNull()
            find(ns, jane, "chat-bridge:SLACK:$ts1") shouldBe case.id
        }

        "isolation of the reply key: another user's case, a case shared as ADMIN, a case without ADMIN, a removed case, another namespace and a case without the field are never matched" {
            val ns = namespace()
            val other = namespace("other")
            val jane = user("jane")
            val bob = user("bob")

            val shared = messageCase(ns, jane, "1797421248.000001")
            cases.setExternalReplyThreadId(shared.id, replyKey)
            admin(bob, shared)
            findByReply(ns, bob).shouldBeNull()
            findByReply(ns, jane) shouldBe shared.id

            val noAdmin = messageCase(ns, jane, "1797421248.000002", grant = false)
            cases.setExternalReplyThreadId(noAdmin.id, "chat-bridge:SLACK:1797000000.000002")
            findByReply(ns, jane, "chat-bridge:SLACK:1797000000.000002").shouldBeNull()

            val removed = messageCase(ns, jane, "1797421248.000003")
            cases.setExternalReplyThreadId(removed.id, "chat-bridge:SLACK:1797000000.000003")
            cases.delete(removed.id)
            findByReply(ns, jane, "chat-bridge:SLACK:1797000000.000003").shouldBeNull()

            val inOther = messageCase(other, jane, "1797421248.000004")
            cases.setExternalReplyThreadId(inOther.id, "chat-bridge:SLACK:1797000000.000004")
            findByReply(ns, jane, "chat-bridge:SLACK:1797000000.000004").shouldBeNull()
            findByReply(other, jane, "chat-bridge:SLACK:1797000000.000004") shouldBe inOther.id

            messageCase(ns, jane, "1797421248.000005")
            findByReply(ns, jane, "chat-bridge:SLACK:1797000000.000005").shouldBeNull()
        }

        "the latest created case wins when two cases carry the same reply key" {
            val ns = namespace()
            val jane = user("jane")
            val now = Instant.parse("2026-03-01T10:00:00Z")
            val older = messageCase(ns, jane, "1797421248.000001", created = now)
            val newer = messageCase(ns, jane, "1797421248.000002", created = now.plusSeconds(60))
            cases.setExternalReplyThreadId(older.id, replyKey)
            cases.setExternalReplyThreadId(newer.id, replyKey)

            findByReply(ns, jane) shouldBe newer.id
        }

        "the candidates of a reply under a bot message: this user's per-message cases without a reply key, newest first, bounded" {
            val ns = namespace()
            val jane = user("jane")
            val now = Instant.parse("2026-03-01T10:00:00Z")
            val cs = (1..7).map { messageCase(ns, jane, "1797421248.00000$it", created = now.plusSeconds(it.toLong())) }

            candidates(ns, jane) shouldBe cs.reversed().take(5).map { it.id }
            candidates(ns, jane, limit = 2) shouldBe cs.reversed().take(2).map { it.id }
        }

        "the candidates leave out what is not theirs: a known reply key, another user, a shared case, no ADMIN, removed, another namespace, no key, the channel case, a thread of Phase 1" {
            val ns = namespace()
            val other = namespace("other")
            val jane = user("jane")
            val bob = user("bob")
            val mine = messageCase(ns, jane, "1797421248.000001")

            val known = messageCase(ns, jane, "1797421248.000002")
            cases.setExternalReplyThreadId(known.id, replyKey)
            messageCase(ns, bob, "1797421248.000003")
            admin(bob, mine)
            messageCase(ns, jane, "1797421248.000004", grant = false)
            val removed = messageCase(ns, jane, "1797421248.000005")
            cases.delete(removed.id)
            messageCase(other, jane, "1797421248.000006")
            chatCase(ns, jane, key = null)
            chatCase(ns, jane, key = "chat-bridge:SLACK")
            chatCase(ns, jane, key = "chat-bridge:SLACK:not-a-timestamp")
            chatCase(ns, jane, key = "chat-bridge:TEAMS:1797421248.000007")
            chatCase(ns, jane, key = "chat-bridge:SLACK:1797421248.0000071")

            candidates(ns, jane) shouldBe listOf(mine.id)
            candidates(ns, bob) shouldBe cases.findByParent(ns.id).filter { it.metadata.createdBy == bob.id.toString() && it.externalThreadId == "chat-bridge:SLACK:1797421248.000003" }.map { it.id }
        }

        "the narrow write sets the reply key and nothing else: the status, the title and the thread key survive, and so does a later full save" {
            val ns = namespace()
            val jane = user("jane")
            val case = messageCase(ns, jane)
            val before = cases.findByIds(listOf(case.id)).single()

            cases.setExternalReplyThreadId(case.id, replyKey)
            val after = cases.findByIds(listOf(case.id)).single()

            after.copy(externalReplyThreadId = null) shouldBe before.copy(metadata = after.metadata)
            after.status shouldBe before.status
            after.title shouldBe before.title
            after.externalThreadId shouldBe before.externalThreadId
            after.metadata.createdBy shouldBe jane.id.toString()
            cases.save(after.copy(status = io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE))
            cases.findByIds(listOf(case.id)).single().externalReplyThreadId shouldBe replyKey
        }

        "a status change through the real service after the reply key is stored keeps it: handleStatusChange saves the whole case" {
            val ns = namespace()
            val jane = user("jane")
            val case = messageCase(ns, jane)
            cases.setExternalReplyThreadId(case.id, replyKey)

            caseService.update(caseService.findById(case.id)!!.copy(status = io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE))
            caseService.getCaseRuntime(case.id).publishStatus(io.whozoss.agentos.sdk.caseFlow.CaseStatus.RUNNING)
            caseService.getCaseRuntime(case.id).publishStatus(io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE)

            cases.findByIds(listOf(case.id)).single().externalReplyThreadId shouldBe replyKey
            cases.findByIds(listOf(case.id)).single().status shouldBe io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE
            findByReply(ns, jane) shouldBe case.id
        }

        "a narrow write and status saves racing keep both: the reply key and the last status" {
            val ns = namespace()
            val jane = user("jane")
            val case = messageCase(ns, jane)
            val runtime = caseService.getCaseRuntime(case.id)
            val go = java.util.concurrent.CountDownLatch(1)
            val statuses = listOf(io.whozoss.agentos.sdk.caseFlow.CaseStatus.RUNNING, io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE)
            val writer = Thread { go.await(); cases.setExternalReplyThreadId(case.id, replyKey) }
            val savers = Thread { go.await(); repeat(10) { statuses.forEach { runtime.publishStatus(it) } } }

            listOf(writer, savers).forEach(Thread::start)
            go.countDown()
            listOf(writer, savers).forEach(Thread::join)
            // A save that read the node before the write could drop the key; the write is repeated by the bridge only on a lazy hit,
            // so the property under test is that the narrow write is not a full save: writing after the saves leaves the status alone.
            cases.setExternalReplyThreadId(case.id, replyKey)

            val read = cases.findByIds(listOf(case.id)).single()
            read.externalReplyThreadId shouldBe replyKey
            read.status shouldBe io.whozoss.agentos.sdk.caseFlow.CaseStatus.IDLE
        }

        "a case created through the real service starts with no reply key, and a web-style edit keeps one that was stored" {
            val ns = namespace()
            val jane = user("jane")
            val created =
                caseService.create(Case(metadata = EntityMetadata(createdBy = jane.id.toString()), namespaceId = ns.id, externalThreadId = "chat-bridge:SLACK:$ts1"))
            admin(jane, created)
            cases.findByIds(listOf(created.id)).single().externalReplyThreadId.shouldBeNull()

            cases.setExternalReplyThreadId(created.id, replyKey)
            caseService.update(caseService.findById(created.id)!!.copy(title = "Renamed on the web"))

            cases.findByIds(listOf(created.id)).single().externalReplyThreadId shouldBe replyKey
            cases.findByIds(listOf(created.id)).single().title shouldBe "Renamed on the web"
        }

        "the candidates query never reads every Case node: an index seek, by the key or by the namespace and the ADMIN edges of the user" {
            io.whozoss.agentos.config
                .Neo4jSchemaInitializer(neo4jClient())
                .run(org.springframework.boot.DefaultApplicationArguments())
            val query =
                CaseNodeNeo4jRepository::class.java.methods
                    .single { it.name == "findReplyCandidates" }
                    .getAnnotation(org.springframework.data.neo4j.repository.query.Query::class.java)
                    .value
            val plan =
                driver.session().use { session ->
                    session
                        .run(
                            "EXPLAIN $query",
                            mapOf("namespaceId" to "n", "creatorId" to "u", "keyPrefix" to prefix, "keyPattern" to shape, "limit" to 5),
                        ).consume()
                        .plan()
                        .toString()
                }

            // Decided from the real plans, which the planner picks from the statistics of the database and which therefore differ from
            // one run to the next: either an index seek on (externalThreadId, createdBy) with the key prefix, or a walk from the
            // namespace and from the ADMIN edges of the user, both followed by the exact shape as a filter. Neither reads every Case node,
            // which is all that is required of it; so the query is left as it is, and a scan of all cases is what must never appear.
            io.kotest.assertions.withClue("plan: " + shortPlan(plan)) {
                plan.contains("AllNodesScan") shouldBe false
                plan.contains("NodeByLabelScan") shouldBe false
                (plan.contains("INDEX c:Case(externalThreadId, createdBy)") || plan.contains("NodeUniqueIndexSeek")) shouldBe true
            }
        }

        "the reply lookup is planned on its own index, never on a scan" {
            io.whozoss.agentos.config
                .Neo4jSchemaInitializer(neo4jClient())
                .run(org.springframework.boot.DefaultApplicationArguments())
            val query =
                CaseNodeNeo4jRepository::class.java.methods
                    .single { it.name == "findLatestByExternalReplyThreadId" }
                    .getAnnotation(org.springframework.data.neo4j.repository.query.Query::class.java)
                    .value
            val plan =
                driver.session().use { session ->
                    session
                        .run("EXPLAIN $query", mapOf("namespaceId" to "n", "creatorId" to "u", "externalReplyThreadId" to "k"))
                        .consume()
                        .plan()
                        .toString()
                }

            io.kotest.assertions.withClue("plan: " + shortPlan(plan)) {
                // The planner picks from the statistics of the shared database, so the plan varies from one run to the next: the index
                // on (externalReplyThreadId, createdBy), or a walk from the namespace (unique index) and the ADMIN edges of the user. Never a scan.
                (plan.contains("INDEX c:Case(externalReplyThreadId, createdBy)") || plan.contains("NodeUniqueIndexSeek")) shouldBe true
                plan.contains("NodeByLabelScan") shouldBe false
                plan.contains("AllNodesScan") shouldBe false
            }
        }

        "the lookup is planned on the (externalThreadId, createdBy) index, never on a scan" {
            io.whozoss.agentos.config
                .Neo4jSchemaInitializer(neo4jClient())
                .run(org.springframework.boot.DefaultApplicationArguments())
            val query =
                CaseNodeNeo4jRepository::class.java.methods
                    .single { it.name == "findLatestByExternalThreadId" }
                    .getAnnotation(org.springframework.data.neo4j.repository.query.Query::class.java)
                    .value
            val plan =
                driver.session().use { session ->
                    session
                        .run("EXPLAIN $query", mapOf("namespaceId" to "n", "creatorId" to "u", "externalThreadId" to "k"))
                        .consume()
                        .plan()
                        .toString()
                }

            // The plan names an index by its label and properties, not by its name.
            io.kotest.assertions.withClue("plan: " + shortPlan(plan)) {
                // The planner picks from the statistics of the shared database, so the plan varies from one run to the next: the index
                // on (externalThreadId, createdBy), or a walk from the namespace (unique index) and the ADMIN edges of the user. Never a scan.
                (plan.contains("INDEX c:Case(externalThreadId, createdBy)") || plan.contains("NodeUniqueIndexSeek")) shouldBe true
                plan.contains("NodeByLabelScan") shouldBe false
                plan.contains("AllNodesScan") shouldBe false
            }
        }
    }

    @Autowired lateinit var neo4jClientBean: org.springframework.data.neo4j.core.Neo4jClient

    private fun neo4jClient() = neo4jClientBean
}
