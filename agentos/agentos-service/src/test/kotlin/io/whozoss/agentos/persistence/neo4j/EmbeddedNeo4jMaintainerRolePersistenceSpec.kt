package io.whozoss.agentos.persistence.neo4j

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.datatest.withData
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.agentConfig.AgentConfig
import io.whozoss.agentos.agentConfig.AgentConfigRepository
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.configAgent.ConfigNamespaceDiagnosis
import io.whozoss.agentos.configAgent.NamespaceRole
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigRepository
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespacePermissionService
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.namespace.NamespaceRoleEntry
import io.whozoss.agentos.namespace.SyncUserRolesRequest
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.FavoriteService
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionRepository
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.project.ProjectRepository
import io.whozoss.agentos.prompt.Prompt
import io.whozoss.agentos.prompt.PromptRepository
import io.whozoss.agentos.sdk.api.user.UserMembershipRole
import io.whozoss.agentos.sdk.api.user.UsersListFilters
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserOffboardingService
import io.whozoss.agentos.user.UserRepository
import io.whozoss.agentos.userGroup.UserGroup
import io.whozoss.agentos.userGroup.UserGroupRepository
import org.neo4j.driver.Driver
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import java.util.UUID

/**
 * The MAINTAINER role against the embedded Neo4j harness: the exclusive-relation ladder
 * ADMIN > MAINTAINER > MEMBER on namespaces, the read paths that must include it, the owner-private Case
 * boundary, and the membership/sync/offboarding write paths.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class EmbeddedNeo4jMaintainerRolePersistenceSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var permissionRepository: PermissionRepository

    @Autowired lateinit var permissionService: PermissionService

    @Autowired lateinit var namespacePermissionService: NamespacePermissionService

    @Autowired lateinit var favoriteService: FavoriteService

    @Autowired lateinit var offboardingService: UserOffboardingService

    @Autowired lateinit var diagnosis: ConfigNamespaceDiagnosis

    @Autowired lateinit var userRepository: UserRepository

    @Autowired lateinit var namespaceRepository: NamespaceRepository

    @Autowired lateinit var caseRepository: CaseRepository

    @Autowired lateinit var projectRepository: ProjectRepository

    @Autowired lateinit var agentConfigRepository: AgentConfigRepository

    @Autowired lateinit var userGroupRepository: UserGroupRepository

    @Autowired lateinit var promptRepository: PromptRepository

    @Autowired lateinit var integrationConfigRepository: IntegrationConfigRepository

    @Autowired lateinit var driver: Driver

    private fun user(isAdmin: Boolean = false): User {
        val id = UUID.randomUUID()
        return userRepository.save(
            User(metadata = EntityMetadata(id = id), externalId = "u-$id@example.com", email = "u-$id@example.com", isAdmin = isAdmin),
        )
    }

    private fun namespace(): Namespace =
        namespaceRepository.save(Namespace(metadata = EntityMetadata(), name = "ns", externalId = "ns-${UUID.randomUUID()}"))

    private fun grant(
        user: User,
        namespace: Namespace,
        relation: PermissionRelation,
    ) = permissionService.grantPermission(user.id.toString(), EntityType.NAMESPACE, namespace.id.toString(), relation)

    /** The relation edges between the user and the namespace, read straight from the graph. */
    private fun edges(
        user: User,
        namespace: Namespace,
    ): List<String> =
        driver.session().use { session ->
            session
                .run(
                    "MATCH (:User {id: \$u})-[r:ADMIN|MAINTAINER|MEMBER]->(:Namespace {id: \$n}) RETURN type(r) AS t",
                    mapOf("u" to user.id.toString(), "n" to namespace.id.toString()),
                ).list { it["t"].asString() }
        }

    private fun can(
        user: User,
        type: EntityType,
        id: UUID,
        action: Action,
    ) = permissionService.hasPermission(user.id.toString(), type, id.toString(), action)

    /** The actions the user holds on the entity, among all of [Action.entries]. */
    private fun actionsOf(
        user: User,
        type: EntityType,
        id: UUID,
    ): Set<Action> = Action.entries.filter { can(user, type, id, it) }.toSet()

    private fun agent(namespace: Namespace) =
        agentConfigRepository.save(
            AgentConfig(metadata = EntityMetadata(), namespaceId = namespace.id, name = "agent-${UUID.randomUUID()}", enabled = true),
        )


    /** A namespace row of one label: shared (no userId), personal to [owner], and the personal row of a third user. */
    private inner class OverlayRows(
        val ns: Namespace,
        val type: EntityType,
        private val create: (userId: UUID?) -> UUID,
    ) {
        val shared: UUID = create(null)
        val foreign: UUID = create(user().also { grant(it, ns, PermissionRelation.MEMBER) }.id)

        fun ownOf(owner: User): UUID = create(owner.id)

        fun filter(
            caller: User,
            ids: List<UUID>,
            action: Action,
        ): Set<String> = permissionService.filterVisibleIds(caller.id.toString(), type, ids.map { it.toString() }, action)

        fun listed(
            caller: User,
            action: Action,
        ): Set<String> = permissionService.listEntitiesForUser(caller.id.toString(), type, action).toSet()
    }

    private fun promptRows(ns: Namespace) =
        OverlayRows(ns, EntityType.PROMPT) { userId ->
            promptRepository.save(Prompt(metadata = EntityMetadata(), namespaceId = ns.id, userId = userId, name = "p-${UUID.randomUUID()}", content = listOf("Hi"))).id
        }

    private fun integrationRows(ns: Namespace) =
        OverlayRows(ns, EntityType.INTEGRATION_CONFIG) { userId ->
            integrationConfigRepository
                .save(
                    IntegrationConfig(metadata = EntityMetadata(), namespaceId = ns.id, userId = userId, name = "ic-${UUID.randomUUID()}", integrationType = "JIRA"),
                ).id
        }

    private fun ids(vararg ids: UUID) = ids.map { it.toString() }.toSet()

    private fun assertOverlayRules(rows: OverlayRows) {
        val ns = rows.ns
        val type = rows.type
        val member = user().also { grant(it, ns, PermissionRelation.MEMBER) }
        val maintainer = user().also { grant(it, ns, PermissionRelation.MAINTAINER) }
        val admin = user().also { grant(it, ns, PermissionRelation.ADMIN) }
        val superAdmin = user(isAdmin = true)
        val memberOwn = rows.ownOf(member)
        val maintainerOwn = rows.ownOf(maintainer)

        // hasMaintainerAccessViaNamespace / hasReadAccessViaNamespace: every action, every caller, every row
        val read = setOf(Action.READ)
        val readAndMaintain = setOf(Action.READ, Action.MAINTAIN)
        val everything = Action.entries.toSet()
        val none = emptySet<Action>()
        listOf(
            Triple("member" to member, "shared row" to rows.shared, read),
            Triple("member" to member, "own row" to memberOwn, read),
            Triple("member" to member, "another user's personal row" to rows.foreign, none),
            Triple("maintainer" to maintainer, "shared row" to rows.shared, readAndMaintain),
            Triple("maintainer" to maintainer, "own row" to maintainerOwn, readAndMaintain),
            Triple("maintainer" to maintainer, "another user's personal row" to rows.foreign, none),
            Triple("admin" to admin, "shared row" to rows.shared, everything),
            Triple("admin" to admin, "a member's personal row" to memberOwn, everything),
            Triple("admin" to admin, "a maintainer's personal row" to maintainerOwn, everything),
            Triple("admin" to admin, "another user's personal row" to rows.foreign, everything),
            Triple("super-admin" to superAdmin, "shared row" to rows.shared, everything),
            Triple("super-admin" to superAdmin, "a member's personal row" to memberOwn, everything),
            Triple("super-admin" to superAdmin, "a maintainer's personal row" to maintainerOwn, everything),
            Triple("super-admin" to superAdmin, "another user's personal row" to rows.foreign, everything),
        ).forEach { (caller, row, expected) ->
            withClue("${caller.first} on ${row.first} must hold exactly $expected") {
                actionsOf(caller.second, type, row.second) shouldBe expected
            }
        }

        // filterIdsWhereUserHasAccess / filterIdsWhereUserIsMaintainerOrAdmin
        val all = listOf(rows.shared, memberOwn, maintainerOwn, rows.foreign)
        withClue("filter member") { rows.filter(member, all, Action.READ) shouldBe ids(rows.shared, memberOwn) }
        withClue("filter maintainer READ") { rows.filter(maintainer, all, Action.READ) shouldBe ids(rows.shared, maintainerOwn) }
        withClue("filter maintainer MAINTAIN") { rows.filter(maintainer, all, Action.MAINTAIN) shouldBe ids(rows.shared, maintainerOwn) }
        withClue("filter member MAINTAIN") { rows.filter(member, all, Action.MAINTAIN) shouldBe emptySet() }
        listOf(Action.READ, Action.MAINTAIN, Action.WRITE).forEach { action ->
            withClue("filter admin $action") { rows.filter(admin, all, action) shouldBe all.map { it.toString() }.toSet() }
        }

        // findEntitiesWhereUserHasAccessTransitive / findEntitiesWhereUserIsMaintainerOrAdminTransitive
        withClue("list member") { rows.listed(member, Action.READ) shouldBe ids(rows.shared, memberOwn) }
        withClue("list maintainer READ") { rows.listed(maintainer, Action.READ) shouldBe ids(rows.shared, maintainerOwn) }
        withClue("list maintainer MAINTAIN") { rows.listed(maintainer, Action.MAINTAIN) shouldBe ids(rows.shared, maintainerOwn) }
        withClue("list admin") { rows.listed(admin, Action.READ) shouldBe all.map { it.toString() }.toSet() }
        withClue("list admin MAINTAIN") { rows.listed(admin, Action.MAINTAIN) shouldBe all.map { it.toString() }.toSet() }
    }

    init {
        beforeEach { Neo4jContainerSupport.clearDatabase(driver) }

        // ---------------------------------------------------------------------
        // Exclusive relation: every swap leaves exactly one edge, WATCHES survives
        // ---------------------------------------------------------------------

        withData(
            nameFn = { (from, to) -> "grant swap $from -> $to leaves exactly one edge" },
            PermissionRelation.entries.flatMap { from -> PermissionRelation.entries.map { to -> from to to } },
        ) { (from, to) ->
            val ns = namespace()
            val u = user()
            grant(u, ns, from)
            grant(u, ns, to)
            edges(u, ns) shouldContainExactly listOf(to.name)
        }

        "the WATCHES edge (a favorite namespace) survives every swap" {
            val ns = namespace()
            val u = user()
            grant(u, ns, PermissionRelation.MEMBER)
            favoriteService.setFavorite(u.id.toString(), EntityType.NAMESPACE, ns.id.toString(), true) shouldBe true

            listOf(
                PermissionRelation.MAINTAINER,
                PermissionRelation.ADMIN,
                PermissionRelation.MEMBER,
                PermissionRelation.ADMIN,
                PermissionRelation.MAINTAINER,
            ).forEach { relation ->
                grant(u, ns, relation)
                favoriteService.listFavoriteIds(u.id.toString(), EntityType.NAMESPACE) shouldContain ns.id.toString()
            }
        }

        "the strongest relation wins when a user holds two: ADMIN > MAINTAINER > MEMBER is the declaration order" {
            PermissionRelation.entries shouldContainExactly
                listOf(PermissionRelation.ADMIN, PermissionRelation.MAINTAINER, PermissionRelation.MEMBER)
            val ns = namespace()
            val u = user()
            driver.session().use {
                it.run(
                    "MATCH (u:User {id: \$u}), (n:Namespace {id: \$n}) CREATE (u)-[:MEMBER]->(n), (u)-[:MAINTAINER]->(n)",
                    mapOf("u" to u.id.toString(), "n" to ns.id.toString()),
                ).consume()
            }

            permissionService.listRelationsForUser(u.id.toString(), EntityType.NAMESPACE) shouldBe mapOf(ns.id.toString() to PermissionRelation.MAINTAINER)
            namespacePermissionService.getMembers(ns.id).single { it.id == u.id }.role shouldBe "MAINTAINER"
        }

        "the batch share path swaps among the three relations and revokes them all" {
            val ns = namespace()
            val u = user()

            fun batch(role: PermissionRelation?) = permissionService.applyShareBatch(EntityType.NAMESPACE, ns.id.toString(), listOf(u.id.toString() to role))

            batch(PermissionRelation.MEMBER)
            edges(u, ns) shouldContainExactly listOf("MEMBER")
            batch(PermissionRelation.MAINTAINER)
            edges(u, ns) shouldContainExactly listOf("MAINTAINER")
            batch(PermissionRelation.ADMIN)
            edges(u, ns) shouldContainExactly listOf("ADMIN")
            batch(PermissionRelation.MAINTAINER)
            edges(u, ns) shouldContainExactly listOf("MAINTAINER")
            batch(PermissionRelation.MEMBER)
            edges(u, ns) shouldContainExactly listOf("MEMBER")
            batch(PermissionRelation.MAINTAINER)
            batch(null)
            edges(u, ns).shouldBeEmpty()
        }

        "revokePermission(MAINTAINER) removes the Maintainer edge only" {
            val ns = namespace()
            val maintainer = user()
            val admin = user()
            grant(maintainer, ns, PermissionRelation.MAINTAINER)
            grant(admin, ns, PermissionRelation.ADMIN)

            permissionService.revokePermission(maintainer.id.toString(), EntityType.NAMESPACE, ns.id.toString(), PermissionRelation.MAINTAINER)
            permissionService.revokePermission(admin.id.toString(), EntityType.NAMESPACE, ns.id.toString(), PermissionRelation.MEMBER)

            edges(maintainer, ns).shouldBeEmpty()
            edges(admin, ns) shouldContainExactly listOf("ADMIN")
        }

        // ---------------------------------------------------------------------
        // Backstop: MAINTAINER only on namespaces
        // ---------------------------------------------------------------------

        "granting MAINTAINER on a Case or a UserGroup is a 422 and writes nothing" {
            val ns = namespace()
            val u = user()
            val case = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = ns.id))
            val group = userGroupRepository.save(UserGroup(metadata = EntityMetadata(), namespaceId = ns.id, name = "g"))

            listOf(EntityType.CASE to case.id, EntityType.USER_GROUP to group.id).forEach { (type, id) ->
                shouldThrow<UnprocessableEntityException> {
                    permissionService.grantPermission(u.id.toString(), type, id.toString(), PermissionRelation.MAINTAINER)
                }
                shouldThrow<UnprocessableEntityException> {
                    permissionService.applyShareBatch(type, id.toString(), listOf(u.id.toString() to PermissionRelation.MAINTAINER))
                }
                permissionService.listUsersWithPermission(type, id.toString(), null).shouldBeEmpty()
            }
        }

        // ---------------------------------------------------------------------
        // Listings and thresholds
        // ---------------------------------------------------------------------

        "relation listings return MAINTAINER" {
            val ns = namespace()
            val admin = user()
            val maintainer = user()
            val member = user()
            grant(admin, ns, PermissionRelation.ADMIN)
            grant(maintainer, ns, PermissionRelation.MAINTAINER)
            grant(member, ns, PermissionRelation.MEMBER)
            val nsId = ns.id.toString()

            permissionService.listUsersWithPermission(EntityType.NAMESPACE, nsId, PermissionRelation.MAINTAINER) shouldContainExactly listOf(maintainer.id.toString())
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, nsId, PermissionRelation.ADMIN) shouldContainExactly listOf(admin.id.toString())
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, nsId, PermissionRelation.MEMBER) shouldContainExactly listOf(member.id.toString())
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, nsId, null) shouldContainExactlyInAnyOrder
                listOf(admin, maintainer, member).map { it.id.toString() }
            permissionRepository.listRelationsForUsers(EntityType.NAMESPACE, nsId, listOf(admin, maintainer, member).map { it.id.toString() }) shouldBe
                mapOf(
                    admin.id.toString() to PermissionRelation.ADMIN,
                    maintainer.id.toString() to PermissionRelation.MAINTAINER,
                    member.id.toString() to PermissionRelation.MEMBER,
                )
            permissionService.listRelationsForUser(maintainer.id.toString(), EntityType.NAMESPACE) shouldBe mapOf(nsId to PermissionRelation.MAINTAINER)
        }

        "on a namespace, MAINTAINER passes READ and MAINTAIN and fails WRITE and DELETE; ADMIN passes all; MEMBER READ only" {
            val ns = namespace()
            val admin = user()
            val maintainer = user()
            val member = user()
            grant(admin, ns, PermissionRelation.ADMIN)
            grant(maintainer, ns, PermissionRelation.MAINTAINER)
            grant(member, ns, PermissionRelation.MEMBER)

            Action.entries.map { can(admin, EntityType.NAMESPACE, ns.id, it) } shouldContainExactly Action.entries.map { true }
            Action.entries.map { can(maintainer, EntityType.NAMESPACE, ns.id, it) } shouldContainExactly
                Action.entries.map { it == Action.READ || it == Action.MAINTAIN }
            Action.entries.map { can(member, EntityType.NAMESPACE, ns.id, it) } shouldContainExactly Action.entries.map { it == Action.READ }
        }

        "a Maintainer reaches namespace children transitively: READ and MAINTAIN, not WRITE" {
            val ns = namespace()
            val maintainer = user()
            val member = user()
            grant(maintainer, ns, PermissionRelation.MAINTAINER)
            grant(member, ns, PermissionRelation.MEMBER)
            val config = agent(ns)
            val configId = config.id.toString()

            can(maintainer, EntityType.AGENT_CONFIG, config.id, Action.READ) shouldBe true
            can(maintainer, EntityType.AGENT_CONFIG, config.id, Action.MAINTAIN) shouldBe true
            can(maintainer, EntityType.AGENT_CONFIG, config.id, Action.WRITE) shouldBe false
            can(maintainer, EntityType.AGENT_CONFIG, config.id, Action.DELETE) shouldBe false
            can(member, EntityType.AGENT_CONFIG, config.id, Action.MAINTAIN) shouldBe false

            val maintainerId = maintainer.id.toString()
            permissionService.filterVisibleIds(maintainerId, EntityType.AGENT_CONFIG, listOf(configId), Action.READ) shouldBe setOf(configId)
            permissionService.filterVisibleIds(maintainerId, EntityType.AGENT_CONFIG, listOf(configId), Action.MAINTAIN) shouldBe setOf(configId)
            permissionService.filterVisibleIds(maintainerId, EntityType.AGENT_CONFIG, listOf(configId), Action.WRITE) shouldBe emptySet()
            permissionService.filterVisibleIds(member.id.toString(), EntityType.AGENT_CONFIG, listOf(configId), Action.MAINTAIN) shouldBe emptySet()
        }

        "listEntitiesForUser returns the namespace to a Maintainer for READ and MAINTAIN, not WRITE" {
            val ns = namespace()
            val maintainer = user()
            grant(maintainer, ns, PermissionRelation.MAINTAINER)
            val id = maintainer.id.toString()

            permissionService.listEntitiesForUser(id, EntityType.NAMESPACE, Action.READ) shouldContainExactly listOf(ns.id.toString())
            permissionService.listEntitiesForUser(id, EntityType.NAMESPACE, Action.MAINTAIN) shouldContainExactly listOf(ns.id.toString())
            permissionService.listEntitiesForUser(id, EntityType.NAMESPACE, Action.WRITE).shouldBeEmpty()
        }

        // ---------------------------------------------------------------------
        // Owner-private Cases
        // ---------------------------------------------------------------------

        "a namespace Maintainer has no access to another user's Case, whatever the action" {
            val ns = namespace()
            val maintainer = user()
            val owner = user()
            val admin = user()
            grant(maintainer, ns, PermissionRelation.MAINTAINER)
            grant(owner, ns, PermissionRelation.MEMBER)
            grant(admin, ns, PermissionRelation.ADMIN)
            val case = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = ns.id))
            permissionService.grantPermission(owner.id.toString(), EntityType.CASE, case.id.toString(), PermissionRelation.ADMIN)

            Action.entries.forEach { can(maintainer, EntityType.CASE, case.id, it) shouldBe false }
            Action.entries.forEach { can(admin, EntityType.CASE, case.id, it) shouldBe true }
            val caseId = case.id.toString()
            permissionService.filterVisibleIds(maintainer.id.toString(), EntityType.CASE, listOf(caseId), Action.READ) shouldBe emptySet()
            permissionService.filterVisibleIds(maintainer.id.toString(), EntityType.CASE, listOf(caseId), Action.MAINTAIN) shouldBe emptySet()
            permissionService.listEntitiesForUser(maintainer.id.toString(), EntityType.CASE, Action.READ).shouldBeEmpty()
            caseRepository.findAccessibleByUserInNamespace(maintainer.id, ns.id).shouldBeEmpty()
        }

        "a Maintainer keeps full access to their own Case and sees only that one in the filtered list" {
            val ns = namespace()
            val maintainer = user()
            val other = user()
            grant(maintainer, ns, PermissionRelation.MAINTAINER)
            grant(other, ns, PermissionRelation.MEMBER)
            val mine = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = ns.id))
            val theirs = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = ns.id))
            permissionService.grantPermission(maintainer.id.toString(), EntityType.CASE, mine.id.toString(), PermissionRelation.ADMIN)
            permissionService.grantPermission(other.id.toString(), EntityType.CASE, theirs.id.toString(), PermissionRelation.ADMIN)

            can(maintainer, EntityType.CASE, mine.id, Action.WRITE) shouldBe true
            caseRepository.findAccessibleByUserInNamespace(maintainer.id, ns.id).map { it.id } shouldContainExactly listOf(mine.id)
        }

        "a direct case ADMIN edge satisfies MAINTAIN on a namespace-level case, and a direct MEMBER edge does not" {
            val ns = namespace()
            val owner = user().also { grant(it, ns, PermissionRelation.MEMBER) }
            val reader = user().also { grant(it, ns, PermissionRelation.MEMBER) }
            val case = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = ns.id))
            permissionService.grantPermission(owner.id.toString(), EntityType.CASE, case.id.toString(), PermissionRelation.ADMIN)
            permissionService.grantPermission(reader.id.toString(), EntityType.CASE, case.id.toString(), PermissionRelation.MEMBER)

            can(owner, EntityType.CASE, case.id, Action.MAINTAIN) shouldBe true
            can(reader, EntityType.CASE, case.id, Action.MAINTAIN) shouldBe false
        }

        "a direct case ADMIN edge satisfies MAINTAIN on a project case only while the user keeps a relation on the project" {
            val ns = namespace()
            val project = projectRepository.save(Project(namespaceId = ns.id, name = "project-${UUID.randomUUID()}"))
            val owner = user().also { grant(it, ns, PermissionRelation.MEMBER) }
            val case = caseRepository.save(Case(metadata = EntityMetadata(), namespaceId = ns.id, projectId = project.id))
            permissionService.grantPermission(owner.id.toString(), EntityType.PROJECT, project.id.toString(), PermissionRelation.MEMBER)
            permissionService.grantPermission(owner.id.toString(), EntityType.CASE, case.id.toString(), PermissionRelation.ADMIN)
            can(owner, EntityType.CASE, case.id, Action.MAINTAIN) shouldBe true

            permissionService.revokePermission(owner.id.toString(), EntityType.PROJECT, project.id.toString(), PermissionRelation.MEMBER)

            can(owner, EntityType.CASE, case.id, Action.MAINTAIN) shouldBe false
        }

        // ---------------------------------------------------------------------
        // Namespace-edge read queries: a Maintainer reads what a Member reads
        // ---------------------------------------------------------------------

        "a Maintainer receives the agents deployed on the namespace, not those of an unrelated namespace" {
            val ns = namespace()
            val elsewhere = namespace()
            val maintainer = user()
            grant(maintainer, ns, PermissionRelation.MAINTAINER)
            val deployed = agent(ns)
            val notDeployed = agent(ns)
            val foreign = agent(elsewhere)
            namespaceRepository.deployAgents(ns.id, listOf(deployed.id))
            namespaceRepository.deployAgents(elsewhere.id, listOf(foreign.id))

            val result = agentConfigRepository.findDeployedByNamespaceIdAndUserIdAndName(ns.id, maintainer.id, null).map { it.id }

            result shouldContain deployed.id
            result shouldNotContain notDeployed.id
            result shouldNotContain foreign.id
        }

        // ---------------------------------------------------------------------
        // Personal "user x namespace" overlays are not reachable through a non-admin namespace edge
        // ---------------------------------------------------------------------

        "a personal Prompt is reached through the namespace edge by its owner and namespace admins only, not by another Member or Maintainer" {
            assertOverlayRules(promptRows(namespace()))
        }

        "the overlay rule is generic by label: a personal IntegrationConfig follows the same rule" {
            assertOverlayRules(integrationRows(namespace()))
        }

        "a node without a userId property (AgentConfig) is still reached by a Member and a Maintainer" {
            val ns = namespace()
            val member = user().also { grant(it, ns, PermissionRelation.MEMBER) }
            val maintainer = user().also { grant(it, ns, PermissionRelation.MAINTAINER) }
            val config = agent(ns)
            val id = config.id.toString()

            withClue("member on an AgentConfig") {
                actionsOf(member, EntityType.AGENT_CONFIG, config.id) shouldBe setOf(Action.READ)
            }
            withClue("maintainer on an AgentConfig") {
                actionsOf(maintainer, EntityType.AGENT_CONFIG, config.id) shouldBe setOf(Action.READ, Action.MAINTAIN)
            }
            permissionService.filterVisibleIds(member.id.toString(), EntityType.AGENT_CONFIG, listOf(id), Action.READ) shouldBe setOf(id)
            permissionService.filterVisibleIds(maintainer.id.toString(), EntityType.AGENT_CONFIG, listOf(id), Action.MAINTAIN) shouldBe setOf(id)
            permissionService.listEntitiesForUser(member.id.toString(), EntityType.AGENT_CONFIG, Action.READ) shouldContainExactly listOf(id)
            permissionService.listEntitiesForUser(maintainer.id.toString(), EntityType.AGENT_CONFIG, Action.MAINTAIN) shouldContainExactly listOf(id)
        }

        // ---------------------------------------------------------------------
        // Membership PATCH chain
        // ---------------------------------------------------------------------

        "PATCH chain Member -> Maintainer -> Admin -> revoke leaves exactly one relation, then none, keeping the favorite" {
            val ns = namespace()
            val keeper = user()
            val u = user()
            grant(keeper, ns, PermissionRelation.ADMIN)
            grant(u, ns, PermissionRelation.MEMBER)
            favoriteService.setFavorite(u.id.toString(), EntityType.NAMESPACE, ns.id.toString(), true)

            fun patch(role: String?) = namespacePermissionService.updateMembers(ns.id, listOf(UserMembershipRole(u.id, role)), callerIsSuperAdmin = false)

            patch("MAINTAINER").first { it.id == u.id }.role shouldBe "MAINTAINER"
            edges(u, ns) shouldContainExactly listOf("MAINTAINER")
            patch("ADMIN").first { it.id == u.id }.role shouldBe "ADMIN"
            edges(u, ns) shouldContainExactly listOf("ADMIN")
            favoriteService.listFavoriteIds(u.id.toString(), EntityType.NAMESPACE) shouldContain ns.id.toString()
            patch(null).none { it.id == u.id } shouldBe true
            edges(u, ns).shouldBeEmpty()
        }

        "the members listing reports each user's real relation: ADMIN, MAINTAINER, MEMBER" {
            val ns = namespace()
            val admin = user()
            val maintainer = user()
            val member = user()
            grant(admin, ns, PermissionRelation.ADMIN)
            grant(maintainer, ns, PermissionRelation.MAINTAINER)
            grant(member, ns, PermissionRelation.MEMBER)

            namespacePermissionService.getMembers(ns.id).associate { it.id to it.role } shouldBe
                mapOf(admin.id to "ADMIN", maintainer.id to "MAINTAINER", member.id to "MEMBER")
        }

        // External sync: every cell of the (current role, requested role) table.
        val member = PermissionRelation.MEMBER
        val maintainer = PermissionRelation.MAINTAINER
        val admin = PermissionRelation.ADMIN
        withData(
            nameFn = { (current, requested, result) -> "sync: current=$current requested=$requested gives $result" },
            listOf(
                Triple<PermissionRelation?, String?, PermissionRelation?>(null, null, null),
                Triple(member, null, null),
                Triple(maintainer, null, null),
                Triple(admin, null, null),
                Triple(null, "MEMBER", member),
                Triple(member, "MEMBER", member),
                Triple(maintainer, "MEMBER", maintainer),
                Triple(admin, "MEMBER", member),
                Triple(null, "MAINTAINER", maintainer),
                Triple(member, "MAINTAINER", maintainer),
                Triple(maintainer, "MAINTAINER", maintainer),
                Triple(admin, "MAINTAINER", maintainer),
                Triple(null, "ADMIN", admin),
                Triple(member, "ADMIN", admin),
                Triple(maintainer, "ADMIN", admin),
                Triple(admin, "ADMIN", admin),
            ),
        ) { (current, requested, result) ->
            val ns = namespace()
            val u = user()
            current?.let { grant(u, ns, it) }
            val entries = requested?.let { listOf(NamespaceRoleEntry(ns.externalId!!, it)) }.orEmpty()

            namespacePermissionService.syncUserRoles(SyncUserRolesRequest(u.externalId, entries))

            edges(u, ns) shouldBe listOfNotNull(result?.name)
        }

        "offboarding leaves none of the three relations" {
            val ns = namespace()
            PermissionRelation.entries.forEach { relation ->
                val u = user()
                grant(u, ns, relation)

                offboardingService.revokeNamespaceAccess(u.id, ns.id)

                edges(u, ns).shouldBeEmpty()
            }
        }

        // ---------------------------------------------------------------------
        // Users listing of a namespace
        // ---------------------------------------------------------------------

        "the users of a namespace are its Admins, Maintainers and Members, once each, and nobody else" {
            val ns = namespace()
            val other = namespace()
            val admin = user().also { grant(it, ns, PermissionRelation.ADMIN) }
            val maintainer = user().also { grant(it, ns, PermissionRelation.MAINTAINER) }
            val member = user().also { grant(it, ns, PermissionRelation.MEMBER) }
            user().also { grant(it, other, PermissionRelation.MAINTAINER) }
            user()
            val filters = UsersListFilters(namespaceId = ns.id)

            userRepository.findPage(filters, null, 50).map { it.id } shouldContainExactlyInAnyOrder listOf(admin.id, maintainer.id, member.id)
            userRepository.countMatching(filters) shouldBe 3L
        }

        // ---------------------------------------------------------------------
        // Config agent diagnosis
        // ---------------------------------------------------------------------

        "ConfigNamespaceDiagnosis reports the role from the relation: MAINTAINER, never ADMIN or MEMBER by READ/WRITE sets" {
            val ns = namespace()
            val maintainer = user()
            val admin = user()
            val member = user()
            val superAdmin = user(isAdmin = true)
            val stranger = user()
            grant(maintainer, ns, PermissionRelation.MAINTAINER)
            grant(admin, ns, PermissionRelation.ADMIN)
            grant(member, ns, PermissionRelation.MEMBER)

            fun role(u: User) = diagnosis.capabilities(u.id, ns.id)["namespaceRole"]

            role(maintainer) shouldBe NamespaceRole.MAINTAINER
            role(admin) shouldBe NamespaceRole.ADMIN
            role(member) shouldBe NamespaceRole.MEMBER
            role(superAdmin) shouldBe NamespaceRole.ADMIN
            role(stranger) shouldBe NamespaceRole.NONE
        }
    }
}
