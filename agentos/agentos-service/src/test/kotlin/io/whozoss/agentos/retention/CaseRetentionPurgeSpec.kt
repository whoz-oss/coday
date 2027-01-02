package io.whozoss.agentos.retention

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseErasureStore
import io.whozoss.agentos.caseFlow.CaseHardDeleter
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.persistence.neo4j.Neo4jContainerSupport
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The retention purge against the embedded Neo4j engine: which families it selects (last activity, not creation),
 * what the filters and the dry run change, and that what it purges is gone for good.
 *
 * Each case builds the purge it needs over the real store and the real hard deleter, with its own settings: the
 * settings are read at startup in the running service, so a spec that varies them builds the bean by hand.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
@TestPropertySource(
    properties = [
        "agentos.exchange.mount-root=build/test-exchange-retention",
        "agentos.git.workspaces.enabled=false",
    ],
)
class CaseRetentionPurgeSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var caseService: CaseService

    @Autowired lateinit var cases: CaseRepository

    @Autowired lateinit var events: CaseEventService

    @Autowired lateinit var namespaces: NamespaceRepository

    @Autowired lateinit var store: CaseErasureStore

    @Autowired lateinit var hardDeleter: CaseHardDeleter

    @Autowired lateinit var driver: Driver

    private val now = Instant.parse("2026-12-05T12:00:00Z")
    private val days = { n: Long -> Duration.ofDays(n) }

    private fun purge(
        maxAgeDays: Int = 30,
        onlyPersonal: Boolean = false,
        dryRun: Boolean = false,
    ) = CaseRetentionPurge(
        RetentionConfigProperties(
            enabled = true,
            caseMaxAgeDays = maxAgeDays,
            onlyPersonalIntegrations = onlyPersonal,
            dryRun = dryRun,
        ),
        store,
        cases,
        caseService,
        hardDeleter,
    )

    /** A case created [createdAgo] before [now], which [metadata] dates: what [Case.metadata] says is what is stored. */
    private fun case(
        namespace: Namespace,
        createdAgo: Duration,
        parent: Case? = null,
        personal: Boolean = false,
    ) = cases.save(
        Case(
            metadata = EntityMetadata(created = now.minus(createdAgo)),
            namespaceId = namespace.id,
            status = CaseStatus.IDLE,
            parentCaseId = parent?.id,
            usedPersonalIntegration = personal,
        ),
    ).also { created -> parent?.let { cases.linkParentToChild(it.id, created.id) } }

    /** A message of [case] written [ago] before [now]: the last activity of the family moves with it. */
    private fun activity(
        case: Case,
        ago: Duration,
    ) = events.create(
        MessageEvent(
            namespaceId = case.namespaceId,
            caseId = case.id,
            timestamp = now.minus(ago),
            actor = Actor(id = UUID.randomUUID().toString(), displayName = "Someone", role = ActorRole.USER),
            content = listOf(MessageContent.Text("hello")),
        ),
    )

    private fun exists(case: Case) = cases.findByIds(listOf(case.id), withRemoved = true).isNotEmpty()

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "retention is off by default, and then no purge bean and no job exist" {
            RetentionConfigProperties().enabled shouldBe false
            RetentionConfigProperties().dryRun shouldBe false
            RetentionConfigProperties().onlyPersonalIntegrations shouldBe false
            applicationContext.getBeanNamesForType(CaseRetentionPurge::class.java).toList() shouldBe emptyList()
            applicationContext.getBeanNamesForType(CaseRetentionJob::class.java).toList() shouldBe emptyList()
        }

        "old cases are purged and recent ones kept" {
            val ns = namespaces.save(Namespace(name = "retention"))
            val old = case(ns, days(90)).also { activity(it, days(90)) }
            val recent = case(ns, days(5)).also { activity(it, days(5)) }

            val report = purge().purge(now)

            exists(old) shouldBe false
            exists(recent) shouldBe true
            report.erased shouldBe 1
            report.kept shouldBe 0 // the recent case was not even old enough to be looked at
            report.scanned shouldBe 1
        }

        "the age is the last activity, not the creation: an old case with a recent message is kept" {
            val ns = namespaces.save(Namespace(name = "retention-activity"))
            val revived = case(ns, days(200)).also { activity(it, days(200)); activity(it, days(2)) }
            val dormant = case(ns, days(200)).also { activity(it, days(60)) }

            val report = purge().purge(now)

            exists(revived) shouldBe true
            exists(dormant) shouldBe false
            report.scanned shouldBe 2
            report.kept shouldBe 1
            report.erased shouldBe 1
        }

        "a recent message in a sub-case keeps the whole family" {
            val ns = namespaces.save(Namespace(name = "retention-family"))
            val root = case(ns, days(120)).also { activity(it, days(120)) }
            val child = case(ns, days(119), parent = root).also { activity(it, days(1)) }

            purge().purge(now).erased shouldBe 0

            exists(root) shouldBe true
            exists(child) shouldBe true
        }

        "a family is purged with its sub-cases" {
            val ns = namespaces.save(Namespace(name = "retention-subcases"))
            val root = case(ns, days(120)).also { activity(it, days(120)) }
            val child = case(ns, days(119), parent = root).also { activity(it, days(100)) }
            val grandChild = case(ns, days(118), parent = child).also { activity(it, days(100)) }

            val report = purge().purge(now)

            listOf(root, child, grandChild).forEach { exists(it) shouldBe false }
            report.erased shouldBe 1
        }

        "a case without any event is aged from its creation" {
            val ns = namespaces.save(Namespace(name = "retention-empty"))
            val emptyOld = case(ns, days(45))
            val emptyNew = case(ns, days(3))

            purge().purge(now)

            exists(emptyOld) shouldBe false
            exists(emptyNew) shouldBe true
        }

        "an already soft-deleted case is purged too: the ordinary deletion left its data stored" {
            val ns = namespaces.save(Namespace(name = "retention-soft"))
            val deleted = case(ns, days(90)).also { activity(it, days(90)) }
            caseService.delete(deleted.id) shouldBe true

            purge().purge(now).erased shouldBe 1

            exists(deleted) shouldBe false
        }

        "with only-personal-integrations, only the families that used a personal integration are purged" {
            val ns = namespaces.save(Namespace(name = "retention-personal"))
            val personal = case(ns, days(90), personal = true).also { activity(it, days(90)) }
            val shared = case(ns, days(90)).also { activity(it, days(90)) }
            val withPersonalChild = case(ns, days(90)).also { activity(it, days(90)) }
            val personalChild = case(ns, days(89), parent = withPersonalChild, personal = true).also { activity(it, days(89)) }

            val report = purge(onlyPersonal = true).purge(now)

            exists(personal) shouldBe false
            exists(shared) shouldBe true
            // The flag of a sub-case counts for its whole family.
            exists(withPersonalChild) shouldBe false
            exists(personalChild) shouldBe false
            report.erased shouldBe 2
            report.kept shouldBe 1
        }

        "without the personal filter, a case that never used a personal integration is purged like any other" {
            val ns = namespaces.save(Namespace(name = "retention-no-filter"))
            val shared = case(ns, days(90)).also { activity(it, days(90)) }

            purge(onlyPersonal = false).purge(now)

            exists(shared) shouldBe false
        }

        "a dry run counts what would be purged and removes nothing" {
            val ns = namespaces.save(Namespace(name = "retention-dry"))
            val old = case(ns, days(90)).also { activity(it, days(90)) }
            val recent = case(ns, days(2)).also { activity(it, days(2)) }

            val report = purge(dryRun = true).purge(now)

            report.dryRun shouldBe true
            report.eligible shouldBe 1
            report.erased shouldBe 0
            exists(old) shouldBe true
            exists(recent) shouldBe true
            // Nothing at all changed: the events are still there.
            events.findByParent(old.id).size shouldBe 1
        }

        "a second run finds nothing left to purge" {
            val ns = namespaces.save(Namespace(name = "retention-twice"))
            case(ns, days(90)).also { activity(it, days(90)) }

            purge().purge(now).erased shouldBe 1
            val again = purge().purge(now)

            again.scanned shouldBe 0
            again.erased shouldBe 0
        }

        "families beyond the first page are purged too, and the pages follow each other without skipping one" {
            val ns = namespaces.save(Namespace(name = "retention-pages"))
            val many = (1..7).map { case(ns, days(90 + it.toLong())) }

            val report = purge().purge(now, pageSize = 3)

            report.scanned shouldBe 7
            report.erased shouldBe 7
            many.none { exists(it) } shouldBe true
        }

        "a run stops cleanly when the thread is interrupted" {
            val ns = namespaces.save(Namespace(name = "retention-interrupt"))
            val old = case(ns, days(90))

            Thread.currentThread().interrupt()
            val report = try {
                purge().purge(now)
            } finally {
                Thread.interrupted()
            }

            report.erased shouldBe 0
            exists(old) shouldBe true
        }

        "the settings refuse a missing or non-positive age when enabled, and accept anything when disabled" {
            listOf<Int?>(null, 0, -3).forEach {
                io.kotest.assertions.throwables.shouldThrow<IllegalArgumentException> {
                    RetentionConfigProperties(enabled = true, caseMaxAgeDays = it)
                }
            }
            RetentionConfigProperties(enabled = false, caseMaxAgeDays = null).enabled shouldBe false
            RetentionConfigProperties(enabled = true, caseMaxAgeDays = 1).maxAge shouldBe Duration.ofDays(1)
        }

        "only one instance runs the purge of a given day" {
            val claim = RetentionSlotClaim(neo4jClient)

            claim.claim("2026-12-05") shouldBe true
            claim.claim("2026-12-05") shouldBe false
            // Another instance has its own object but the same database: it finds the day taken.
            RetentionSlotClaim(neo4jClient).claim("2026-12-05") shouldBe false
            claim.claim("2026-12-06") shouldBe true
        }

        "the job purges once a day: a second run the same day, or from another instance, does nothing" {
            val ns = namespaces.save(Namespace(name = "retention-job"))
            val old = case(ns, days(90)).also { activity(it, days(90)) }
            val clock = java.time.Clock.fixed(now, java.time.ZoneOffset.UTC)
            fun job() =
                CaseRetentionJob(
                    RetentionConfigProperties(enabled = true, caseMaxAgeDays = 30),
                    purge(),
                    neo4jClient,
                    clock,
                )

            val first = job().runOnce()
            val second = job().runOnce()

            first?.erased shouldBe 1
            second shouldBe null
            exists(old) shouldBe false
        }
    }

    @Autowired lateinit var applicationContext: org.springframework.context.ApplicationContext

    @Autowired lateinit var neo4jClient: org.springframework.data.neo4j.core.Neo4jClient
}
