package io.whozoss.agentos.git

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.data.forAll
import io.kotest.data.headers
import io.kotest.data.row
import io.kotest.data.table
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.git.core.GitRemoteUrlValidator
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.ObjectProvider

/**
 * When a case creation results in a work environment being requested.
 *
 * The rules are all about *not* acting: a sub-case never allocates, an unassociated namespace
 * never allocates, an association with automation off never allocates, a creator who declines
 * never gets one, and a broken association or a required worktree that cannot be created is
 * refused instead of silently creating a case without its environment.
 *
 * What it does when it acts: the environment takes the id of the case it is created for (which is what keeps the
 * path, the Git registration and the refs of the worktree named after that case), and its id is what the case
 * service stores as the case's `environmentId`.
 */
class GitCaseWorkspaceProvisioningSpec :
    StringSpec({

        val namespaceId = UUID.randomUUID()

        fun settings(
            autoWorktree: Boolean,
            gitRootPath: String? = "/srv/work/clone",
            worktreesPath: String? = null,
        ): GitRepositorySettings =
            GitRepositorySettings(
                configId = UUID.randomUUID(),
                namespaceId = namespaceId,
                repositoryUrl = "https://forge.example/org/project.git",
                mainBranch = "main",
                serviceAuthSettingId = UUID.randomUUID(),
                autoWorktreeForRootCases = autoWorktree,
                setupCommand = null,
                gitRootPath = gitRootPath,
                worktreesPath = worktreesPath,
            )

        /** The namespace as it is when the case is created: its config path may differ from what the settings were saved against. */
        fun namespaces(configPath: String? = null): NamespaceService =
            mockk { every { findById(namespaceId) } returns Namespace(metadata = EntityMetadata(id = namespaceId), name = "Test", configPath = configPath) }

        fun availability(available: Boolean = true): GitAvailability = mockk { every { isAvailable() } returns available }

        fun automationOf(automation: Boolean, withGitRoot: Boolean = true): WorktreeAutomation =
            when {
                !automation -> WorktreeAutomation.DISABLED
                !withGitRoot -> WorktreeAutomation.MISSING_GIT_ROOT
                else -> WorktreeAutomation.ENABLED
            }

        fun hook(
            environments: WorkEnvironmentService,
            available: Boolean = true,
            automation: Boolean = true,
            withGitRoot: Boolean = true,
            worker: ObjectProvider<CaseWorkspaceWorker> = workerOn(),
            configPath: String? = null,
            resolve: () -> GitRepositorySettings?,
        ): GitCaseWorkspaceProvisioning {
            val association = mockk<GitRepositoryAssociationService> {
                every { worktreeAutomation(namespaceId) } returns automationOf(automation, withGitRoot)
                every { findAutomaticSettings(any()) } answers { resolve()?.takeIf { automation && withGitRoot } }
            }
            return GitCaseWorkspaceProvisioning(
                association,
                environments,
                availability(available),
                worker,
                namespaces(configPath),
            )
        }

        /**
         * Creation as the case service runs it: allocation happens inside [GitCaseWorkspaceProvisioning.aroundCreation],
         * before the case is written, and answers the id the case will carry as its `environmentId`.
         */
        fun GitCaseWorkspaceProvisioning.create(case: Case, worktree: Boolean? = null): UUID? =
            aroundCreation(case, worktree) { allocateEnvironment(case, worktree) }

        fun rootCase(title: String = "Corriger les exports"): Case =
            Case(metadata = EntityMetadata(), namespaceId = namespaceId, title = title)

        fun subCase(parent: Case): Case =
            Case(metadata = EntityMetadata(), namespaceId = namespaceId, title = "Developpement", parentCaseId = parent.id)

        "a case is never equipped without the plugin, as a sub-case, or without automation on its namespace" {
            table(
                headers("situation", "available", "automation", "associated", "inSubCase"),
                row("GIT plugin not loaded", false, true, true, false),
                row("sub-case sharing its parent's environment", true, true, true, true),
                row("namespace without an association", true, false, false, false),
                row("association with automation off", true, false, true, false),
            ).forAll { _, available, automation, associated, inSubCase ->
                val environments = InMemoryWorkEnvironmentService()
                val case = if (inSubCase) subCase(rootCase()) else rootCase()

                val allocated = hook(environments, available = available, automation = automation) {
                    settings(autoWorktree = automation).takeIf { associated }
                }.create(case)

                allocated.shouldBeNull()
                environments.findActiveById(case.id).shouldBeNull()
            }
        }

        "a root case in a namespace with automation on but no Git root path is never equipped, and the omission is logged" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()
            val logger = LoggerFactory.getLogger(GitCaseWorkspaceProvisioning::class.java) as Logger
            val logs = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(logs)
            try {
                hook(environments, withGitRoot = false) { settings(autoWorktree = true) }.create(case)
            } finally {
                logger.detachAppender(logs)
                logs.stop()
            }

            environments.findActiveById(case.id).shouldBeNull()
            val warnings = logs.list.filter { it.level == Level.WARN && it.formattedMessage.contains("gitRootPath") }
            warnings.size shouldBe 1
            warnings.single().formattedMessage.contains(namespaceId.toString()) shouldBe true
        }

        "a worktree required in a namespace without a Git root path is refused before the case is written" {
            var written = false

            shouldThrow<ConflictException> {
                hook(InMemoryWorkEnvironmentService(), withGitRoot = false) { settings(autoWorktree = true) }
                    .aroundCreation(rootCase(), worktree = true) { written = true }
            }.message shouldBe "Cannot create a worktree for this case: the namespace has no Git root path"

            written shouldBe false
        }

        "a case whose creator declines a worktree in a namespace without a Git root path is not even warned about" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()
            val logger = LoggerFactory.getLogger(GitCaseWorkspaceProvisioning::class.java) as Logger
            val logs = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(logs)
            try {
                hook(environments, withGitRoot = false) { settings(autoWorktree = true) }.create(case, worktree = false)
            } finally {
                logger.detachAppender(logs)
                logs.stop()
            }

            environments.findActiveById(case.id).shouldBeNull()
            logs.list.count { it.level == Level.WARN } shouldBe 0
        }

        "a root case in a namespace with automation on gets an environment that takes its id, and the allocation answers it" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase(title = "Corriger les exports")

            val configured = settings(autoWorktree = true)
            val allocated = hook(environments) { configured }.create(case)

            allocated shouldBe case.id
            val environment = environments.findActiveById(case.id)
            environment.shouldNotBeNull()
            environment.id shouldBe case.id
            environment.createdForCaseId shouldBe case.id
            environment.method shouldBe BuildMethod.WORKTREE
            environment.name shouldBe "Corriger les exports"
            environment.status shouldBe CaseResourceStatus.REQUESTED
            environment.settings shouldBe configured
        }

        "a violation of the unique id of the environments is the conflict of a taken id, however it surfaces" {
            listOf<Throwable>(
                org.springframework.dao.DataIntegrityViolationException("work_environment_id_unique"),
                org.springframework.dao.OptimisticLockingFailureException("stale"),
            ).forEach { failure ->
                val case = rootCase()
                val racing = mockk<WorkEnvironmentService> {
                    every { findByIds(any(), any()) } returns emptyList()
                    every { create(any()) } throws failure
                }

                shouldThrow<ConflictException> { hook(racing) { settings(autoWorktree = true) }.create(case) }
                    .message shouldBe "Duplicate entity id: ${case.id}"
            }
        }

        "an environment already holding the id of the case is a conflict, answered before anything is written" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()
            environments.create(
                WorkEnvironment(
                    metadata = EntityMetadata(id = case.id), createdForCaseId = UUID.randomUUID(), namespaceId = namespaceId,
                    integrationConfigId = UUID.randomUUID(), status = CaseResourceStatus.REMOVED,
                ),
            )

            shouldThrow<ConflictException> { hook(environments) { settings(autoWorktree = true) }.create(case) }
                .message shouldBe "Duplicate entity id: ${case.id}"
        }

        "nothing is read from the environments when no environment is going to be allocated" {
            // A strict mock: any call fails the test.
            val untouched = mockk<WorkEnvironmentService>()
            table(
                headers("situation", "automation", "worktree", "subCase"),
                row("automation off", false, null, false),
                row("creator declines", true, false, false),
                row("sub-case", true, null, true),
            ).forAll { _, automation, worktree, subCase ->
                val case = if (subCase) subCase(rootCase()) else rootCase()

                hook(untouched, automation = automation) { settings(autoWorktree = automation) }.create(case, worktree).shouldBeNull()
            }
        }

        "the name of an environment is the title of its case cut to 120 characters, or the start of its id when there is none" {
            val long = rootCase(title = "x".repeat(300))
            val blank = rootCase(title = "   ")
            val environments = InMemoryWorkEnvironmentService()
            val provisioning = hook(environments) { settings(autoWorktree = true) }

            provisioning.create(long)
            provisioning.create(blank)

            environments.findActiveById(long.id)!!.name shouldBe "x".repeat(120)
            environments.findActiveById(blank.id)!!.name shouldBe "Environment ${blank.id.toString().take(8)}"
        }

        "allocation freezes the worktree at <worktrees root>/<environment id>, with the config path as the empty string when it is the Git root" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()

            hook(environments, configPath = "/srv/work/clone") { settings(autoWorktree = true) }.create(case)

            val environment = environments.findActiveById(case.id).shouldNotBeNull()
            environment.worktreePath shouldBe "/srv/work/clone-worktrees/${case.id}"
            environment.configPathInRepository shouldBe ""
        }

        "allocation freezes the config path relative to the Git root when the namespace config is deeper" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()

            hook(environments, configPath = "/srv/work/clone/.agentos") {
                settings(autoWorktree = true, gitRootPath = "{{NAMESPACE_CONFIG_PATH}}/..", worktreesPath = "/srv/trees")
            }.create(case)

            val environment = environments.findActiveById(case.id).shouldNotBeNull()
            environment.worktreePath shouldBe "/srv/trees/${case.id}"
            environment.configPathInRepository shouldBe ".agentos"
        }

        "a namespace without a config path freezes no config path in the repository" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()

            hook(environments, configPath = null) { settings(autoWorktree = true) }.create(case)

            environments.findActiveById(case.id).shouldNotBeNull().configPathInRepository.shouldBeNull()
        }

        "two environments of one namespace get distinct worktrees under the same worktrees root" {
            val environments = InMemoryWorkEnvironmentService()
            val first = rootCase()
            val second = rootCase()
            val provisioning = hook(environments) { settings(autoWorktree = true) }

            provisioning.create(first)
            provisioning.create(second)

            val a = Path.of(environments.findActiveById(first.id).shouldNotBeNull().worktreePath!!)
            val b = Path.of(environments.findActiveById(second.id).shouldNotBeNull().worktreePath!!)
            a.parent shouldBe b.parent
            (a == b) shouldBe false
        }

        "a namespace config path that no longer fits the Git root refuses the creation as a conflict, before any environment" {
            listOf(null, true).forEach { worktree ->
                val environments = InMemoryWorkEnvironmentService()
                val case = rootCase()

                val error =
                    shouldThrow<ConflictException> {
                        hook(environments, configPath = "/srv/elsewhere/.agentos") { settings(autoWorktree = true) }.create(case, worktree)
                    }

                error.message!!.startsWith("The namespace Git settings are invalid (") shouldBe true
                error.message!!.endsWith("a namespace admin must fix them before new conversations can start") shouldBe true
                environments.findActiveById(case.id).shouldBeNull()
            }
        }

        "a token left in the Git root path after the namespace lost its config path is the same conflict" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()

            shouldThrow<ConflictException> {
                hook(environments, configPath = null) { settings(autoWorktree = true, gitRootPath = "{{NAMESPACE_CONFIG_PATH}}/..") }.create(case)
            }.message!! shouldBe
                "The namespace Git settings are invalid ('gitRootPath' uses {{NAMESPACE_CONFIG_PATH}} but the namespace has no config path): " +
                "a namespace admin must fix them before new conversations can start"
            environments.findActiveById(case.id).shouldBeNull()
        }

        "root case creations wait for each other only when they get a worktree" {
            table(
                headers("automation", "worktree", "secondWaits"),
                row(true, null, true),
                row(false, null, false),
                row(true, false, false),
                row(true, true, true),
            ).forAll { automation, worktree, secondWaits ->
                val provisioning = hook(InMemoryWorkEnvironmentService(), automation = automation) { null }
                val firstInside = CountDownLatch(1)
                val releaseFirst = CountDownLatch(1)
                val secondInside = CountDownLatch(1)
                val executor = Executors.newFixedThreadPool(2)
                try {
                    executor.submit {
                        provisioning.aroundCreation(rootCase(), worktree) {
                            firstInside.countDown()
                            check(releaseFirst.await(5, TimeUnit.SECONDS))
                        }
                    }
                    firstInside.await(5, TimeUnit.SECONDS) shouldBe true
                    executor.submit { provisioning.aroundCreation(rootCase(), worktree) { secondInside.countDown() } }
                    secondInside.await(200, TimeUnit.MILLISECONDS) shouldBe !secondWaits
                    releaseFirst.countDown()
                    secondInside.await(5, TimeUnit.SECONDS) shouldBe true
                } finally {
                    releaseFirst.countDown()
                    executor.shutdownNow()
                }
            }
        }

        "a root case whose creator declines a worktree is never equipped, even with automation on" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()

            val allocated = hook(environments) { settings(autoWorktree = true) }.create(case, worktree = false)

            allocated.shouldBeNull()
            environments.findActiveById(case.id).shouldBeNull()
        }

        "a root case whose creator requires a worktree is equipped by its namespace's automation" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()

            val configured = settings(autoWorktree = true)
            hook(environments) { configured }.create(case, worktree = true)

            environments.findActiveById(case.id)?.settings shouldBe configured
        }

        "a required worktree that cannot be created is refused before the case is written" {
            val workerOff = mockk<ObjectProvider<CaseWorkspaceWorker>> { every { getIfAvailable() } returns null }
            table(
                headers("situation", "available", "worker", "automation", "reason"),
                row("GIT plugin not loaded", false, workerOn(), true, "Git is not available on this instance"),
                row("Git worker disabled", true, workerOff, true, "the Git worker is disabled on this instance"),
                row("namespace without automation", true, workerOn(), false, "its namespace does not create worktrees"),
            ).forAll { _, available, worker, automation, reason ->
                var written = false

                shouldThrow<ConflictException> {
                    val environments = InMemoryWorkEnvironmentService()
                    hook(environments, available = available, automation = automation, worker = worker) {
                        settings(autoWorktree = automation)
                    }.aroundCreation(rootCase(), worktree = true) { written = true }
                }.message shouldBe "Cannot create a worktree for this case: $reason"

                written shouldBe false
            }
        }

        "a required worktree is refused when a settings save it waited for turned automation off" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()
            val association = mockk<GitRepositoryAssociationService> {
                every { worktreeAutomation(namespaceId) } returns WorktreeAutomation.ENABLED
                every { findAutomaticSettings(namespaceId) } returns null
            }

            shouldThrow<ConflictException> {
                GitCaseWorkspaceProvisioning(association, environments, availability(), workerOn(), namespaces())
                    .create(case, worktree = true)
            }.message shouldBe "Cannot create a worktree for this case: its namespace does not create worktrees"

            environments.findActiveById(case.id).shouldBeNull()
        }

        "a required worktree is never skipped silently when the creation bypassed aroundCreation" {
            val environments = InMemoryWorkEnvironmentService()
            val provisioning = hook(environments) { settings(autoWorktree = true) }

            shouldThrow<IllegalStateException> { provisioning.allocateEnvironment(rootCase(), worktree = true) }
            provisioning.allocateEnvironment(rootCase(), worktree = null).shouldBeNull()
        }

        "a broken association is rejected as a conflict for the admin to fix, before creating a case without its environment" {
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()

            listOf(null, true).forEach { worktree ->
                shouldThrow<ConflictException> {
                    hook(environments) { throw BadRequestException("serviceAuthSettingId must be a UUID") }
                        .create(case, worktree)
                }.message shouldBe "The namespace Git settings are invalid (serviceAuthSettingId must be a UUID): " +
                    "a namespace admin must fix them before new conversations can start"

                environments.findActiveById(case.id).shouldBeNull()
            }
        }

        "disabled automation never parses broken Git fields or resolves a remote host" {
            val config = IntegrationConfig(
                namespaceId = namespaceId, name = "git", integrationType = GitRepositoryIntegration.TYPE,
                parameters = jacksonObjectMapper().readTree(
                    """{"autoWorktreeForRootCases":false,"repositoryUrl":"https://127.0.0.1/repo","serviceAuthSettingId":"invalid"}"""),
            )
            val configs = mockk<IntegrationConfigService> {
                every { findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE) } returns config
            }
            val validator = mockk<GitRemoteUrlValidator>()
            val association = GitRepositoryAssociationService(configs, GitRepositorySettingsFactory(validator))
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()
            GitCaseWorkspaceProvisioning(association, environments, availability(), workerOn(), namespaces())
                .create(case)
            environments.findActiveById(case.id).shouldBeNull()
            association.worktreeAutomation(namespaceId) shouldBe WorktreeAutomation.DISABLED
            verify(exactly = 0) { validator.validate(any()) }
        }

        "enabled automation records preparation without doing a DNS check in case creation" {
            val mapper = jacksonObjectMapper()
            val config = IntegrationConfig(
                namespaceId = namespaceId, name = "git", integrationType = GitRepositoryIntegration.TYPE,
                parameters = mapper.valueToTree(mapOf(
                    GitRepositoryIntegration.PARAM_AUTO_WORKTREE to true,
                    GitRepositoryIntegration.PARAM_GIT_ROOT_PATH to "/srv/clone",
                    GitRepositoryIntegration.PARAM_REPOSITORY_URL to "https://127.0.0.1/repo",
                    GitRepositoryIntegration.PARAM_SERVICE_AUTH_SETTING_ID to UUID.randomUUID().toString(),
                )),
            )
            val configs = mockk<IntegrationConfigService> {
                every { findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE) } returns config
            }
            val validator = mockk<GitRemoteUrlValidator>()
            val association = GitRepositoryAssociationService(configs, GitRepositorySettingsFactory(validator))
            val environments = InMemoryWorkEnvironmentService()
            val case = rootCase()
            GitCaseWorkspaceProvisioning(association, environments, availability(), workerOn(), namespaces()).create(case)
            environments.findActiveById(case.id)?.status shouldBe CaseResourceStatus.REQUESTED
            association.worktreeAutomation(namespaceId) shouldBe WorktreeAutomation.ENABLED
            verify(exactly = 0) { validator.validate(any()) }
        }

        "no environment is allocated while the Git worker is disabled, and only a namespace with automation on is warned about" {
            table(
                headers("automation", "warnings"),
                row(true, 1),
                row(false, 0),
            ).forAll { automation, warnings ->
                val environments = InMemoryWorkEnvironmentService()
                val case = rootCase()
                val association = mockk<GitRepositoryAssociationService> {
                    every { worktreeAutomation(namespaceId) } returns automationOf(automation)
                    every { findAutomaticSettings(any()) } returns settings(autoWorktree = automation)
                }
                val workerOff = mockk<ObjectProvider<CaseWorkspaceWorker>> { every { getIfAvailable() } returns null }
                val logger = LoggerFactory.getLogger(GitCaseWorkspaceProvisioning::class.java) as Logger
                val logs = ListAppender<ILoggingEvent>().also { it.start() }
                logger.addAppender(logs)
                try {
                    GitCaseWorkspaceProvisioning(association, environments, availability(), workerOff, namespaces())
                        .create(case)
                } finally {
                    logger.detachAppender(logs)
                    logs.stop()
                }

                environments.findActiveById(case.id).shouldBeNull()
                logs.list.count { it.level == Level.WARN && it.formattedMessage.contains("Git worker is disabled") } shouldBe warnings
            }
        }
})

/** The Git worker is enabled, so an environment can be allocated. */
internal fun workerOn(): ObjectProvider<CaseWorkspaceWorker> =
    mockk { every { getIfAvailable() } returns mockk() }
