package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldNotContainAnyOf
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.git.CaseResourceStatus
import io.whozoss.agentos.git.WorkEnvironment
import io.whozoss.agentos.git.WorkEnvironmentCursor
import io.whozoss.agentos.git.WorkEnvironmentNodeNeo4jRepository
import io.whozoss.agentos.git.WorkEnvironmentService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.data.neo4j.repository.query.Query
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@TestPropertySource(properties = ["agentos.git.workspaces.enabled=true"])
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jWorkEnvironmentPaginationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)
    @Autowired lateinit var environments: WorkEnvironmentService
    @Autowired lateinit var driver: Driver

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "equal timestamps use the ID as a tie breaker even when the previous page disappears" {
            val created = Instant.parse("2026-01-01T00:00:00Z")
            val namespace = UUID.randomUUID()
            fun row(id: Long, status: CaseResourceStatus = CaseResourceStatus.READY) =
                WorkEnvironment(metadata = EntityMetadata(id = UUID(0, id)),
                    createdForCaseId = UUID.randomUUID(), namespaceId = namespace,
                    integrationConfigId = UUID.randomUUID(), status = status)
            // Creation dates are audited on insert: set them in the database to control the order.
            fun createdAt(time: Instant, vararg ids: Long) =
                driver.session().use { session ->
                    session.run(
                        "MATCH (e:WorkEnvironment) WHERE e.id IN ${'$'}ids SET e.created = datetime(${'$'}time)",
                        mapOf("ids" to ids.map { UUID(0, it).toString() }, "time" to time.toString()),
                    ).consume()
                }
            val rows = listOf(row(6), row(2), row(4), row(1), row(3), row(5))
            rows.forEach { environments.create(it) }
            environments.create(row(7, status = CaseResourceStatus.FAILED))
            environments.create(row(8)).also { environments.delete(it.id) }
            // An earlier timestamp sorts first even with an ID above every other row.
            environments.create(row(9))
            createdAt(created, 1, 2, 3, 4, 5, 6, 7, 8)
            createdAt(created.minusSeconds(1), 9)
            val first = environments.findByStatusIn(listOf(CaseResourceStatus.READY), 3)
            first.map { it.id } shouldBe listOf(UUID(0, 9), UUID(0, 1), UUID(0, 2))
            val cursor = WorkEnvironmentCursor.after(first.last())
            first.forEach { environments.delete(it.id) }
            val second = environments.findByStatusIn(listOf(CaseResourceStatus.READY), 3, cursor)
            second.map { it.id } shouldBe listOf(UUID(0, 3), UUID(0, 4), UUID(0, 5))
            environments.markStatus(second.last().id, CaseResourceStatus.REMOVED)
            val third = environments.findByStatusIn(listOf(CaseResourceStatus.READY), 3,
                WorkEnvironmentCursor.after(second.last()))
            third.map { it.id } shouldBe listOf(UUID(0, 6))
            environments.findByStatusIn(listOf(CaseResourceStatus.READY), 3,
                WorkEnvironmentCursor.after(third.last())) shouldBe emptyList()
        }

        "bounded pages reach environments beyond the former oldest ten thousand prefix" {
            val expected = (1L..10_007L).map { UUID(0, it) }
            driver.session().use { session ->
                session.run(
                    """
                    UNWIND ${'$'}ids AS id
                    CREATE (:WorkEnvironment:ActiveWorkEnvironment {
                        id: id, createdForCaseId: id, name: 'Environment', method: 'WORKTREE',
                        namespaceId: ${'$'}namespace, integrationConfigId: ${'$'}config,
                        status: 'READY', created: datetime('2026-01-01T00:00:00Z'),
                        modified: datetime('2026-01-01T00:00:00Z')
                    })
                    """.trimIndent(),
                    mapOf("ids" to expected.map { it.toString() }, "namespace" to UUID.randomUUID().toString(),
                        "config" to UUID.randomUUID().toString()),
                ).consume()
            }
            val first = environments.findByStatusIn(listOf(CaseResourceStatus.READY), 5_000)
            val second = environments.findByStatusIn(listOf(CaseResourceStatus.READY), 5_000,
                WorkEnvironmentCursor.after(first.last()))
            val third = environments.findByStatusIn(listOf(CaseResourceStatus.READY), 5_000,
                WorkEnvironmentCursor.after(second.last()))
            listOf(first.size, second.size, third.size) shouldBe listOf(5_000, 5_000, 7)
            (first + second + third).map { it.id } shouldBe expected
        }

        "a first page seeks on status and the next pages walk the creation order without a sort" {
            // Operator and index of each step of the plan Neo4j chooses for a repository query.
            fun plan(method: String, params: Map<String, Any>): List<String> {
                val query =
                    WorkEnvironmentNodeNeo4jRepository::class.java.methods
                        .single { it.name == method }
                        .getAnnotation(Query::class.java)
                        .value
                val root = driver.session().use { it.run("EXPLAIN $query", params).consume().plan() }
                return generateSequence(listOf(root)) { level -> level.flatMap { it.children() }.ifEmpty { null } }
                    .flatten()
                    .map { "${it.operatorType().substringBefore('@')} ${it.arguments()["Details"]?.asString()}" }
                    .toList()
            }
            val statuses = CaseResourceStatus.entries.filter { it != CaseResourceStatus.REMOVED }.map { it.name }
            val first = plan("findActiveByStatusIn", mapOf("statuses" to statuses, "limit" to 5))
            first.single { it.startsWith("NodeIndexSeek") } shouldContain "(status, created)"
            val next =
                plan(
                    "findActiveByStatusInAfter",
                    mapOf(
                        "statuses" to statuses,
                        "limit" to 5,
                        "afterCreated" to Instant.parse("2026-01-01T00:00:00Z").atZone(ZoneOffset.UTC),
                        "afterId" to UUID(0, 1).toString(),
                    ),
                )
            next.single { it.startsWith("NodeIndexSeek") } shouldContain "(created, id)"
            next.map { it.substringBefore(' ') } shouldNotContainAnyOf listOf("Sort", "PartialSort", "Top", "PartialTop")
        }
    }
}
