package io.whozoss.agentos.persistence.neo4j

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.git.BuildMethod
import io.whozoss.agentos.git.CaseResourceStatus
import io.whozoss.agentos.git.SetupState
import io.whozoss.agentos.git.WorkEnvironmentMigration
import io.whozoss.agentos.git.WorkEnvironmentService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.time.Instant
import java.util.UUID

/**
 * The migration of the `CaseResourceBinding` nodes of the previous version into work environments (#2242, step 2).
 *
 * The point of the step is that nothing changes for an equipped family: the environment takes the id of the root case,
 * so every name derived from it (path, Git registration, refs, locks) stays the one the binding had. These specs
 * write the legacy nodes as the previous version stored them, with raw Cypher, then migrate.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@TestPropertySource(properties = ["agentos.git.workspaces.enabled=true"])
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jWorkEnvironmentMigrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var cases: CaseRepository
    @Autowired lateinit var namespaces: NamespaceRepository
    @Autowired lateinit var environments: WorkEnvironmentService
    @Autowired lateinit var migration: WorkEnvironmentMigration
    @Autowired lateinit var driver: Driver

    /** A binding as the previous version stored it. */
    private fun legacyBinding(
        rootCaseId: UUID,
        namespaceId: UUID,
        status: String = "READY",
        worktreePath: String? = null,
        active: Boolean = true,
        id: UUID = UUID.randomUUID(),
        removed: Boolean? = null,
        extra: Map<String, Any?> = emptyMap(),
    ): UUID {
        val properties =
            mapOf<String, Any?>(
                "id" to id.toString(),
                "rootCaseId" to rootCaseId.toString(),
                "namespaceId" to namespaceId.toString(),
                "integrationConfigId" to UUID.randomUUID().toString(),
                "status" to status,
                "branchName" to "agent-branch",
                "baseSha" to "a".repeat(40),
                "failureReason" to null,
                // The stored form of a complete snapshot, as the previous version wrote it.
                "settingsJson" to
                    """{"autoWorktreeForRootCases":true,"configId":"${UUID.randomUUID()}","mainBranch":"develop","namespaceId":"$namespaceId",""" +
                    """"repositoryUrl":"https://forge.example/org/project.git","serviceAuthSettingId":"${UUID.randomUUID()}","setupCommand":null}""",
                "summaryJson" to """{"prState":"OPEN","prNumber":42}""",
                "cleanupReason" to null,
                "setupState" to "COMPLETED",
                "worktreePath" to worktreePath,
                "configPathInRepository" to (if (worktreePath == null) null else ".agentos"),
                "version" to 3L,
                "createdBy" to UUID.randomUUID().toString(),
                "modifiedBy" to UUID.randomUUID().toString(),
                "removed" to removed,
            ) + extra
        val labels = if (active) "CaseResourceBinding:ActiveCaseResourceBinding" else "CaseResourceBinding"
        driver.session().use { session ->
            session.run(
                "CREATE (b:$labels) SET b = \$properties, b.created = datetime('2026-01-01T00:00:00Z'), b.modified = datetime('2026-01-02T00:00:00Z')",
                mapOf("properties" to properties.filterValues { it != null }),
            ).consume()
        }
        return id
    }

    private fun sourceProperty(
        bindingId: UUID,
        property: String,
    ): Any? =
        driver.session().use { session ->
            session.run(
                "MATCH (b:CaseResourceBinding {id: \$id}) RETURN b.\$property AS value".replace("\$property", property),
                mapOf("id" to bindingId.toString()),
            ).single()["value"].asObject()
        }

    private fun bindingCount(): Int =
        driver.session().use { it.run("MATCH (b:CaseResourceBinding) RETURN count(b) AS n").single()["n"].asInt() }

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "a legacy binding and a binding of the new layout become environments with the id of their root case, every field kept" {
            val ns = namespaces.save(Namespace(name = "migration"))
            val legacyRoot = cases.save(Case(namespaceId = ns.id, title = "Corriger les exports"))
            val newRoot = cases.save(Case(namespaceId = ns.id, title = "x".repeat(300)))
            legacyBinding(legacyRoot.id, ns.id, status = "FAILED", worktreePath = null, extra = mapOf("failureReason" to "clone refused"))
            legacyBinding(newRoot.id, ns.id, worktreePath = "/srv/clone-worktrees/${newRoot.id}")

            val result = migration.migrate()

            result.environments shouldBe 2L
            val legacy = environments.findActiveById(legacyRoot.id).shouldNotBeNull()
            legacy.id shouldBe legacyRoot.id
            legacy.createdForCaseId shouldBe legacyRoot.id
            legacy.method shouldBe BuildMethod.WORKTREE
            legacy.name shouldBe "Corriger les exports"
            legacy.status shouldBe CaseResourceStatus.FAILED
            legacy.failureReason shouldBe "clone refused"
            legacy.worktreePath.shouldBeNull()
            legacy.configPathInRepository.shouldBeNull()
            legacy.branchName shouldBe "agent-branch"
            legacy.baseSha shouldBe "a".repeat(40)
            legacy.setup shouldBe SetupState.COMPLETED
            legacy.summary?.prNumber shouldBe 42
            legacy.settings?.namespaceId shouldBe ns.id
            legacy.metadata.created shouldBe Instant.parse("2026-01-01T00:00:00Z")
            legacy.metadata.modified shouldBe Instant.parse("2026-01-02T00:00:00Z")
            legacy.metadata.version shouldBe 3L
            legacy.namespaceId shouldBe ns.id

            val relocated = environments.findActiveById(newRoot.id).shouldNotBeNull()
            relocated.worktreePath shouldBe "/srv/clone-worktrees/${newRoot.id}"
            relocated.configPathInRepository shouldBe ".agentos"
            relocated.status shouldBe CaseResourceStatus.READY
            // The title is cut, never left out.
            relocated.name shouldBe "x".repeat(120)
        }

        "an environment of a root case whose title is gone is named after the start of its id" {
            val ns = namespaces.save(Namespace(name = "migration-name"))
            val rootId = UUID.randomUUID() // No case node: only the binding survived.
            legacyBinding(rootId, ns.id)

            migration.migrate()

            environments.findActiveById(rootId)!!.name shouldBe "Environment ${rootId.toString().take(8)}"
        }

        "the root case and every case below it carry the environment, with or without the PARENT_OF edge, deleted ones included" {
            val ns = namespaces.save(Namespace(name = "family"))
            val root = cases.save(Case(namespaceId = ns.id))
            val withEdge = cases.save(Case(namespaceId = ns.id, parentCaseId = root.id))
            cases.linkParentToChild(root.id, withEdge.id)
            // Historical records may carry parentCaseId without the PARENT_OF graph edge.
            val withoutEdge = cases.save(Case(namespaceId = ns.id, parentCaseId = root.id))
            // Below a deleted case, through the property only: the deleted case must not cut its descendants off.
            val deleted = cases.save(Case(namespaceId = ns.id, parentCaseId = withEdge.id).let { it.copy(metadata = it.metadata.copy(removed = true)) })
            val belowDeleted = cases.save(Case(namespaceId = ns.id, parentCaseId = deleted.id, status = CaseStatus.KILLED))
            val ordinary = cases.save(Case(namespaceId = ns.id))
            val ordinaryChild = cases.save(Case(namespaceId = ns.id, parentCaseId = ordinary.id))
            legacyBinding(root.id, ns.id)

            val result = migration.migrate()

            fun environmentOf(case: Case) = cases.findByIds(listOf(case.id), withRemoved = true).single().environmentId
            listOf(root, withEdge, withoutEdge, deleted, belowDeleted).forEach { environmentOf(it) shouldBe root.id }
            // An ordinary family stays on the namespace root.
            environmentOf(ordinary).shouldBeNull()
            environmentOf(ordinaryChild).shouldBeNull()
            result.cases shouldBe 5L
            cases.findByEnvironmentId(root.id, withRemoved = true).map { it.id }.toSet() shouldBe
                setOf(root.id, withEdge.id, withoutEdge.id, deleted.id, belowDeleted.id)
        }

        "the family of a binding never reaches into another namespace, nor takes a case from another environment" {
            val ns = namespaces.save(Namespace(name = "mine"))
            val other = namespaces.save(Namespace(name = "other"))
            val root = cases.save(Case(namespaceId = ns.id))
            val foreign = cases.save(Case(namespaceId = other.id, parentCaseId = root.id))
            val elsewhere = UUID.randomUUID()
            val taken = cases.save(Case(namespaceId = ns.id, parentCaseId = root.id, environmentId = elsewhere))
            legacyBinding(root.id, ns.id)

            migration.migrate()

            cases.findByIds(listOf(foreign.id)).single().environmentId.shouldBeNull()
            cases.findByIds(listOf(taken.id)).single().environmentId shouldBe elsewhere
        }

        "a second run changes nothing, and the source bindings are marked and still there" {
            val ns = namespaces.save(Namespace(name = "idempotent"))
            val root = cases.save(Case(namespaceId = ns.id))
            val child = cases.save(Case(namespaceId = ns.id, parentCaseId = root.id))
            val bindingId = legacyBinding(root.id, ns.id, worktreePath = "/srv/trees/${root.id}")
            migration.migrate().let { it.environments to it.cases } shouldBe (1L to 2L)
            val migrated = environments.findActiveById(root.id)!!

            val again = migration.migrate()

            again.environments shouldBe 0L
            again.cases shouldBe 0L
            environments.findActiveById(root.id) shouldBe migrated
            cases.findByIds(listOf(child.id)).single().environmentId shouldBe root.id
            // The source is untouched apart from the marks, so a rollback finds the binding as it was.
            bindingCount() shouldBe 1
            sourceProperty(bindingId, "migratedToWorkEnvironment") shouldBe true
            sourceProperty(bindingId, "casesLinkedToWorkEnvironment") shouldBe true
            sourceProperty(bindingId, "status") shouldBe "READY"
            sourceProperty(bindingId, "worktreePath") shouldBe "/srv/trees/${root.id}"
            sourceProperty(bindingId, "version") shouldBe 3L
        }

        "a run interrupted after the environments were written finishes the cases on the next start" {
            val ns = namespaces.save(Namespace(name = "interrupted"))
            val root = cases.save(Case(namespaceId = ns.id))
            val child = cases.save(Case(namespaceId = ns.id, parentCaseId = root.id))
            val bindingId = legacyBinding(root.id, ns.id)
            migration.migrate()
            // As if the process had stopped between the two phases: the cases are not stamped, the mark is not set.
            driver.session().use { session ->
                session.run("MATCH (c:Case) WHERE c.id IN \$ids REMOVE c.environmentId", mapOf("ids" to listOf(root.id.toString(), child.id.toString()))).consume()
                session.run("MATCH (b:CaseResourceBinding {id: \$id}) REMOVE b.casesLinkedToWorkEnvironment", mapOf("id" to bindingId.toString())).consume()
            }

            val result = migration.migrate()

            result.environments shouldBe 0L
            result.cases shouldBe 2L
            cases.findByIds(listOf(child.id)).single().environmentId shouldBe root.id
        }

        "a case created after the migration in a migrated family inherits the environment of its parent" {
            val ns = namespaces.save(Namespace(name = "after"))
            val root = cases.save(Case(namespaceId = ns.id))
            legacyBinding(root.id, ns.id)
            migration.migrate()

            val migratedRoot = cases.findByIds(listOf(root.id)).single()

            migratedRoot.environmentId shouldBe root.id
            environments.findActiveById(migratedRoot.environmentId!!).shouldNotBeNull()
        }

        "a deleted binding becomes a removed environment under its own id, and does not take the id of its root case" {
            val ns = namespaces.save(Namespace(name = "audit"))
            val root = cases.save(Case(namespaceId = ns.id))
            // The previous version let a root case own one active binding, and keep removed ones as audit rows.
            val oldBindingId = legacyBinding(root.id, ns.id, status = "REMOVED", active = false, removed = true)
            legacyBinding(root.id, ns.id)

            migration.migrate()

            val audit = environments.findByIds(listOf(oldBindingId), withRemoved = true).single()
            audit.metadata.removed shouldBe true
            audit.status shouldBe CaseResourceStatus.REMOVED
            audit.createdForCaseId shouldBe root.id
            environments.findActiveById(oldBindingId).shouldBeNull()
            // The active one owns the id of the root case, which is what names its worktree.
            environments.findActiveById(root.id).shouldNotBeNull().status shouldBe CaseResourceStatus.READY
            cases.findByIds(listOf(root.id)).single().environmentId shouldBe root.id
            driver.session().use { session ->
                session.run("MATCH (e:ActiveWorkEnvironment) RETURN count(e) AS n").single()["n"].asInt() shouldBe 1
            }
        }

        "two active bindings for one root case stop the migration before anything is written" {
            val ns = namespaces.save(Namespace(name = "duplicate"))
            val root = cases.save(Case(namespaceId = ns.id))
            legacyBinding(root.id, ns.id)
            legacyBinding(root.id, ns.id)

            val error = shouldThrow<IllegalStateException> { migration.migrate() }

            error.message!!.contains("more than one active workspace binding") shouldBe true
            environments.findActiveById(root.id).shouldBeNull()
            cases.findByIds(listOf(root.id)).single().environmentId.shouldBeNull()
        }

        "a binding written before the version and setup-state backfills of the previous release still migrates" {
            val ns = namespaces.save(Namespace(name = "older"))
            val root = cases.save(Case(namespaceId = ns.id))
            val id = UUID.randomUUID()
            driver.session().use { session ->
                session.run(
                    """
                    CREATE (b:CaseResourceBinding:ActiveCaseResourceBinding {
                        id: ${'$'}id, rootCaseId: ${'$'}root, namespaceId: ${'$'}ns, integrationConfigId: ${'$'}config,
                        status: 'READY', setupStarted: true, setupCompleted: true,
                        created: datetime('2026-01-01T00:00:00Z'), modified: datetime('2026-01-01T00:00:00Z')
                    })
                    """.trimIndent(),
                    mapOf("id" to id.toString(), "root" to root.id.toString(), "ns" to ns.id.toString(), "config" to UUID.randomUUID().toString()),
                ).consume()
            }

            migration.migrate()

            val environment = environments.findActiveById(root.id).shouldNotBeNull()
            environment.setup shouldBe SetupState.COMPLETED
            environment.metadata.version shouldBe 0L
        }

        "nothing is migrated, and nothing is written, when no binding exists" {
            val ns = namespaces.save(Namespace(name = "empty"))
            val ordinary = cases.save(Case(namespaceId = ns.id))

            val result = migration.migrate()

            result.environments shouldBe 0L
            result.cases shouldBe 0L
            cases.findByIds(listOf(ordinary.id)).single().environmentId.shouldBeNull()
        }
    }
}
