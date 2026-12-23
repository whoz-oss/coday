package io.whozoss.agentos.caseFlow

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.project.InMemoryProjectRepository
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.project.ProjectService
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.security.access.AccessDeniedException
import java.util.UUID

/**
 * The rules of moving a case between the namespace level and the projects: who may, what is refused before anything is
 * written, what moves with the case, and what the preview tells.
 */
class CaseMoveServiceUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()

        fun user(name: String) = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = name, email = name)

        val admin = user("admin@example.com")
        val member = user("member@example.com")
        val outsider = user("guest@example.com")

        class Fixture {
            val cases = InMemoryCaseRepository()
            val projects = InMemoryProjectRepository()
            val alpha = projects.save(Project(namespaceId = namespaceId, name = "Alpha"))
            val beta = projects.save(Project(namespaceId = namespaceId, name = "Beta"))
            val foreign = projects.save(Project(namespaceId = UUID.randomUUID(), name = "Foreign"))
            val broadcaster = mockk<NamespaceCaseListUpdateBroadcaster>(relaxed = true)
            var running = false
            var cacheCleared = 0

            /** Direct members of cases: case id to (user to relation). Relations on projects: project id to users. */
            val onCase = mutableMapOf<UUID, MutableMap<User, PermissionRelation>>()
            val onProject = mutableMapOf<UUID, MutableSet<User>>()

            val permissions =
                mockk<PermissionService> {
                    every { hasPermission(any(), EntityType.NAMESPACE, namespaceId.toString(), Action.WRITE) } answers {
                        firstArg<String>() == admin.id.toString()
                    }
                    every { invalidateAll() } answers { cacheCleared++ }
                    every { listUsersWithPermission(EntityType.CASE, any(), PermissionRelation.ADMIN) } answers {
                        onCase[UUID.fromString(secondArg())].orEmpty().filterValues { it == PermissionRelation.ADMIN }.keys.map { it.id.toString() }
                    }
                    every { listUsersWithPermission(EntityType.CASE, any(), PermissionRelation.MEMBER) } answers {
                        onCase[UUID.fromString(secondArg())].orEmpty().filterValues { it == PermissionRelation.MEMBER }.keys.map { it.id.toString() }
                    }
                    every { listRelationsForUsers(EntityType.PROJECT, any(), any()) } answers {
                        val inProject = onProject[UUID.fromString(secondArg())].orEmpty().map { it.id.toString() }
                        thirdArg<Collection<String>>().filter { it in inProject }.associateWith { PermissionRelation.MEMBER }
                    }
                    // The members of the namespace are everybody but the outsider.
                    every { listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), any()) } answers {
                        thirdArg<Collection<String>>().filter { it != outsider.id.toString() }.associateWith { PermissionRelation.MEMBER }
                    }
                }
            val users =
                mockk<UserService> {
                    every { findByIds(any<Collection<UUID>>()) } answers {
                        listOf(admin, member, outsider).filter { it.id in firstArg<Collection<UUID>>() }
                    }
                }
            val projectService =
                mockk<ProjectService> {
                    every { findById(any(), any()) } answers { projects.findById(firstArg()) }
                }
            val runningCheck = object : CaseRunningCheck {
                override fun hasRunningExecutions(caseIds: Collection<UUID>) = running
            }
            val service = CaseMoveService(cases, projectService, permissions, users, broadcaster, runningCheck)

            fun case(
                projectId: UUID? = null,
                parent: UUID? = null,
                status: CaseStatus = CaseStatus.IDLE,
            ): Case = cases.save(Case(namespaceId = namespaceId, projectId = projectId, parentCaseId = parent, status = status))
        }

        "a namespace administrator moves a namespace-level case into a project" {
            val f = Fixture()
            val case = f.case()

            val moved = f.service.move(admin.id, case.id, f.alpha.id)

            moved.projectId shouldBe f.alpha.id
            f.cases.findById(case.id)!!.projectId shouldBe f.alpha.id
        }

        "a case moves from a project to another, and back to the namespace level" {
            val f = Fixture()
            val case = f.case(projectId = f.alpha.id)

            f.service.move(admin.id, case.id, f.beta.id).projectId shouldBe f.beta.id
            f.service.move(admin.id, case.id, null).projectId shouldBe null
        }

        "the sub-cases move with their root, however deep" {
            val f = Fixture()
            val root = f.case()
            val child = f.case(parent = root.id)
            val grandchild = f.case(parent = child.id)
            val bystander = f.case()

            f.service.move(admin.id, root.id, f.alpha.id)

            listOf(root, child, grandchild).forEach { f.cases.findById(it.id)!!.projectId shouldBe f.alpha.id }
            f.cases.findById(bystander.id)!!.projectId shouldBe null
        }

        "the permission cache is cleared and the case list reloaded once the case has moved" {
            val f = Fixture()
            val case = f.case()

            f.service.move(admin.id, case.id, f.alpha.id)

            f.cacheCleared shouldBe 1
            verify(exactly = 1) { f.broadcaster.publishCaseCreated(namespaceId) }
        }

        "somebody who does not administer the namespace cannot move a case: 403, and nothing changes" {
            val f = Fixture()
            val case = f.case()

            shouldThrow<AccessDeniedException> { f.service.move(member.id, case.id, f.alpha.id) }

            f.cases.findById(case.id)!!.projectId shouldBe null
            f.cacheCleared shouldBe 0
        }

        "a sub-case cannot be moved alone: 400, move its root" {
            val f = Fixture()
            val root = f.case()
            val child = f.case(parent = root.id)

            shouldThrow<BadRequestException> { f.service.move(admin.id, child.id, f.alpha.id) }.message!! shouldContain "root"
        }

        "an unknown case is a 404" {
            shouldThrow<ResourceNotFoundException> { Fixture().service.move(admin.id, UUID.randomUUID(), null) }
        }

        "an unknown project is a 404, and a project of another namespace a 400" {
            val f = Fixture()
            val case = f.case()

            shouldThrow<ResourceNotFoundException> { f.service.move(admin.id, case.id, UUID.randomUUID()) }
            shouldThrow<BadRequestException> { f.service.move(admin.id, case.id, f.foreign.id) }
        }

        "moving a case where it already is is a 400" {
            val f = Fixture()
            val atNamespace = f.case()
            val inAlpha = f.case(projectId = f.alpha.id)

            shouldThrow<BadRequestException> { f.service.move(admin.id, atNamespace.id, null) }
            shouldThrow<BadRequestException> { f.service.move(admin.id, inAlpha.id, f.alpha.id) }
        }

        "a running, pending or executing case cannot be moved: 409, and no case of the tree changes" {
            val f = Fixture()
            val root = f.case()
            val busyChild = f.case(parent = root.id, status = CaseStatus.RUNNING)

            shouldThrow<ConflictException> { f.service.move(admin.id, root.id, f.alpha.id) }
            f.cases.findById(root.id)!!.projectId shouldBe null
            f.cases.findById(busyChild.id)!!.projectId shouldBe null

            val pending = f.case(status = CaseStatus.PENDING)
            shouldThrow<ConflictException> { f.service.move(admin.id, pending.id, f.alpha.id) }

            val executing = f.case()
            f.running = true
            shouldThrow<ConflictException> { f.service.move(admin.id, executing.id, f.alpha.id) }
        }

        "the preview of a case leaving a project warns that its files and memory stay there" {
            val f = Fixture()
            val case = f.case(projectId = f.alpha.id)

            val preview = f.service.preview(admin.id, case.id, null)

            preview.sourceProjectId shouldBe f.alpha.id
            preview.targetProjectId shouldBe null
            preview.warnings.single() shouldContain "Alpha"
            preview.warnings.single() shouldContain "may no longer be accessible"
        }

        "the preview of a namespace-level case entering a project carries no leaving warning" {
            val f = Fixture()

            f.service.preview(admin.id, f.case().id, f.alpha.id).warnings shouldBe emptyList()
        }

        "the preview lists who loses access to a case moved into a project, and does not change anything" {
            val f = Fixture()
            val case = f.case()
            f.onCase[case.id] = mutableMapOf(admin to PermissionRelation.ADMIN, member to PermissionRelation.MEMBER)
            f.onProject[f.alpha.id] = mutableSetOf()

            val preview = f.service.preview(admin.id, case.id, f.alpha.id)

            preview.losingAccess.map { it.id } shouldContainExactlyInAnyOrder listOf(member.id)
            f.cases.findById(case.id)!!.projectId shouldBe null
            f.cacheCleared shouldBe 0
        }

        "a member of the destination project does not lose access" {
            val f = Fixture()
            val case = f.case()
            f.onCase[case.id] = mutableMapOf(member to PermissionRelation.MEMBER)
            f.onProject[f.alpha.id] = mutableSetOf(member)

            f.service.preview(admin.id, case.id, f.alpha.id).losingAccess shouldBe emptyList()
        }

        "the preview lists, for a move back to the namespace, who stays as a case guest" {
            val f = Fixture()
            val case = f.case(projectId = f.alpha.id)
            f.onCase[case.id] = mutableMapOf(member to PermissionRelation.MEMBER, outsider to PermissionRelation.MEMBER)

            val preview = f.service.preview(admin.id, case.id, null)

            preview.keptAsCaseGuests.map { it.id } shouldContainExactlyInAnyOrder listOf(outsider.id)
            preview.losingAccess shouldBe emptyList()
        }

        "a preview obeys the same refusals as the move" {
            val f = Fixture()
            val case = f.case()

            shouldThrow<AccessDeniedException> { f.service.preview(member.id, case.id, f.alpha.id) }
            shouldThrow<BadRequestException> { f.service.preview(admin.id, case.id, null) }
        }
    })
