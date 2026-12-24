package io.whozoss.agentos.project

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exchange.ExchangeFolderSummary
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.io.IOException
import java.util.UUID

/**
 * What deleting a project does, in which order, what refuses it before anything is written, and that a delete that failed
 * half-way is finished by a second call.
 */
class ProjectDeletionServiceUnitSpec :
    StringSpec({
        val namespace = Namespace(metadata = EntityMetadata(id = UUID.randomUUID()), name = "Acme")

        fun user(name: String) = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = name, email = name)

        val admin = user("admin@example.com")
        val guest = user("guest@example.com")
        val caller = user("caller@example.com")

        class Fixture {
            /** What happened, in order: the mutations only. */
            val calls = mutableListOf<String>()

            val namespaces =
                mockk<NamespaceService> {
                    every { findById(any(), any()) } answers { namespace.takeIf { it.id == firstArg<UUID>() } }
                }
            val projects = ProjectServiceImpl(InMemoryProjectRepository(), namespaces)
            val project = projects.create(Project(namespaceId = namespace.id, name = "Alpha"))

            /** The non-removed cases of the project, and the ids a live runtime is executing. */
            val cases = mutableListOf<Case>()
            val executing = mutableSetOf<UUID>()

            val caseService =
                mockk<CaseService> {
                    every { findByProject(any()) } answers { cases.filter { it.projectId == firstArg<UUID>() } }
                    every { hasRunningExecutions(any()) } answers { firstArg<Collection<UUID>>().any { it in executing } }
                    every { delete(any()) } answers {
                        val id = firstArg<UUID>()
                        calls += "case:$id"
                        cases.removeAll { it.id == id || it.parentCaseId == id }
                    }
                }

            /** Who holds a role on the project. */
            val holders = mutableMapOf(admin to PermissionRelation.ADMIN, guest to PermissionRelation.MEMBER)
            var failRevoke = false
            val permissions =
                mockk<PermissionService> {
                    every { listUsersWithPermission(EntityType.PROJECT, any(), any()) } answers {
                        val relation = thirdArg<PermissionRelation?>()
                        holders.filterValues { relation == null || it == relation }.keys.map { it.id.toString() }
                    }
                    // The members of the namespace are everybody but the guest.
                    every { listRelationsForUsers(EntityType.NAMESPACE, namespace.id.toString(), any()) } answers {
                        thirdArg<Collection<String>>().filter { it != guest.id.toString() }.associateWith { PermissionRelation.MEMBER }
                    }
                    every { revokePermission(any(), EntityType.PROJECT, any(), any()) } answers {
                        if (failRevoke) throw IllegalStateException("Neo4j unavailable")
                        calls += "revoke"
                        holders.keys.removeAll { it.id.toString() == firstArg<String>() && holders[it] == arg<PermissionRelation>(3) }
                    }
                    every { invalidateAll() } answers { calls += "cache" }
                }
            val users =
                mockk<UserService> {
                    every { findByIds(any<Collection<UUID>>()) } answers {
                        listOf(admin, guest, caller).filter { it.id in firstArg<Collection<UUID>>() }
                    }
                }
            var failFiles = false
            val storage =
                mockk<ExchangeStorageService> {
                    every { projectFileSummary(any(), any()) } returns ExchangeFolderSummary(path = "", files = 4, directories = 1)
                    every { deleteProjectDirectory(any(), any()) } answers {
                        if (failFiles) throw IOException("disk unavailable")
                        calls += "files"
                        5
                    }
                }
            val broadcaster =
                mockk<NamespaceCaseListUpdateBroadcaster> {
                    every { publishCaseCreated(any()) } answers { calls += "broadcast" }
                }
            val service = ProjectDeletionService(projects, caseService, permissions, users, storage, broadcaster)

            fun case(
                title: String = "Case",
                status: CaseStatus = CaseStatus.IDLE,
                parent: Case? = null,
            ): Case =
                Case(
                    namespaceId = namespace.id,
                    projectId = project.id,
                    title = title,
                    status = status,
                    parentCaseId = parent?.id,
                ).also { cases += it }

            fun exists() = projects.findById(project.id) != null
        }

        // ---------------------------------------------------------------------
        // preview
        // ---------------------------------------------------------------------

        "the preview counts the cases, the members and guests, and the files, and changes nothing" {
            val f = Fixture()
            val root = f.case("Root")
            f.case("Child", parent = root)
            f.case("Other root")

            val preview = f.service.preview(f.project.id)

            preview.caseCount shouldBe 3
            preview.runningCaseCount shouldBe 0
            preview.memberCount shouldBe 1
            preview.guestCount shouldBe 1
            preview.fileCount shouldBe 4
            preview.folderCount shouldBe 1
            f.calls shouldBe emptyList()
        }

        "the preview names the running and the pending cases, and the ones a live runtime executes" {
            val f = Fixture()
            val running = f.case("Running", CaseStatus.RUNNING)
            val pending = f.case("Pending", CaseStatus.PENDING)
            val live = f.case("Live").also { f.executing += it.id }
            f.case("Idle")

            val preview = f.service.preview(f.project.id)

            preview.runningCaseCount shouldBe 3
            preview.runningCases.map { it.id }.toSet() shouldBe setOf(running.id, pending.id, live.id)
            preview.runningCases.first { it.id == running.id }.title shouldBe "Running"
        }

        "the preview lists at most 20 running cases but counts them all" {
            val f = Fixture()
            repeat(25) { f.case("Running $it", CaseStatus.RUNNING) }

            val preview = f.service.preview(f.project.id)

            preview.runningCaseCount shouldBe 25
            preview.runningCases.size shouldBe 20
        }

        "the preview of a project that does not exist is a 404" {
            shouldThrow<ResourceNotFoundException> { Fixture().service.preview(UUID.randomUUID()) }
        }

        // ---------------------------------------------------------------------
        // delete
        // ---------------------------------------------------------------------

        "deleting removes the cases, then the files, then every role, then the project, then clears the cache and signals the list" {
            val f = Fixture()
            val root = f.case("Root")

            f.service.delete(f.project.id, caller.id)

            f.calls shouldBe
                listOf("case:${root.id}", "files") +
                // Two holders (an admin and a guest), each revoked once per relation.
                List(2 * PermissionRelation.entries.size) { "revoke" } +
                listOf("cache", "broadcast")
            f.exists() shouldBe false
        }

        "deleting hands only the root cases to the case service, which deletes their sub-cases itself" {
            val f = Fixture()
            val root = f.case("Root")
            val child = f.case("Child", parent = root)
            val grandChild = f.case("Grandchild", parent = child)
            val other = f.case("Other root")

            f.service.delete(f.project.id, caller.id)

            verify(exactly = 1) { f.caseService.delete(root.id) }
            verify(exactly = 1) { f.caseService.delete(other.id) }
            verify(exactly = 0) { f.caseService.delete(child.id) }
            verify(exactly = 0) { f.caseService.delete(grandChild.id) }
        }

        "deleting revokes every relation of everybody who holds a role, the guests included" {
            val f = Fixture()

            f.service.delete(f.project.id, caller.id)

            for (relation in PermissionRelation.entries) {
                verify(exactly = 1) { f.permissions.revokePermission(admin.id.toString(), EntityType.PROJECT, f.project.id.toString(), relation) }
                verify(exactly = 1) { f.permissions.revokePermission(guest.id.toString(), EntityType.PROJECT, f.project.id.toString(), relation) }
            }
        }

        "deleting a project with no case, no file and nobody on it still deletes it" {
            val f = Fixture()
            f.holders.clear()

            f.service.delete(f.project.id, caller.id)

            f.exists() shouldBe false
            f.calls shouldBe listOf("files", "cache", "broadcast")
        }

        "a project with a running case is a 409, and nothing is written" {
            val f = Fixture()
            f.case("Idle")
            f.case("Busy", CaseStatus.RUNNING)

            val failure = shouldThrow<ConflictException> { f.service.delete(f.project.id, caller.id) }

            failure.message!! shouldContain "1 running or pending"
            f.calls shouldBe emptyList()
            f.exists() shouldBe true
            f.holders.size shouldBe 2
        }

        "a pending case, or one with a live execution, also stops the delete" {
            val pending = Fixture().also { it.case("Pending", CaseStatus.PENDING) }
            val live = Fixture().also { f -> f.executing += f.case("Live").id }

            shouldThrow<ConflictException> { pending.service.delete(pending.project.id, caller.id) }
            shouldThrow<ConflictException> { live.service.delete(live.project.id, caller.id) }
            pending.calls shouldBe emptyList()
            live.calls shouldBe emptyList()
        }

        "a project that does not exist is a 404" {
            val f = Fixture()

            shouldThrow<ResourceNotFoundException> { f.service.delete(UUID.randomUUID(), caller.id) }
            f.calls shouldBe emptyList()
        }

        // ---------------------------------------------------------------------
        // a delete that failed half-way is finished by a second call
        // ---------------------------------------------------------------------

        "when the files cannot be deleted, the project stays and a second call finishes the delete" {
            val f = Fixture()
            val root = f.case("Root")
            f.failFiles = true

            shouldThrow<IOException> { f.service.delete(f.project.id, caller.id) }

            f.exists() shouldBe true
            f.calls shouldBe listOf("case:${root.id}")
            f.holders.size shouldBe 2

            f.failFiles = false
            f.service.delete(f.project.id, caller.id)

            f.exists() shouldBe false
            f.holders.size shouldBe 0
            // The case was already gone on the second call: it is not deleted twice.
            verify(exactly = 1) { f.caseService.delete(root.id) }
        }

        "when a role cannot be revoked, the project stays and a second call finishes the delete" {
            val f = Fixture()
            f.case("Root")
            f.failRevoke = true

            shouldThrow<IllegalStateException> { f.service.delete(f.project.id, caller.id) }

            f.exists() shouldBe true
            f.calls.contains("cache") shouldBe false
            f.calls.contains("broadcast") shouldBe false

            f.failRevoke = false
            f.service.delete(f.project.id, caller.id)

            f.exists() shouldBe false
            f.holders.size shouldBe 0
            f.calls.takeLast(2) shouldBe listOf("cache", "broadcast")
        }

        "the cache is not cleared and the list is not signalled when the project could not be deleted" {
            val f = Fixture()
            f.failFiles = true

            shouldThrow<IOException> { f.service.delete(f.project.id, caller.id) }

            f.calls.contains("cache") shouldBe false
            f.calls.contains("broadcast") shouldBe false
        }
    })
