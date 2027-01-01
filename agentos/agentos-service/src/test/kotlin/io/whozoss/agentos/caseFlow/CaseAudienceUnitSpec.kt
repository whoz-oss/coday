package io.whozoss.agentos.caseFlow

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/**
 * The rule of [CaseAudience]: the content of a source case may be brought into a target case only if every reader of
 * the target also reads the source (`readers(target) ⊆ readers(source)`), namespace administrators and super-admins
 * left out on both sides.
 *
 * The world is a small fake of the permission graph: who holds a relation on which case or project, who administers the
 * namespace, and who is a super-admin. Names stand for users, so that each example reads like the rule.
 */
class CaseAudienceUnitSpec :
    StringSpec({

        val namespaceId: UUID = UUID.randomUUID()

        class World {
            val ids = mutableMapOf<String, UUID>()
            val caseReaders = mutableMapOf<UUID, Set<String>>()
            val projectReaders = mutableMapOf<UUID, Set<String>>()
            val namespaceAdmins = mutableSetOf<String>()
            val superAdmins = mutableSetOf<String>()
            val cases = mutableMapOf<UUID, Case>()

            fun id(name: String): UUID = ids.getOrPut(name) { UUID.randomUUID() }

            private fun names(users: Collection<String>): List<String> = users.map { id(it).toString() }

            val permissions =
                mockk<PermissionService> {
                    every { listUsersWithPermission(EntityType.CASE, any(), null) } answers {
                        names(caseReaders[UUID.fromString(secondArg())].orEmpty())
                    }
                    every { listUsersWithPermission(EntityType.PROJECT, any(), null) } answers {
                        names(projectReaders[UUID.fromString(secondArg())].orEmpty())
                    }
                    every { listUsersWithPermission(EntityType.NAMESPACE, any(), PermissionRelation.ADMIN) } answers {
                        names(namespaceAdmins)
                    }
                }
            val users =
                mockk<UserService> {
                    every { findByIds(any<Collection<UUID>>(), any()) } answers {
                        firstArg<Collection<UUID>>().map { userId ->
                            val name = ids.entries.first { it.value == userId }.key
                            User(metadata = EntityMetadata(id = userId), externalId = name, isAdmin = name in superAdmins)
                        }
                    }
                }
            val repository =
                mockk<CaseRepository> {
                    every { findByIds(any<Collection<UUID>>(), any()) } answers {
                        firstArg<Collection<UUID>>().mapNotNull { cases[it] }
                    }
                }
            val audience = CaseAudience(repository, permissions, users)

            fun case(
                readers: Set<String>,
                projectId: UUID? = null,
            ): Case =
                Case(metadata = EntityMetadata(id = UUID.randomUUID()), namespaceId = namespaceId, projectId = projectId).also {
                    caseReaders[it.id] = readers
                    cases[it.id] = it
                }

            fun project(members: Set<String>): UUID = UUID.randomUUID().also { projectReaders[it] = members }

            fun allowed(
                source: Case,
                target: Case,
            ) = audience.mayFlowInto(source, target)
        }

        // -------------------------------------------------------------------------
        // The rule, on people
        // -------------------------------------------------------------------------

        "a target read by Alice and Bob refuses a source read by Alice, Carol and Dave: Bob cannot read it" {
            val w = World()
            val target = w.case(setOf("alice", "bob"))
            val source = w.case(setOf("alice", "carol", "dave"))

            w.allowed(source, target) shouldBe false
        }

        "a target read by Alice, Carol and Dave refuses a source read by Alice and Bob: Carol and Dave cannot read it" {
            val w = World()
            val target = w.case(setOf("alice", "carol", "dave"))
            val source = w.case(setOf("alice", "bob"))

            w.allowed(source, target) shouldBe false
        }

        "a private source is refused for a shared target" {
            val w = World()
            val target = w.case(setOf("alice", "bob"))
            val source = w.case(setOf("alice"))

            w.allowed(source, target) shouldBe false
        }

        "a source read by more people is accepted by a private target" {
            val w = World()
            val target = w.case(setOf("alice"))
            val source = w.case(setOf("alice", "bob", "carol"))

            w.allowed(source, target) shouldBe true
        }

        "a project source is accepted by a private target when the user is in the project" {
            val w = World()
            val project = w.project(setOf("alice", "bob", "carol"))
            val target = w.case(setOf("alice"))
            val source = w.case(emptySet(), projectId = project)

            w.allowed(source, target) shouldBe true
        }

        "a source with exactly the same readers is accepted" {
            val w = World()
            val target = w.case(setOf("alice", "bob"))
            val source = w.case(setOf("bob", "alice"))

            w.allowed(source, target) shouldBe true
        }

        "a guest who reads the target only refuses the source: they would read it there" {
            val w = World()
            val target = w.case(setOf("alice", "guest"))
            val source = w.case(setOf("alice", "bob"))

            w.allowed(source, target) shouldBe false
        }

        "the same people in both cases is not about counting: two of two differently named readers is refused" {
            val w = World()
            val target = w.case(setOf("alice", "bob"))
            val source = w.case(setOf("alice", "carol"))

            w.allowed(source, target) shouldBe false
        }

        "a case is always accepted into itself" {
            val w = World()
            val case = w.case(setOf("alice", "bob"))

            w.allowed(case, case) shouldBe true
        }

        // -------------------------------------------------------------------------
        // Administrators are left out
        // -------------------------------------------------------------------------

        "a namespace administrator who reads the target only is ignored: they read every source anyway" {
            val w = World()
            w.namespaceAdmins += "boss"
            val target = w.case(setOf("alice", "boss"))
            val source = w.case(setOf("alice"))

            w.allowed(source, target) shouldBe true
        }

        "a namespace administrator who reads the source only changes nothing" {
            val w = World()
            w.namespaceAdmins += "boss"
            val target = w.case(setOf("alice"))
            val source = w.case(setOf("alice", "boss"))

            w.allowed(source, target) shouldBe true
        }

        "a super-admin who reads the target only is ignored" {
            val w = World()
            w.superAdmins += "root"
            val target = w.case(setOf("alice", "root"))
            val source = w.case(setOf("alice"))

            w.allowed(source, target) shouldBe true
        }

        "a target read only by an administrator accepts any source that has readers" {
            val w = World()
            w.namespaceAdmins += "boss"
            val target = w.case(setOf("boss"))
            val source = w.case(setOf("alice"))

            w.allowed(source, target) shouldBe true
        }

        "an administrator does not excuse a regular reader of the target" {
            val w = World()
            w.namespaceAdmins += "boss"
            val target = w.case(setOf("alice", "bob", "boss"))
            val source = w.case(setOf("alice", "boss"))

            w.allowed(source, target) shouldBe false
        }

        // -------------------------------------------------------------------------
        // Projects
        // -------------------------------------------------------------------------

        "two cases of the same project are accepted without looking at a single person" {
            val w = World()
            val project = w.project(setOf("alice", "bob"))
            val target = w.case(emptySet(), projectId = project)
            val source = w.case(emptySet(), projectId = project)

            w.allowed(source, target) shouldBe true

            verify(exactly = 0) { w.permissions.listUsersWithPermission(EntityType.PROJECT, any(), any()) }
        }

        "a namespace-level source read by fewer people than the project is refused for a project case" {
            val w = World()
            val project = w.project(setOf("alice", "bob"))
            val target = w.case(emptySet(), projectId = project)
            val source = w.case(setOf("alice"))

            w.allowed(source, target) shouldBe false
        }

        "a source of another project is refused unless it is read by everybody of the target project" {
            val w = World()
            val mine = w.project(setOf("alice", "bob"))
            val wider = w.project(setOf("alice", "bob", "carol"))
            val narrower = w.project(setOf("alice"))
            val target = w.case(emptySet(), projectId = mine)

            w.allowed(w.case(emptySet(), projectId = wider), target) shouldBe true
            w.allowed(w.case(emptySet(), projectId = narrower), target) shouldBe false
        }

        // -------------------------------------------------------------------------
        // Fail closed
        // -------------------------------------------------------------------------

        "a target for which no relation was found refuses everything: a lookup that failed is not an empty audience" {
            val w = World()
            val target = w.case(emptySet())
            val source = w.case(setOf("alice"))

            w.allowed(source, target) shouldBe false
        }

        "a source for which no relation was found is refused" {
            val w = World()
            val target = w.case(setOf("alice"))
            val source = w.case(emptySet())

            w.allowed(source, target) shouldBe false
        }

        // -------------------------------------------------------------------------
        // Destinations
        // -------------------------------------------------------------------------

        "without a current case everything is accepted: nobody else reads the result" {
            val w = World()

            w.audience.destinationOfCaseId(null).accepts(w.case(setOf("alice"))) shouldBe true
        }

        "a current case that cannot be found accepts nothing" {
            val w = World()

            w.audience.destinationOfCaseId(UUID.randomUUID()).accepts(w.case(setOf("alice"))) shouldBe false
        }

        "the destination of a current case found by its id applies the rule" {
            val w = World()
            val target = w.case(setOf("alice", "bob"))
            val destination = w.audience.destinationOfCaseId(target.id)

            destination.accepts(w.case(setOf("alice", "bob", "carol"))) shouldBe true
            destination.accepts(w.case(setOf("alice"))) shouldBe false
        }

        "a destination looks its own readers up once, however many sources it is asked about" {
            val w = World()
            val target = w.case(setOf("alice"))
            val destination = w.audience.destinationOf(target)

            repeat(5) { destination.accepts(w.case(setOf("alice", "bob"))) }

            verify(exactly = 1) { w.permissions.listUsersWithPermission(EntityType.CASE, target.id.toString(), null) }
        }

        "a destination decides a given source once" {
            val w = World()
            val target = w.case(setOf("alice"))
            val source = w.case(setOf("alice", "bob"))
            val destination = w.audience.destinationOf(target)

            repeat(4) { destination.accepts(source) shouldBe true }

            verify(exactly = 1) { w.permissions.listUsersWithPermission(EntityType.CASE, source.id.toString(), null) }
        }

        // -------------------------------------------------------------------------
        // readersOf
        // -------------------------------------------------------------------------

        "the readers of a namespace-level case are its direct members, administrators left out" {
            val w = World()
            w.namespaceAdmins += "boss"
            val case = w.case(setOf("alice", "guest", "boss"))

            w.audience.readersOf(case) shouldBe
                Audience.Users(setOf(w.id("alice").toString(), w.id("guest").toString()))
        }

        "the readers of a project case are its project, kept as a scope and never expanded" {
            val w = World()
            val project = w.project(setOf("alice"))
            val case = w.case(setOf("alice"), projectId = project)

            w.audience.readersOf(case) shouldBe Audience.ProjectMembers(project, namespaceId)

            verify(exactly = 0) { w.permissions.listUsersWithPermission(EntityType.PROJECT, any(), any()) }
        }
    })
