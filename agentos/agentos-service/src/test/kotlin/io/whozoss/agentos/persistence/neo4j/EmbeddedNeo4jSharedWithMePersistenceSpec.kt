package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.permissions.PermissionNodeNeo4jRepository
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserRepository
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import java.util.UUID

/**
 * Persistence contract of [CaseRepository.findSharedWithUser], the query behind "Shared with me", exercised against
 * the embedded Neo4j harness.
 *
 * World of the tests: users A (creator), B (the one who is shared with) and C (unrelated); namespace N where A is
 * ADMIN and B has no role (B is a guest there); namespace M where A and B are MEMBER.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jSharedWithMePersistenceSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var permissionNodeRepository: PermissionNodeNeo4jRepository

    @Autowired lateinit var userRepository: UserRepository

    @Autowired lateinit var namespaceRepository: NamespaceRepository

    @Autowired lateinit var caseRepository: CaseRepository

    @Autowired lateinit var driver: Driver

    private fun createUser(externalId: String): User =
        userRepository.save(User(metadata = EntityMetadata(), externalId = externalId, email = externalId, isAdmin = false))

    private fun createNamespace(name: String): Namespace = namespaceRepository.save(Namespace(metadata = EntityMetadata(), name = name))

    private fun createCase(
        namespace: Namespace,
        createdBy: User?,
    ): Case =
        caseRepository.save(
            Case(metadata = EntityMetadata(createdBy = createdBy?.id?.toString()), namespaceId = namespace.id),
        )

    private fun admin(
        user: User,
        entity: UUID,
        label: String,
    ) = permissionNodeRepository.createAdminPermission(user.id.toString(), entity.toString(), label)

    private fun member(
        user: User,
        entity: UUID,
        label: String,
    ) = permissionNodeRepository.createMemberPermission(user.id.toString(), entity.toString(), label)

    private fun sharedWith(user: User): Set<UUID> = caseRepository.findSharedWithUser(user.id).map { it.id }.toSet()

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "a case of A shared with B, who has no role on its namespace, is listed for B and not for A" {
            val a = createUser("a@example.com")
            val b = createUser("b@example.com")
            val n = createNamespace("N")
            admin(a, n.id, "Namespace")
            val case = createCase(n, createdBy = a)
            admin(a, case.id, "Case")
            member(b, case.id, "Case")

            sharedWith(b) shouldBe setOf(case.id)
            sharedWith(a).shouldBeEmpty()
        }

        "a case of A in a namespace where B is a member, shared directly with B, is listed for B" {
            val a = createUser("a@example.com")
            val b = createUser("b@example.com")
            val m = createNamespace("M")
            member(a, m.id, "Namespace")
            member(b, m.id, "Namespace")
            val case = createCase(m, createdBy = a)
            admin(a, case.id, "Case")
            member(b, case.id, "Case")

            sharedWith(b) shouldBe setOf(case.id)
        }

        "the own cases of B are never listed for B, whatever their namespace" {
            val b = createUser("b@example.com")
            val m = createNamespace("M")
            val n = createNamespace("N")
            member(b, m.id, "Namespace")
            val inMember = createCase(m, createdBy = b)
            val inOther = createCase(n, createdBy = b)
            admin(b, inMember.id, "Case")
            admin(b, inOther.id, "Case")

            sharedWith(b).shouldBeEmpty()
        }

        "a legacy case without creator is listed when B has no role on its namespace" {
            val a = createUser("a@example.com")
            val b = createUser("b@example.com")
            val n = createNamespace("N")
            val legacy = createCase(n, createdBy = null)
            admin(a, legacy.id, "Case")
            member(b, legacy.id, "Case")

            sharedWith(b) shouldBe setOf(legacy.id)
        }

        "a legacy case without creator is not listed when B has a role on its namespace: it may be their own" {
            val a = createUser("a@example.com")
            val b = createUser("b@example.com")
            val m = createNamespace("M")
            member(a, m.id, "Namespace")
            member(b, m.id, "Namespace")
            val legacy = createCase(m, createdBy = null)
            admin(a, legacy.id, "Case")
            member(b, legacy.id, "Case")

            sharedWith(b).shouldBeEmpty()
        }

        "a legacy case is not listed when B is ADMIN of its namespace either" {
            val b = createUser("b@example.com")
            val n = createNamespace("N")
            admin(b, n.id, "Namespace")
            val legacy = createCase(n, createdBy = null)
            admin(b, legacy.id, "Case")

            sharedWith(b).shouldBeEmpty()
        }

        "a removed case is not listed" {
            val a = createUser("a@example.com")
            val b = createUser("b@example.com")
            val n = createNamespace("N")
            val case = createCase(n, createdBy = a)
            admin(a, case.id, "Case")
            member(b, case.id, "Case")
            caseRepository.delete(case.id)

            sharedWith(b).shouldBeEmpty()
        }

        "a revoked share leaves the list" {
            val a = createUser("a@example.com")
            val b = createUser("b@example.com")
            val n = createNamespace("N")
            val case = createCase(n, createdBy = a)
            admin(a, case.id, "Case")
            member(b, case.id, "Case")
            sharedWith(b) shouldBe setOf(case.id)

            permissionNodeRepository.deleteMemberPermission(b.id.toString(), case.id.toString(), "Case")

            sharedWith(b).shouldBeEmpty()
        }

        "a user with no relation gets an empty list, and the cases shared with B never leak to C" {
            val a = createUser("a@example.com")
            val b = createUser("b@example.com")
            val c = createUser("c@example.com")
            val n = createNamespace("N")
            val case = createCase(n, createdBy = a)
            admin(a, case.id, "Case")
            member(b, case.id, "Case")

            sharedWith(c).shouldBeEmpty()
            sharedWith(b) shouldBe setOf(case.id)
        }

        "a namespace admin without a direct relation on a case of someone else does not see it as shared" {
            val a = createUser("a@example.com")
            val b = createUser("b@example.com")
            val n = createNamespace("N")
            admin(b, n.id, "Namespace")
            val case = createCase(n, createdBy = a)
            admin(a, case.id, "Case")

            sharedWith(b).shouldBeEmpty()
        }

        "cases of several namespaces come back together, once each, oldest first" {
            val a = createUser("a@example.com")
            val b = createUser("b@example.com")
            val n = createNamespace("N")
            val m = createNamespace("M")
            member(b, m.id, "Namespace")
            val first = createCase(n, createdBy = a)
            val second = createCase(m, createdBy = a)
            listOf(first, second).forEach { admin(a, it.id, "Case") }
            listOf(first, second).forEach { member(b, it.id, "Case") }

            caseRepository.findSharedWithUser(b.id).map { it.id } shouldBe listOf(first.id, second.id)
        }
    }
}
