package io.whozoss.agentos.git

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exchange.ExchangeStorageConfigProperties
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.nio.file.Files
import java.util.UUID

/**
 * Where a case's Git worktree is: the work environment its `environmentId` names.
 *
 * It is the Git side only. Where a case's *files* are is each case's own exchange directory, whatever its
 * environment looks like; that is [io.whozoss.agentos.exchange.DefaultExchangeRootResolver] and is not asked
 * here, see [GitWorkspacesExchangeWiringSpec] for the Spring wiring.
 *
 * Nothing here walks the case hierarchy any more: a sub-case carries the `environmentId` it was given when it was
 * created, which is the environment of its parent at that moment.
 */
class CaseWorkspaceResolverSpec :
    StringSpec({

        val namespaceId = UUID.randomUUID()

        class Fixture(
            val resolver: CaseWorkspaceResolver,
            val storage: ExchangeStorageService,
            val environments: InMemoryWorkEnvironmentService,
        )

        fun fixture(vararg cases: Case): Fixture {
            val mount = Files.createTempDirectory("agentos-resolver-")
            val storage =
                ExchangeStorageService(ExchangeStorageConfigProperties(mountRoot = mount.toString()), listOf(GitMetadataEntries()))
            val byId = cases.associateBy { it.id }
            val repository =
                mockk<CaseRepository> {
                    every { findByIds(any(), any()) } answers
                        {
                            firstArg<Collection<UUID>>().mapNotNull { byId[it] }
                        }
                }
            val environments = InMemoryWorkEnvironmentService()
            return Fixture(CaseWorkspaceResolver(repository, environments, storage), storage, environments)
        }

        fun case(
            title: String,
            parent: Case? = null,
            environmentId: UUID? = null,
        ): Case =
            Case(
                metadata = EntityMetadata(),
                namespaceId = namespaceId,
                title = title,
                parentCaseId = parent?.id,
                environmentId = environmentId,
            )

        /** The environment allocated for [owner]: it takes the id of the case, as allocation does. */
        fun equip(
            fixture: Fixture,
            owner: Case,
            status: CaseResourceStatus = CaseResourceStatus.READY,
            worktreePath: String? = null,
        ): WorkEnvironment =
            fixture.environments.create(
                WorkEnvironment(
                    metadata = EntityMetadata(id = owner.id),
                    createdForCaseId = owner.id,
                    namespaceId = namespaceId,
                    integrationConfigId = UUID.randomUUID(),
                    status = status,
                    worktreePath = worktreePath,
                ),
            )

        "a case on the namespace root has no workspace" {
            val ordinary = case("Ordinary")
            val f = fixture(ordinary)

            f.resolver.resolve(ordinary).shouldBeNull()
            f.resolver.resolve(ordinary.id).shouldBeNull()
        }

        "a case whose environment is gone or removed has no workspace" {
            val gone = case("Gone", environmentId = UUID.randomUUID())
            val removed = case("Removed")
            val f = fixture(gone, removed)
            equip(f, removed)
            f.environments.delete(removed.id)

            f.resolver.resolve(gone).shouldBeNull()
            f.resolver.resolve(removed.copy(environmentId = removed.id)).shouldBeNull()
        }

        "a case whose environment belongs to another namespace has no workspace, and the damage is logged" {
            val owner = case("Owner")
            val foreign = Case(metadata = EntityMetadata(), namespaceId = UUID.randomUUID(), title = "Elsewhere", environmentId = owner.id)
            val f = fixture(owner, foreign)
            equip(f, owner)
            val logger = org.slf4j.LoggerFactory.getLogger(CaseWorkspaceResolver::class.java) as ch.qos.logback.classic.Logger
            val logs = ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>().also { it.start() }
            logger.addAppender(logs)
            try {
                f.resolver.resolve(foreign).shouldBeNull()
            } finally {
                logger.detachAppender(logs)
                logs.stop()
            }

            logs.list.count { it.level == ch.qos.logback.classic.Level.WARN && it.formattedMessage.contains(foreign.id.toString()) } shouldBe 1
            // The same environment still serves a case of its own namespace.
            f.resolver.resolve(owner.copy(environmentId = owner.id)).shouldNotBeNull()
        }

        "a case resolves the environment its environmentId names, owned by the case it was created for" {
            val owner = case("Corriger les exports")
            val user = case("Developpement", environmentId = owner.id)
            val f = fixture(owner, user)
            val environment = equip(f, owner)

            val workspace = f.resolver.resolve(user).shouldNotBeNull()

            workspace.environment shouldBe environment
            workspace.ownerCaseId shouldBe owner.id
        }

        "a sub-case resolves its own environmentId, not its parent's: nothing walks the hierarchy" {
            val parent = case("Parent")
            val withoutEnvironment = case("Child", parent = parent)
            val withEnvironment = case("Grandchild", parent = withoutEnvironment, environmentId = parent.id)
            val f = fixture(parent, withoutEnvironment, withEnvironment)
            equip(f, parent)

            // The parent's family is not its environment's users: only the cases that carry the id are.
            f.resolver.resolve(withoutEnvironment).shouldBeNull()
            f.resolver.resolve(withEnvironment).shouldNotBeNull().worktreePath shouldBe
                f.environments.findActiveById(parent.id)!!.let { f.resolver.of(it).worktreePath }
        }

        "a case and its sub-case that share an environment resolve the same worktree" {
            val root = case("Root")
            val child = case("Child", parent = root, environmentId = root.id)
            val f = fixture(root, child)
            equip(f, root.copy(environmentId = root.id))

            f.resolver.resolve(child)!!.worktreePath shouldBe f.resolver.resolve(root.copy(environmentId = root.id))!!.worktreePath
        }

        "a legacy environment's worktree is repo/ in the exchange of the case it was created for, whichever case asks" {
            val owner = case("Legacy root")
            val child = case("Legacy child", parent = owner, environmentId = owner.id)
            val f = fixture(owner, child)
            equip(f, owner, worktreePath = null)
            val expected =
                f.storage
                    .caseRoot(namespaceId, owner.id, owner.metadata.created)
                    .resolve("repo")
                    .toAbsolutePath()
                    .normalize()

            f.resolver.resolve(owner.copy(environmentId = owner.id))!!.worktreePath shouldBe expected
            f.resolver.resolve(child)!!.worktreePath shouldBe expected
            // The child's own exchange is another directory entirely.
            f.storage.caseRoot(namespaceId, child.id, child.metadata.created) shouldNotBe expected.parent
        }

        "a new environment's worktree is the path frozen on it, wherever the exchange is, with no case read" {
            val owner = case("New root")
            val child = case("New child", parent = owner, environmentId = owner.id)
            // The owner is not even in the store: only a legacy layout needs it.
            val f = fixture(child)
            val frozen = Files.createTempDirectory("agentos-worktrees-").resolve(owner.id.toString())
            equip(f, owner, worktreePath = frozen.toString())

            f.resolver.resolve(child)!!.worktreePath shouldBe frozen.toAbsolutePath().normalize()
        }

        "two environments never share a worktree" {
            val first = case("Premiere racine")
            val second = case("Seconde racine")
            val f = fixture(first, second)
            equip(f, first)
            equip(f, second)

            f.resolver.resolve(first.copy(environmentId = first.id))!!.worktreePath shouldNotBe
                f.resolver.resolve(second.copy(environmentId = second.id))!!.worktreePath
        }

        "a soft-deleted owner still anchors the legacy layout of its environment" {
            val owner = case("Removed root")
            val child = case("Still alive", parent = owner, environmentId = owner.id)
            val removedOwner = owner.copy(metadata = owner.metadata.copy(removed = true))
            val f = fixture(removedOwner, child)
            equip(f, owner)

            // Deleting a case does not delete the cases that use its environment, so they keep resolving to the same
            // workspace rather than losing it while its worktree is still there.
            f.resolver.resolve(child)!!.worktreePath shouldBe
                f.storage
                    .caseRoot(namespaceId, owner.id, owner.metadata.created)
                    .resolve("repo")
                    .toAbsolutePath()
                    .normalize()
        }

        "a workspace that is not ready refuses to hand out its path, and says why" {
            val root = case("Preparing")
            val child = case("Child", parent = root, environmentId = root.id)
            val f = fixture(root, child)
            equip(f, root, status = CaseResourceStatus.PREPARING)

            val workspace = f.resolver.resolve(child)!!

            workspace.isUsable shouldBe false
            workspace.isPending shouldBe true
            workspace.unavailableReason() shouldBe "The workspace for this case is still being prepared. It will be ready in a moment."
            shouldThrow<ConflictException> { workspace.requireUsable() }
        }

        "a failed workspace reports its failure reason, a removed one that it is gone" {
            val root = case("Failed", environmentId = null).let { it.copy(environmentId = it.id) }
            val f = fixture(root)
            val environment = equip(f, root, status = CaseResourceStatus.FAILED)
            f.environments.update(environment.copy(failureReason = "clone refused"))

            f.resolver.resolve(root)!!.unavailableReason() shouldBe "The workspace for this case could not be prepared: clone refused"

            f.environments.update(f.environments.findActiveById(root.id)!!.copy(status = CaseResourceStatus.REMOVED))
            val removed = f.resolver.resolve(root)!!
            removed.isPending shouldBe false
            removed.unavailableReason() shouldBe "The workspace for this case has been removed."
            shouldThrow<ConflictException> { removed.requireUsable() }
        }

        "every state but READY refuses to hand out the worktree, with no directory fallback" {
            val root = case("Root").let { it.copy(environmentId = it.id) }
            val f = fixture(root)
            var environment = equip(f, root)

            CaseResourceStatus.entries.filter { !it.isUsable }.forEach { status ->
                environment = f.environments.update(environment.copy(status = status))
                shouldThrow<ConflictException> { f.resolver.resolve(root)!!.requireUsable() }
            }
        }

        "a ready workspace hands out its worktree" {
            val root = case("Ready").let { it.copy(environmentId = it.id) }
            val f = fixture(root)
            equip(f, root)

            val workspace = f.resolver.resolve(root)!!

            workspace.requireUsable() shouldBe workspace.worktreePath
            workspace.unavailableReason().shouldBeNull()
        }

        "the workspace of an environment already in hand reads the owner case only for the legacy layout" {
            val root = case("Root").let { it.copy(environmentId = it.id) }
            val f = fixture(root)
            val environment = equip(f, root)

            f.resolver.of(environment) shouldBe f.resolver.resolve(root)
        }

        "the workspace of a legacy environment whose owner case is gone is a 404" {
            val owner = case("Gone")
            val f = fixture()
            val environment = equip(f, owner)

            shouldThrow<ResourceNotFoundException> { f.resolver.of(environment) }
        }
    })
