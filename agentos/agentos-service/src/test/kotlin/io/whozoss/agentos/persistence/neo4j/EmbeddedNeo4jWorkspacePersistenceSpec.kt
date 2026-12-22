package io.whozoss.agentos.persistence.neo4j

import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.git.CaseResourceStatus
import io.whozoss.agentos.git.GitRepositorySettings
import io.whozoss.agentos.git.GitWorkspaceSummary
import io.whozoss.agentos.git.BranchState
import io.whozoss.agentos.git.PrState
import io.whozoss.agentos.git.SetupState
import io.whozoss.agentos.git.WorkEnvironment
import io.whozoss.agentos.git.WorkEnvironmentSchemaInitializer
import io.whozoss.agentos.git.WorkEnvironmentService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.time.Instant
import java.util.UUID

@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@TestPropertySource(properties = ["agentos.git.workspaces.enabled=true"])
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jWorkspacePersistenceSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)
    @Autowired lateinit var cases: CaseRepository
    @Autowired lateinit var namespaces: NamespaceRepository
    @Autowired lateinit var environments: WorkEnvironmentService
    @Autowired lateinit var caseService: CaseService
    @Autowired lateinit var driver: Driver
    @Autowired lateinit var schema: WorkEnvironmentSchemaInitializer

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        fun settings(namespaceId: UUID) = GitRepositorySettings(
            configId = UUID.randomUUID(), namespaceId = namespaceId, repositoryUrl = "https://forge.example/org/project.git",
            mainBranch = "develop", serviceAuthSettingId = UUID.randomUUID(), autoWorktreeForRootCases = true,
            setupCommand = "pnpm install --ignore-scripts",
        )

        fun environment(id: UUID, namespaceId: UUID = UUID.randomUUID()) =
            WorkEnvironment(metadata = EntityMetadata(id = id), createdForCaseId = id, namespaceId = namespaceId,
                integrationConfigId = UUID.randomUUID())

        "environments roundtrip lifecycle and settings independently of the case title" {
            val ns = namespaces.save(Namespace(name = "workspace"))
            val root = cases.save(Case(namespaceId = ns.id, title = "Case title"))
            val value = environments.create(WorkEnvironment(metadata = EntityMetadata(id = root.id), createdForCaseId = root.id,
                namespaceId = ns.id, integrationConfigId = UUID.randomUUID(), status = CaseResourceStatus.READY,
                name = "A name of its own", settings = settings(ns.id), branchName = "chosen-by-agent", setup = SetupState.COMPLETED,
                summary = GitWorkspaceSummary(branchState = BranchState.PUSHED, prState = PrState.OPEN, prNumber = 42,
                    observedAt = Instant.parse("2026-10-06T08:00:00Z"))))
            environments.findActiveById(root.id) shouldBe value
            environments.findActiveById(root.id)?.settings?.setupCommand shouldBe "pnpm install --ignore-scripts"
            environments.findActiveById(root.id)?.name shouldBe "A name of its own"
        }

        fun activeLabels(id: UUID): Int =
            driver.session().use { session ->
                session.run("MATCH (e:ActiveWorkEnvironment {id: \$id}) RETURN count(e) AS n", mapOf("id" to id.toString()))
                    .single()["n"].asInt()
            }

        "an environment whose stored settings cannot be read is still listed, without settings" {
            val namespaceId = UUID.randomUUID()
            val unreadable = environments.create(environment(UUID.randomUUID(), namespaceId).copy(settings = settings(namespaceId)))
            val readable = environments.create(environment(UUID.randomUUID(), namespaceId).copy(settings = settings(namespaceId)))
            driver.session().use { session ->
                session.run("MATCH (e:WorkEnvironment {id: \$id}) SET e.settingsJson = '{not json'", mapOf("id" to unreadable.id.toString()))
                    .consume()
            }

            environments.findByParent(namespaceId).associate { it.id to it.settings } shouldBe
                mapOf(unreadable.id to null, readable.id to readable.settings)
        }

        "an active environment carries the Active label and the database refuses a second one with the same id" {
            val id = UUID.randomUUID()
            val original = environments.create(environment(id))
            activeLabels(original.id) shouldBe 1
            environments.update(original.copy(status = CaseResourceStatus.READY))
            activeLabels(original.id) shouldBe 1
            // The id is the key: a second create for the same id is a stale write, and the unique constraint backs it.
            shouldThrowAny { environments.create(environment(id)) }
            environments.delete(original.id) shouldBe true
            activeLabels(original.id) shouldBe 0
            environments.findActiveById(id) shouldBe null
            // The soft-deleted row is still readable when asked for.
            environments.findByIds(listOf(id), withRemoved = true).single().metadata.removed shouldBe true
        }

        "the worker's environment sweeps are served by an index on status and creation" {
            driver.session().use { session ->
                val index =
                    session
                        .run(
                            "SHOW INDEXES YIELD name, labelsOrTypes, properties " +
                                "WHERE name = 'work_environment_active_status' RETURN labelsOrTypes, properties",
                        ).single()
                index["labelsOrTypes"].asList { it.asString() } shouldBe listOf("ActiveWorkEnvironment")
                index["properties"].asList { it.asString() } shouldBe listOf("status", "created")
            }
        }

        "deleting a namespace's environments removes their Active label" {
            val namespaceId = UUID.randomUUID()
            val rows = listOf(environments.create(environment(UUID.randomUUID(), namespaceId)), environments.create(environment(UUID.randomUUID(), namespaceId)))
            environments.deleteByParent(namespaceId) shouldBe 2
            rows.map { activeLabels(it.id) } shouldBe listOf(0, 0)
            environments.findByParent(namespaceId) shouldBe emptyList()
        }

        "each write keeps the creation date and moves the modification date" {
            val original = environments.create(environment(UUID.randomUUID()))
            Thread.sleep(5)
            val ready = environments.update(original.copy(status = CaseResourceStatus.READY))
            val stored = environments.findActiveById(original.id)!!
            stored.metadata.created shouldBe original.metadata.created
            stored.metadata.modified shouldBeGreaterThan original.metadata.modified
            ready.status shouldBe CaseResourceStatus.READY
        }

        "the cases of an environment are found by their environmentId only, removed ones when asked, with no walk up the hierarchy" {
            val ns = namespaces.save(Namespace(name = "hierarchy"))
            val environmentId = UUID.randomUUID()
            val root = cases.save(Case(namespaceId = ns.id, environmentId = environmentId))
            // A sub-case that carries no environmentId is not a user of the environment, whatever its parent is.
            val withoutIt = cases.save(Case(namespaceId = ns.id, parentCaseId = root.id))
            val child = cases.save(Case(namespaceId = ns.id, parentCaseId = root.id, environmentId = environmentId))
            val removed = cases.save(Case(namespaceId = ns.id, environmentId = environmentId).let { it.copy(metadata = it.metadata.copy(removed = true)) })
            cases.save(Case(namespaceId = ns.id, environmentId = UUID.randomUUID()))

            cases.findByEnvironmentId(environmentId).map { it.id }.toSet() shouldBe setOf(root.id, child.id)
            cases.findByEnvironmentId(environmentId, withRemoved = true).map { it.id }.toSet() shouldBe
                setOf(root.id, child.id, removed.id)
            cases.findByEnvironmentId(environmentId).none { it.id == withoutIt.id } shouldBe true
            cases.findByEnvironmentId(UUID.randomUUID()) shouldBe emptyList()
        }

        "the environmentId of a case is stored, read back, and indexed" {
            val ns = namespaces.save(Namespace(name = "stored"))
            val environmentId = UUID.randomUUID()
            val saved = cases.save(Case(namespaceId = ns.id, environmentId = environmentId))

            cases.findByIds(listOf(saved.id)).single().environmentId shouldBe environmentId
            cases.save(Case(namespaceId = ns.id)).environmentId shouldBe null
            driver.session().use { session ->
                session.run("SHOW INDEXES YIELD name WHERE name = 'case_environment_id' RETURN count(*) AS n")
                    .single()["n"].asInt() shouldBe 1
            }
        }

        "a sub-case created through the service starts in the environment of its parent" {
            val ns = namespaces.save(Namespace(name = "inheritance"))
            val environmentId = UUID.randomUUID()
            val parent = cases.save(Case(namespaceId = ns.id, environmentId = environmentId))

            val child = caseService.create(Case(namespaceId = ns.id, parentCaseId = parent.id))
            // Not the namespace root, and not whatever a client tried to give it.
            val tampered = caseService.create(Case(namespaceId = ns.id, parentCaseId = parent.id, environmentId = UUID.randomUUID()))

            child.environmentId shouldBe environmentId
            tampered.environmentId shouldBe environmentId
            cases.findByIds(listOf(child.id)).single().environmentId shouldBe environmentId
        }

        "a case on the namespace root creates sub-cases on the namespace root" {
            val ns = namespaces.save(Namespace(name = "root"))
            val parent = caseService.create(Case(namespaceId = ns.id))

            caseService.create(Case(namespaceId = ns.id, parentCaseId = parent.id)).environmentId shouldBe null
        }

        "a client cannot choose the environment of a top-level case" {
            val ns = namespaces.save(Namespace(name = "choose"))

            caseService.create(Case(namespaceId = ns.id, environmentId = UUID.randomUUID())).environmentId shouldBe null
        }

        "a stale write is refused instead of overwriting a newer one" {
            val original = environments.create(environment(UUID.randomUUID()))
            environments.update(original.copy(status = CaseResourceStatus.PREPARING))
            shouldThrowAny { environments.update(original.copy(status = CaseResourceStatus.READY)) }
            environments.findActiveById(original.id)?.status shouldBe CaseResourceStatus.PREPARING
        }

        "an environment is found by its namespace through an index" {
            driver.session().use { session ->
                session.run("SHOW INDEXES YIELD name WHERE name = 'work_environment_namespace_lookup' RETURN count(*) AS n")
                    .single()["n"].asInt() shouldBe 1
            }
        }

        "the schema initialiser is idempotent" {
            schema.ensureSchema()
            schema.ensureSchema()
            driver.session().use { session ->
                session.run("SHOW CONSTRAINTS YIELD name WHERE name = 'work_environment_id_unique' RETURN count(*) AS n")
                    .single()["n"].asInt() shouldBe 1
            }
        }
    }
}
