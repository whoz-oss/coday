package io.whozoss.agentos.git

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.data.forAll
import io.kotest.data.headers
import io.kotest.data.row
import io.kotest.data.table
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
import java.nio.file.Path
import java.util.UUID

/**
 * Where a case family's Git worktree is, from any case of the family.
 *
 * It is the Git side only. Where a case's *files* are is each case's own exchange directory, whatever the
 * family looks like; that is [io.whozoss.agentos.exchange.DefaultExchangeRootResolver] and is not asked
 * here, see [GitWorkspacesExchangeWiringSpec] for the Spring wiring.
 */
class CaseWorkspaceResolverSpec :
    StringSpec({

        val namespaceId = UUID.randomUUID()

        class Fixture(
            val resolver: CaseWorkspaceResolver,
            val storage: ExchangeStorageService,
            val bindings: InMemoryCaseResourceBindingService,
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
            val bindings = InMemoryCaseResourceBindingService()
            return Fixture(CaseWorkspaceResolver(repository, bindings, storage), storage, bindings)
        }

        fun case(
            title: String,
            parent: Case? = null,
        ): Case =
            Case(
                metadata = EntityMetadata(),
                namespaceId = namespaceId,
                title = title,
                parentCaseId = parent?.id,
            )

        fun equip(
            fixture: Fixture,
            rootCase: Case,
            status: CaseResourceStatus = CaseResourceStatus.READY,
            worktreePath: String? = null,
        ): CaseResourceBinding =
            fixture.bindings.create(
                CaseResourceBinding(
                    rootCaseId = rootCase.id,
                    namespaceId = namespaceId,
                    integrationConfigId = UUID.randomUUID(),
                    status = status,
                    worktreePath = worktreePath,
                ),
            )

        "an ordinary case has no workspace" {
            val ordinary = case("Ordinary")
            val f = fixture(ordinary)

            f.resolver.resolve(ordinary).shouldBeNull()
            f.resolver.resolve(ordinary.id).shouldBeNull()
        }

        "the walk to the root follows 32 ancestors and refuses a deeper chain" {
            val chain = (1..33).runningFold(case("Root")) { parent, level -> case("Level $level", parent = parent) }
            val f = fixture(*chain.toTypedArray())

            f.resolver.resolveRootCase(chain[32]) shouldBe chain[0]
            shouldThrow<ConflictException> { f.resolver.resolveRootCase(chain[33]) }.message shouldBe
                "Invalid case ancestry: cycle or excessive depth"
        }

        "the walk to the root refuses a cycle" {
            val firstId = UUID.randomUUID()
            val secondId = UUID.randomUUID()
            val first = Case(metadata = EntityMetadata(id = firstId), namespaceId = namespaceId, title = "First", parentCaseId = secondId)
            val second = Case(metadata = EntityMetadata(id = secondId), namespaceId = namespaceId, title = "Second", parentCaseId = firstId)
            val f = fixture(first, second)

            shouldThrow<ConflictException> { f.resolver.resolveRootCase(first) }.message shouldBe
                "Invalid case ancestry: cycle or excessive depth"
        }

        "the walk to the root refuses a missing parent" {
            val missingParentId = UUID.randomUUID()
            val orphan = Case(metadata = EntityMetadata(), namespaceId = namespaceId, title = "Orphan", parentCaseId = missingParentId)
            val f = fixture(orphan)

            shouldThrow<ConflictException> { f.resolver.resolveRootCase(orphan) }.message shouldBe
                "The parent case $missingParentId is unavailable"
        }

        "the walk to the root refuses an ancestor from another namespace" {
            val foreignParent = Case(metadata = EntityMetadata(), namespaceId = UUID.randomUUID(), title = "Foreign")
            val child = case("Child", parent = foreignParent)
            val f = fixture(foreignParent, child)

            shouldThrow<ConflictException> { f.resolver.resolveRootCase(child) }.message shouldBe
                "Invalid case ancestry: it crosses namespaces"
        }

        "the family of a root counts every lineage that reaches it, or that cannot be followed to another top-level case" {
            val root = case("Root")
            val child = case("Child", parent = root)
            val removedChild = case("Removed child", parent = root).let { it.copy(metadata = it.metadata.copy(removed = true)) }
            val grandchild = case("Grandchild", parent = removedChild)
            val otherRoot = case("Other root")
            val otherChild = case("Other child", parent = otherRoot)
            val orphan = Case(metadata = EntityMetadata(), namespaceId = namespaceId, title = "Orphan", parentCaseId = UUID.randomUUID())
            // Thirty-two hops from another top-level case: still followed to its end.
            val chain = (1..32).runningFold(otherRoot) { parent, level -> case("Level $level", parent = parent) }
            val exactlyBounded = chain.last()
            val tooDeep = case("Too deep", parent = exactlyBounded)
            val foreign = Case(metadata = EntityMetadata(), namespaceId = UUID.randomUUID(), title = "Foreign", parentCaseId = root.id)
            val f = fixture(root, child, removedChild, grandchild, otherChild, orphan, tooDeep, foreign, *chain.toTypedArray())

            table(
                headers("candidate", "member"),
                row(root, true),
                row(child, true),
                row(grandchild, true),
                row(otherRoot, false),
                row(otherChild, false),
                row(orphan, true),
                row(exactlyBounded, false),
                row(tooDeep, true),
                row(foreign, false),
            ).forAll { candidate, member ->
                f.resolver.familyAmong(root, listOf(candidate)).isNotEmpty() shouldBe member
            }
        }

        "an ordinary sub-case has no workspace, and the family of an ordinary root has none" {
            val parent = case("Parent")
            val child = case("Child", parent = parent)
            val f = fixture(parent, child)

            f.resolver.resolve(child).shouldBeNull()
        }

        "a sub-case of an equipped family resolves the workspace of its root, owned by the root" {
            val root = case("Corriger les exports")
            val child = case("Developpement", parent = root)
            val f = fixture(root, child)
            val binding = equip(f, root)

            val fromChild = f.resolver.resolve(child).shouldNotBeNull()

            fromChild.binding shouldBe binding
            fromChild.ownerCaseId shouldBe root.id
            fromChild.worktreePath shouldBe f.resolver.resolve(root)!!.worktreePath
        }

        "a grandchild resolves the same workspace as the root" {
            val root = case("Corriger les exports")
            val child = case("Developpement", parent = root)
            val grandchild = case("Revue", parent = child)
            val f = fixture(root, child, grandchild)
            equip(f, root)

            f.resolver.resolve(grandchild)!!.worktreePath shouldBe f.resolver.resolve(root)!!.worktreePath
            f.resolver.resolve(grandchild)!!.ownerCaseId shouldBe root.id
        }

        "a legacy family's worktree is repo/ in the exchange of its ROOT case, whichever case asks" {
            val root = case("Legacy root")
            val child = case("Legacy child", parent = root)
            val f = fixture(root, child)
            equip(f, root, worktreePath = null)
            val expected =
                f.storage
                    .caseRoot(namespaceId, root.id, root.metadata.created)
                    .resolve("repo")
                    .toAbsolutePath()
                    .normalize()

            f.resolver.resolve(root)!!.worktreePath shouldBe expected
            f.resolver.resolve(child)!!.worktreePath shouldBe expected
            // The child's own exchange is another directory entirely.
            f.storage.caseRoot(namespaceId, child.id, child.metadata.created) shouldNotBe expected.parent
        }

        "a new family's worktree is the path frozen on its binding, wherever the exchange is" {
            val root = case("New root")
            val child = case("New child", parent = root)
            val f = fixture(root, child)
            val frozen = Files.createTempDirectory("agentos-worktrees-").resolve(root.id.toString())
            equip(f, root, worktreePath = frozen.toString())

            f.resolver.resolve(root)!!.worktreePath shouldBe frozen.toAbsolutePath().normalize()
            f.resolver.resolve(child)!!.worktreePath shouldBe frozen.toAbsolutePath().normalize()
        }

        "two equipped families never share a worktree" {
            val first = case("Premiere racine")
            val second = case("Seconde racine")
            val f = fixture(first, second)
            equip(f, first)
            equip(f, second)

            f.resolver.resolve(first)!!.worktreePath shouldNotBe f.resolver.resolve(second)!!.worktreePath
        }

        "a soft-deleted root still anchors its family" {
            val root = case("Removed root")
            val child = case("Still alive", parent = root)
            val removedRoot = root.copy(metadata = root.metadata.copy(removed = true))
            val f = fixture(removedRoot, child)
            equip(f, root)

            // Deleting a parent does not delete its children, so the family keeps resolving to the same
            // workspace rather than every descendant losing it while its worktree is still there.
            f.resolver.resolve(child)!!.worktreePath shouldBe
                f.storage
                    .caseRoot(namespaceId, root.id, root.metadata.created)
                    .resolve("repo")
                    .toAbsolutePath()
                    .normalize()
        }

        "a workspace that is not ready refuses to hand out its path, and says why" {
            val root = case("Preparing")
            val child = case("Child", parent = root)
            val f = fixture(root, child)
            equip(f, root, status = CaseResourceStatus.PREPARING)

            val workspace = f.resolver.resolve(child)!!

            workspace.isUsable shouldBe false
            workspace.isPending shouldBe true
            workspace.unavailableReason() shouldBe "The workspace for this case is still being prepared. It will be ready in a moment."
            shouldThrow<ConflictException> { workspace.requireUsable() }
        }

        "a failed workspace reports its failure reason, a removed one that it is gone" {
            val root = case("Failed")
            val f = fixture(root)
            val binding = equip(f, root, status = CaseResourceStatus.FAILED)
            f.bindings.update(binding.copy(failureReason = "clone refused"))

            f.resolver.resolve(root)!!.unavailableReason() shouldBe "The workspace for this case could not be prepared: clone refused"

            f.bindings.update(f.bindings.findByRootCaseId(root.id)!!.copy(status = CaseResourceStatus.REMOVED))
            val removed = f.resolver.resolve(root)!!
            removed.isPending shouldBe false
            removed.unavailableReason() shouldBe "The workspace for this case has been removed."
            shouldThrow<ConflictException> { removed.requireUsable() }
        }

        "every state but READY refuses to hand out the worktree, with no directory fallback" {
            val root = case("Root")
            val f = fixture(root)
            var binding = equip(f, root)

            CaseResourceStatus.entries.filter { !it.isUsable }.forEach { status ->
                binding = f.bindings.update(binding.copy(status = status))
                shouldThrow<ConflictException> { f.resolver.resolve(root)!!.requireUsable() }
            }
        }

        "a ready workspace hands out its worktree" {
            val root = case("Ready")
            val f = fixture(root)
            equip(f, root)

            val workspace = f.resolver.resolve(root)!!

            workspace.requireUsable() shouldBe workspace.worktreePath
            workspace.unavailableReason().shouldBeNull()
        }

        "the workspace of a binding already in hand needs no ancestry walk, only its root case" {
            val root = case("Root")
            val f = fixture(root)
            val binding = equip(f, root)

            f.resolver.of(binding) shouldBe f.resolver.resolve(root)
        }

        "the workspace of a binding whose root case is gone is a 404" {
            val root = case("Gone")
            val f = fixture()
            val binding = equip(f, root)

            shouldThrow<ResourceNotFoundException> { f.resolver.of(binding) }
        }
    })
