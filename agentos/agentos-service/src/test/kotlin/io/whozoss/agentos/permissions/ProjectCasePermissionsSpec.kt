package io.whozoss.agentos.permissions

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.persistence.neo4j.Neo4jContainerSpec
import io.whozoss.agentos.persistence.neo4j.Neo4jContainerSupport
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.project.ProjectRepository
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.util.UUID

/**
 * The project-aware permission rule of a case, against the real graph.
 *
 * A namespace-level case (no project) must keep every historical outcome: that is the regression net. A project case
 * is readable by the members of its project (a guest included) and by the namespace admins, never by a namespace
 * member who is not in the project; it is writable by the project admins, the namespace admins, and by a direct case
 * ADMIN who still holds a relation on the project. A direct edge grants nothing to someone removed from the project.
 */
@SpringBootTest
@ActiveProfiles("test", "neo4j")
class ProjectCasePermissionsSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun registerNeo4jProperties(registry: DynamicPropertyRegistry) = Neo4jContainerSpec.registerProperties(registry)
    }

    @Autowired lateinit var permissionService: PermissionService

    @Autowired lateinit var userRepository: UserRepository

    @Autowired lateinit var namespaceRepository: NamespaceRepository

    @Autowired lateinit var caseRepository: CaseRepository

    @Autowired lateinit var projectRepository: ProjectRepository

    @Autowired lateinit var driver: Driver

    private fun user(name: String): User =
        userRepository.save(User(metadata = EntityMetadata(), externalId = "$name@example.com", email = "$name@example.com"))

    private fun namespace(): Namespace = namespaceRepository.save(Namespace(metadata = EntityMetadata(), name = "ns-${UUID.randomUUID()}"))

    private fun project(namespace: Namespace): Project =
        projectRepository.save(Project(namespaceId = namespace.id, name = "project-${UUID.randomUUID()}"))

    private fun case(
        namespace: Namespace,
        project: Project? = null,
    ): Case = caseRepository.save(Case(namespaceId = namespace.id, projectId = project?.id))

    private fun grant(
        user: User,
        type: EntityType,
        id: UUID,
        relation: PermissionRelation,
    ) = permissionService.grantPermission(user.id.toString(), type, id.toString(), relation)

    private fun can(
        user: User,
        type: EntityType,
        id: UUID,
        action: Action,
    ): Boolean = permissionService.hasPermission(user.id.toString(), type, id.toString(), action)

    private fun readable(
        user: User,
        vararg cases: Case,
    ): Set<String> = permissionService.filterVisibleIds(user.id.toString(), EntityType.CASE, cases.map { it.id.toString() }, Action.READ)

    private fun writable(
        user: User,
        vararg cases: Case,
    ): Set<String> = permissionService.filterVisibleIds(user.id.toString(), EntityType.CASE, cases.map { it.id.toString() }, Action.WRITE)

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        // ---------------------------------------------------------------------------------------------
        // Namespace-level cases: every historical outcome is unchanged
        // ---------------------------------------------------------------------------------------------

        "a namespace-level case: its direct ADMIN reads and writes it" {
            val ns = namespace()
            val case = case(ns)
            val owner = user("owner")
            grant(owner, EntityType.CASE, case.id, PermissionRelation.ADMIN)

            can(owner, EntityType.CASE, case.id, Action.READ).shouldBeTrue()
            can(owner, EntityType.CASE, case.id, Action.WRITE).shouldBeTrue()
        }

        "a namespace-level case: a direct MEMBER reads it and does not write it" {
            val ns = namespace()
            val case = case(ns)
            val guest = user("member")
            grant(guest, EntityType.CASE, case.id, PermissionRelation.MEMBER)

            can(guest, EntityType.CASE, case.id, Action.READ).shouldBeTrue()
            can(guest, EntityType.CASE, case.id, Action.WRITE).shouldBeFalse()
        }

        "a namespace-level case: a namespace ADMIN reads and writes it, a namespace MEMBER does not read it" {
            val ns = namespace()
            val case = case(ns)
            val admin = user("ns-admin")
            val member = user("ns-member")
            grant(admin, EntityType.NAMESPACE, ns.id, PermissionRelation.ADMIN)
            grant(member, EntityType.NAMESPACE, ns.id, PermissionRelation.MEMBER)

            can(admin, EntityType.CASE, case.id, Action.READ).shouldBeTrue()
            can(admin, EntityType.CASE, case.id, Action.WRITE).shouldBeTrue()
            can(member, EntityType.CASE, case.id, Action.READ).shouldBeFalse()
        }

        // ---------------------------------------------------------------------------------------------
        // Project cases
        // ---------------------------------------------------------------------------------------------

        "a project MEMBER reads every case of the project and writes none" {
            val ns = namespace()
            val project = project(ns)
            val case = case(ns, project)
            val member = user("project-member")
            grant(member, EntityType.NAMESPACE, ns.id, PermissionRelation.MEMBER)
            grant(member, EntityType.PROJECT, project.id, PermissionRelation.MEMBER)

            can(member, EntityType.CASE, case.id, Action.READ).shouldBeTrue()
            can(member, EntityType.CASE, case.id, Action.WRITE).shouldBeFalse()
        }

        "a project ADMIN reads and writes every case of the project" {
            val ns = namespace()
            val project = project(ns)
            val case = case(ns, project)
            val admin = user("project-admin")
            grant(admin, EntityType.NAMESPACE, ns.id, PermissionRelation.MEMBER)
            grant(admin, EntityType.PROJECT, project.id, PermissionRelation.ADMIN)

            can(admin, EntityType.CASE, case.id, Action.READ).shouldBeTrue()
            can(admin, EntityType.CASE, case.id, Action.WRITE).shouldBeTrue()
        }

        "a namespace ADMIN reads and writes a project case without any edge on the project" {
            val ns = namespace()
            val project = project(ns)
            val case = case(ns, project)
            val admin = user("ns-admin")
            grant(admin, EntityType.NAMESPACE, ns.id, PermissionRelation.ADMIN)

            can(admin, EntityType.CASE, case.id, Action.READ).shouldBeTrue()
            can(admin, EntityType.CASE, case.id, Action.WRITE).shouldBeTrue()
        }

        "a namespace MEMBER who is not in the project does not read its cases" {
            val ns = namespace()
            val project = project(ns)
            val case = case(ns, project)
            val outsider = user("outsider")
            grant(outsider, EntityType.NAMESPACE, ns.id, PermissionRelation.MEMBER)

            can(outsider, EntityType.CASE, case.id, Action.READ).shouldBeFalse()
            can(outsider, EntityType.CASE, case.id, Action.WRITE).shouldBeFalse()
        }

        "the creator of a project case, direct case ADMIN and project MEMBER, writes it" {
            val ns = namespace()
            val project = project(ns)
            val case = case(ns, project)
            val creator = user("creator")
            grant(creator, EntityType.NAMESPACE, ns.id, PermissionRelation.MEMBER)
            grant(creator, EntityType.PROJECT, project.id, PermissionRelation.MEMBER)
            grant(creator, EntityType.CASE, case.id, PermissionRelation.ADMIN)

            can(creator, EntityType.CASE, case.id, Action.READ).shouldBeTrue()
            can(creator, EntityType.CASE, case.id, Action.WRITE).shouldBeTrue()
        }

        "a creator removed from the project no longer reads its case, the direct edge grants nothing" {
            val ns = namespace()
            val project = project(ns)
            val case = case(ns, project)
            val creator = user("creator")
            grant(creator, EntityType.NAMESPACE, ns.id, PermissionRelation.MEMBER)
            grant(creator, EntityType.PROJECT, project.id, PermissionRelation.MEMBER)
            grant(creator, EntityType.CASE, case.id, PermissionRelation.ADMIN)
            can(creator, EntityType.CASE, case.id, Action.READ).shouldBeTrue()

            permissionService.revokePermission(creator.id.toString(), EntityType.PROJECT, project.id.toString(), PermissionRelation.MEMBER)

            can(creator, EntityType.CASE, case.id, Action.READ).shouldBeFalse()
            can(creator, EntityType.CASE, case.id, Action.WRITE).shouldBeFalse()
        }

        "a project guest, a member with no role on the namespace, reads the cases of the project and writes none" {
            val ns = namespace()
            val project = project(ns)
            val case = case(ns, project)
            val guest = user("guest")
            grant(guest, EntityType.PROJECT, project.id, PermissionRelation.MEMBER)

            can(guest, EntityType.CASE, case.id, Action.READ).shouldBeTrue()
            can(guest, EntityType.CASE, case.id, Action.WRITE).shouldBeFalse()
        }

        "a member of another project reads nothing of this one" {
            val ns = namespace()
            val project = project(ns)
            val other = project(ns)
            val case = case(ns, project)
            val member = user("other-project-member")
            grant(member, EntityType.NAMESPACE, ns.id, PermissionRelation.MEMBER)
            grant(member, EntityType.PROJECT, other.id, PermissionRelation.ADMIN)

            can(member, EntityType.CASE, case.id, Action.READ).shouldBeFalse()
        }

        // ---------------------------------------------------------------------------------------------
        // The batch filters give the same answers
        // ---------------------------------------------------------------------------------------------

        "filterVisibleIds on cases follows the same rules in batch" {
            val ns = namespace()
            val project = project(ns)
            val projectCase = case(ns, project)
            val namespaceCase = case(ns)
            val member = user("member")
            val admin = user("project-admin")
            val outsider = user("outsider")
            val nsAdmin = user("ns-admin")
            listOf(member, admin, outsider).forEach { grant(it, EntityType.NAMESPACE, ns.id, PermissionRelation.MEMBER) }
            grant(nsAdmin, EntityType.NAMESPACE, ns.id, PermissionRelation.ADMIN)
            grant(member, EntityType.PROJECT, project.id, PermissionRelation.MEMBER)
            grant(admin, EntityType.PROJECT, project.id, PermissionRelation.ADMIN)
            grant(member, EntityType.CASE, namespaceCase.id, PermissionRelation.ADMIN)

            readable(member, projectCase, namespaceCase) shouldContainExactlyInAnyOrder
                listOf(projectCase.id.toString(), namespaceCase.id.toString())
            writable(member, projectCase, namespaceCase) shouldContainExactlyInAnyOrder listOf(namespaceCase.id.toString())
            readable(admin, projectCase, namespaceCase) shouldContainExactlyInAnyOrder listOf(projectCase.id.toString())
            writable(admin, projectCase, namespaceCase) shouldContainExactlyInAnyOrder listOf(projectCase.id.toString())
            readable(outsider, projectCase, namespaceCase).size shouldBe 0
            readable(nsAdmin, projectCase, namespaceCase) shouldContainExactlyInAnyOrder
                listOf(projectCase.id.toString(), namespaceCase.id.toString())
            writable(nsAdmin, projectCase, namespaceCase) shouldContainExactlyInAnyOrder
                listOf(projectCase.id.toString(), namespaceCase.id.toString())
        }

        // ---------------------------------------------------------------------------------------------
        // The project itself
        // ---------------------------------------------------------------------------------------------

        "a namespace MEMBER has no READ on a project, a namespace ADMIN has WRITE, a direct MEMBER has READ" {
            val ns = namespace()
            val project = project(ns)
            val member = user("ns-member")
            val nsAdmin = user("ns-admin")
            val direct = user("direct")
            grant(member, EntityType.NAMESPACE, ns.id, PermissionRelation.MEMBER)
            grant(nsAdmin, EntityType.NAMESPACE, ns.id, PermissionRelation.ADMIN)
            grant(direct, EntityType.NAMESPACE, ns.id, PermissionRelation.MEMBER)
            grant(direct, EntityType.PROJECT, project.id, PermissionRelation.MEMBER)

            can(member, EntityType.PROJECT, project.id, Action.READ).shouldBeFalse()
            can(nsAdmin, EntityType.PROJECT, project.id, Action.WRITE).shouldBeTrue()
            can(direct, EntityType.PROJECT, project.id, Action.READ).shouldBeTrue()
            can(direct, EntityType.PROJECT, project.id, Action.WRITE).shouldBeFalse()
        }

        "the batch read filter of projects keeps the ones with a relation or a namespace ADMIN" {
            val ns = namespace()
            val mine = project(ns)
            val notMine = project(ns)
            val user = user("reader")
            grant(user, EntityType.NAMESPACE, ns.id, PermissionRelation.MEMBER)
            grant(user, EntityType.PROJECT, mine.id, PermissionRelation.MEMBER)

            permissionService.filterVisibleIds(
                user.id.toString(),
                EntityType.PROJECT,
                listOf(mine.id.toString(), notMine.id.toString()),
                Action.READ,
            ) shouldContainExactlyInAnyOrder listOf(mine.id.toString())
        }
    }
}
