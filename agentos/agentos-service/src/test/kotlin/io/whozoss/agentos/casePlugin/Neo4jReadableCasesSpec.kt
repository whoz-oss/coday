package io.whozoss.agentos.casePlugin

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionNodeNeo4jRepository
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.Neo4jContainerSpec
import io.whozoss.agentos.persistence.neo4j.Neo4jContainerSupport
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
 * What `ListCases` and `SearchCases` can reach is what the user may read, on the real graph.
 *
 * For one namespace, the cases that [CaseHistoryService] lists for each kind of user are compared with the answer of
 * [PermissionService] (Case READ) for every case of the namespace. Nothing here is mocked: the Cypher of
 * `findAccessibleByUserInNamespace`, the permission queries and the soft deletion are the production ones.
 */
@SpringBootTest
@ActiveProfiles("test", "neo4j")
class Neo4jReadableCasesSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun registerNeo4jProperties(registry: DynamicPropertyRegistry) = Neo4jContainerSpec.registerProperties(registry)
    }

    @Autowired lateinit var caseHistoryService: CaseHistoryService

    @Autowired lateinit var permissionService: PermissionService

    @Autowired lateinit var permissionNodeRepository: PermissionNodeNeo4jRepository

    @Autowired lateinit var userRepository: UserRepository

    @Autowired lateinit var namespaceRepository: NamespaceRepository

    @Autowired lateinit var caseRepository: CaseRepository

    @Autowired lateinit var driver: Driver

    private fun user(
        name: String,
        isAdmin: Boolean = false,
    ): User =
        userRepository.save(User(metadata = EntityMetadata(), externalId = name, email = name, isAdmin = isAdmin))

    private fun namespace(name: String): Namespace = namespaceRepository.save(Namespace(metadata = EntityMetadata(), name = name))

    private fun case(
        namespaceId: UUID,
        title: String,
        parent: Case? = null,
    ): Case = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = namespaceId, title = title, parentCaseId = parent?.id))

    private fun admin(
        user: User,
        label: String,
        id: UUID,
    ) = permissionNodeRepository.createAdminPermission(user.id.toString(), id.toString(), label)

    private fun member(
        user: User,
        label: String,
        id: UUID,
    ) = permissionNodeRepository.createMemberPermission(user.id.toString(), id.toString(), label)

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        "the cases listed for a user are exactly the ones Case READ allows, for every kind of user" {
            val ns = namespace("readable")
            val other = namespace("other")
            val owner = user("owner")
            val guest = user("guest")
            val nsAdmin = user("ns-admin")
            val nsMember = user("ns-member")
            val superAdmin = user("super-admin", isAdmin = true)
            val stranger = user("stranger")
            val parentOnly = user("parent-only")

            val own = case(ns.id, "own")
            val shared = case(ns.id, "shared with the guest")
            val untouched = case(ns.id, "nobody's")
            val parent = case(ns.id, "parent")
            val subCase = case(ns.id, "sub-case", parent = parent)
            val deleted = case(ns.id, "deleted")
            val foreign = case(other.id, "other namespace")

            admin(owner, "Case", own.id)
            admin(owner, "Case", shared.id)
            member(guest, "Case", shared.id)
            admin(owner, "Case", deleted.id)
            admin(owner, "Case", foreign.id)
            admin(parentOnly, "Case", parent.id)
            admin(nsAdmin, "Namespace", ns.id)
            member(nsMember, "Namespace", ns.id)
            caseRepository.delete(deleted.id)

            val expected: Map<User, Set<UUID>> =
                mapOf(
                    owner to setOf(own.id, shared.id),
                    guest to setOf(shared.id),
                    nsAdmin to setOf(own.id, shared.id, untouched.id, parent.id),
                    nsMember to emptySet(),
                    superAdmin to setOf(own.id, shared.id, untouched.id, parent.id),
                    stranger to emptySet(),
                    parentOnly to setOf(parent.id),
                )

            expected.forEach { (who, ids) ->
                val listed = caseHistoryService.listCases(who.id, ns.id, null, CasePeriod(), null, 200).cases.map { it.case.id }.toSet()
                withClue("${who.externalId} lists") { listed shouldBe ids }
            }

            // The sub-case is folded into its parent for whoever sees both, so the equivalence is checked on the trees:
            // every case of the namespace that is not folded, listed if and only if Case READ allows it.
            val everyActiveCase = listOf(own, shared, untouched, parent, subCase)
            expected.keys.forEach { who ->
                val reachable =
                    caseHistoryService.listCases(who.id, ns.id, null, CasePeriod(), null, 200).cases.map { it.case.id }.toSet()
                everyActiveCase.filter { it.id != subCase.id }.forEach { c ->
                    val canRead = permissionService.hasPermission(who.id.toString(), EntityType.CASE, c.id.toString(), Action.READ)
                    withClue("${who.externalId} / ${c.title}") { (c.id in reachable) shouldBe canRead }
                }
            }
        }
    }
}
