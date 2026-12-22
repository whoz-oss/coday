package io.whozoss.agentos.git

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.git.GitWorktreeTestKit.originRepository
import io.whozoss.agentos.git.GitWorktreeTestKit.rawGit
import io.whozoss.agentos.git.GitWorktreeTestKit.runner
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.persistence.neo4j.Neo4jContainerSupport
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

/**
 * The proof of step 2 of #2242 on a real repository: a family equipped by the previous version, whose binding is
 * migrated into a work environment, keeps the same worktree directory, the same Git registration and the same refs,
 * and the Git tools, the status observation and the cleanup keep working on it.
 *
 * The family is built by hand with the names the previous version gave things (`<worktrees>/<root case id>`,
 * `worktrees/<root case id>`, `refs/agentos/base/<root case id>`), and stored as the `CaseResourceBinding` node it
 * was stored as, so that nothing of the new code can have chosen those names.
 */
@EnabledIf(PosixOnly::class)
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@TestPropertySource(properties = ["agentos.git.workspaces.enabled=true"])
@Import(EmbeddedNeo4jTestConfiguration::class)
class WorkEnvironmentRekeyingSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var cases: CaseRepository
    @Autowired lateinit var namespaces: NamespaceRepository
    @Autowired lateinit var environments: WorkEnvironmentService
    @Autowired lateinit var migration: WorkEnvironmentMigration
    @Autowired lateinit var driver: Driver

    /** A namespace repository, a family of one root case equipped the way the previous version did, and its binding node. */
    private class LegacyFamily(
        val storage: ExchangeStorageService,
        val root: Case,
        val child: Case,
        val worktree: Path,
        val registration: Path,
        val common: Path,
        val baseSha: String,
    )

    private fun legacyFamily(): LegacyFamily {
        val ns = namespaces.save(Namespace(name = "rekeying-${UUID.randomUUID()}"))
        val storage =
            ExchangeStorageService(
                ExchangeStorageConfigProperties(mountRoot = Files.createTempDirectory("agentos-rekeying-").toString()),
                listOf(GitMetadataEntries()),
            )
        val origin = originRepository()
        val common = storage.namespaceGitDirectory(ns.id).toAbsolutePath().normalize()
        Files.createDirectories(common.parent)
        rawGit(common.parent, "clone", "--quiet", "--bare", origin.toUri().toString(), common.fileName.toString())
        val root = cases.save(Case(namespaceId = ns.id, title = "Equipped before environments"))
        val child = cases.save(Case(namespaceId = ns.id, parentCaseId = root.id))
        cases.linkParentToChild(root.id, child.id)

        // What the previous version did, with its names.
        val baseRef = "refs/agentos/base/${root.id}"
        rawGit(common, "update-ref", baseRef, "refs/heads/main")
        val baseSha = rawGit(common, "rev-parse", baseRef).trim()
        val worktree = Files.createTempDirectory("agentos-rekeying-worktrees-").resolve(root.id.toString())
        rawGit(common, "worktree", "add", "--quiet", "--detach", worktree.toString(), baseSha)

        val settingsJson =
            """{"autoWorktreeForRootCases":true,"configId":"${UUID.randomUUID()}","mainBranch":"main","namespaceId":"${ns.id}",""" +
                """"repositoryUrl":"${origin.toUri()}","serviceAuthSettingId":"${UUID.randomUUID()}","setupCommand":null}"""
        driver.session().use { session ->
            session.run(
                """
                CREATE (b:CaseResourceBinding:ActiveCaseResourceBinding {
                    id: ${'$'}id, rootCaseId: ${'$'}id, namespaceId: ${'$'}ns, integrationConfigId: ${'$'}config,
                    status: 'READY', baseSha: ${'$'}sha, settingsJson: ${'$'}settings, setupState: 'COMPLETED',
                    worktreePath: ${'$'}worktree, configPathInRepository: '', version: 0,
                    created: datetime('2026-01-01T00:00:00Z'), modified: datetime('2026-01-01T00:00:00Z')
                })
                """.trimIndent(),
                mapOf(
                    "id" to root.id.toString(),
                    "ns" to ns.id.toString(),
                    "config" to UUID.randomUUID().toString(),
                    "sha" to baseSha,
                    "settings" to settingsJson,
                    "worktree" to worktree.toString(),
                ),
            ).consume()
        }
        return LegacyFamily(storage, root, child, worktree, common.resolve("worktrees").resolve(root.id.toString()), common, baseSha)
    }

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "a family equipped before the migration keeps its directory, its registration and its refs" {
            val family = legacyFamily()
            val registrationBefore = Files.walk(family.registration).use { paths -> paths.filter { Files.isRegularFile(it) }.count() }

            migration.migrate()

            val environment = environments.findActiveById(family.root.id).shouldNotBeNull()
            environment.id shouldBe family.root.id
            // Resolution from the root and from its sub-case, both through environmentId, to the very same directory.
            val resolver = CaseWorkspaceResolver(cases, environments, family.storage)
            val fromRoot = resolver.resolve(cases.findByIds(listOf(family.root.id)).single()).shouldNotBeNull()
            val fromChild = resolver.resolve(cases.findByIds(listOf(family.child.id)).single()).shouldNotBeNull()
            fromRoot.worktreePath shouldBe family.worktree.toAbsolutePath().normalize()
            fromChild.worktreePath shouldBe fromRoot.worktreePath
            // Nothing was moved, renamed or recreated: the registration and the base ref are the ones that were there.
            family.registration.exists() shouldBe true
            Files.walk(family.registration).use { paths -> paths.filter { Files.isRegularFile(it) }.count() } shouldBe registrationBefore
            rawGit(family.common, "rev-parse", "refs/agentos/base/${family.root.id}").trim() shouldBe family.baseSha
            rawGit(family.worktree, "rev-parse", "HEAD").trim() shouldBe family.baseSha
            // The names derived from the environment are the ones of the root case.
            family.storage.workspaceSupportDirectory(environment.namespaceId, environment.id) shouldBe
                family.storage.workspaceSupportDirectory(environment.namespaceId, family.root.id)
            family.common.worktreeRegistration(environment.id) shouldBe family.registration
        }

        "the Git tools of a migrated family are bound to its worktree and its registration, from the root and from a sub-case" {
            val family = legacyFamily()
            migration.migrate()
            val permissions = mockk<PermissionService>()
            val userId = UUID.randomUUID()
            every { permissions.hasPermission(userId.toString(), EntityType.CASE, family.root.id.toString(), Action.WRITE) } returns true
            val integration =
                GitToolsRunIntegration(
                    CaseWorkspaceResolver(cases, environments, family.storage),
                    CaseWorkspaceAccess(permissions),
                    family.storage,
                )
            val config = IntegrationConfig(namespaceId = family.root.namespaceId, name = "git", integrationType = "GIT")

            listOf(family.root, family.child).forEach { case ->
                val effective =
                    integration
                        .customize(listOf(config), AgentExecutionContext(namespaceId = case.namespaceId, caseId = case.id, userId = userId))
                        .single()

                effective.parameters!!["workingDirectory"].asText() shouldBe family.worktree.toAbsolutePath().normalize().toString()
                effective.parameters!!["gitDir"].asText() shouldBe family.registration.toString()
                effective.parameters!!["commonGitDir"].asText() shouldBe family.common.toString()
            }
        }

        "the status of a migrated family is observed in its worktree and published on its environment" {
            val family = legacyFamily()
            migration.migrate()
            val statuses =
                GitWorkspaceStatusService(
                    environments = environments,
                    storage = family.storage,
                    runner = runner,
                    accounts = mockk(relaxed = true),
                    hosting = mockk(relaxed = true),
                    clock = Clock.systemUTC(),
                )
            rawGit(family.worktree, "switch", "--quiet", "--detach", "HEAD")
            val environment = environments.findActiveById(family.root.id)!!

            val observed = statuses.refresh(environment, family.worktree.toAbsolutePath().normalize())

            observed.summary.shouldNotBeNull().headSha shouldBe family.baseSha
            observed.summary!!.branchState shouldBe BranchState.DETACHED
            observed.branchName shouldBe null
            // Published to the stored row, which is the environment of the same id.
            environments.findActiveById(family.root.id)!!.summary!!.headSha shouldBe family.baseSha
        }

        "the cleanup of a migrated family removes its worktree, its registration and its support files, and keeps its commit" {
            val family = legacyFamily()
            migration.migrate()
            val support = family.storage.workspaceSupportDirectory(family.root.namespaceId, family.root.id)
            Files.createDirectories(support).resolve("cache").writeText("setup cache")
            // Deleting every case that uses the environment is what asks for its cleanup, as before this step.
            cases.delete(family.child.id)
            cases.delete(family.root.id)
            val caseService = mockk<io.whozoss.agentos.caseFlow.CaseService> { every { hasRunningExecutions(any()) } returns false }
            val lifecycle =
                GitWorkspaceLifecycleService(
                    environments,
                    cases,
                    mockk { every { getObject() } returns caseService },
                    CaseWorkspaceResolver(cases, environments, family.storage),
                    family.storage,
                    runner,
                )

            val removed = lifecycle.cleanupDeleted(family.root.id)

            removed.status shouldBe CaseResourceStatus.REMOVED
            family.worktree.exists() shouldBe false
            family.registration.exists() shouldBe false
            support.exists() shouldBe false
            rawGit(family.common, "rev-parse", "refs/agentos/retained/${family.root.id}").trim() shouldBe family.baseSha
            environments.findByIds(listOf(family.root.id), withRemoved = true).single().status shouldBe CaseResourceStatus.REMOVED
        }

        "the cleanup keeps the worktree while a live case below the owner has no environment, and says why" {
            val family = legacyFamily()
            migration.migrate()
            // A case the migration missed: below the owner through a deleted parent, with no environmentId.
            val deletedMiddle = cases.save(Case(namespaceId = family.root.namespaceId, parentCaseId = family.root.id).let { it.copy(metadata = it.metadata.copy(removed = true)) })
            val missed = cases.save(Case(namespaceId = family.root.namespaceId, parentCaseId = deletedMiddle.id))
            cases.delete(family.child.id)
            cases.delete(family.root.id)
            val caseService = mockk<io.whozoss.agentos.caseFlow.CaseService> { every { hasRunningExecutions(any()) } returns false }
            val lifecycle =
                GitWorkspaceLifecycleService(
                    environments,
                    cases,
                    mockk { every { getObject() } returns caseService },
                    CaseWorkspaceResolver(cases, environments, family.storage),
                    family.storage,
                    runner,
                )
            val logger = org.slf4j.LoggerFactory.getLogger(GitWorkspaceLifecycleService::class.java) as ch.qos.logback.classic.Logger
            val logs = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().also { it.start() }
            logger.addAppender(logs)
            try {
                val retained = lifecycle.cleanupDeleted(family.root.id)
                // The sweep passes again at the next tick: the reason is recorded, and logged, once.
                lifecycle.cleanupDeleted(family.root.id)

                retained.status shouldBe CaseResourceStatus.READY
                retained.cleanupReason shouldBe GitWorkspaceLifecycleService.UNSTAMPED_DESCENDANTS
                logs.list.count { it.level == ch.qos.logback.classic.Level.WARN && it.formattedMessage.contains(missed.id.toString()) } shouldBe 1
            } finally {
                logger.detachAppender(logs)
                logs.stop()
            }
            family.worktree.resolve("README.md").readText() shouldBe "v1\n"

            // Once the migration links it, the case uses the environment: the cleanup still waits, now for the case itself.
            migration.migrate()
            cases.findByIds(listOf(missed.id)).single().environmentId shouldBe family.root.id
            lifecycle.cleanupDeleted(family.root.id).status shouldBe CaseResourceStatus.READY
            environments.findActiveById(family.root.id)!!.cleanupReason shouldBe null
            family.worktree.exists() shouldBe true

            cases.delete(missed.id)
            lifecycle.cleanupDeleted(family.root.id).status shouldBe CaseResourceStatus.REMOVED
            family.worktree.exists() shouldBe false
        }

        "a deleted case without environment never holds the cleanup" {
            val family = legacyFamily()
            migration.migrate()
            val deletedMissed = cases.save(Case(namespaceId = family.root.namespaceId, parentCaseId = family.root.id).let { it.copy(metadata = it.metadata.copy(removed = true)) })
            cases.delete(family.child.id)
            cases.delete(family.root.id)
            val caseService = mockk<io.whozoss.agentos.caseFlow.CaseService> { every { hasRunningExecutions(any()) } returns false }
            val lifecycle =
                GitWorkspaceLifecycleService(
                    environments,
                    cases,
                    mockk { every { getObject() } returns caseService },
                    CaseWorkspaceResolver(cases, environments, family.storage),
                    family.storage,
                    runner,
                )

            cases.findByIds(listOf(deletedMissed.id), withRemoved = true).single().environmentId shouldBe null
            lifecycle.cleanupDeleted(family.root.id).status shouldBe CaseResourceStatus.REMOVED
        }

        "the cleanup waits while a sub-case that uses the environment is alive, whatever became of the case it was created for" {
            val family = legacyFamily()
            migration.migrate()
            cases.delete(family.root.id)
            val caseService = mockk<io.whozoss.agentos.caseFlow.CaseService> { every { hasRunningExecutions(any()) } returns false }
            val lifecycle =
                GitWorkspaceLifecycleService(
                    environments,
                    cases,
                    mockk { every { getObject() } returns caseService },
                    CaseWorkspaceResolver(cases, environments, family.storage),
                    family.storage,
                    runner,
                )

            lifecycle.cleanupDeleted(family.root.id).status shouldBe CaseResourceStatus.READY
            family.worktree.resolve("README.md").readText() shouldBe "v1\n"

            cases.delete(family.child.id)
            lifecycle.cleanupDeleted(family.root.id).status shouldBe CaseResourceStatus.REMOVED
            family.worktree.exists() shouldBe false
        }
    }
}
