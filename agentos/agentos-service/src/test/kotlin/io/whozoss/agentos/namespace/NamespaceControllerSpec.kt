package io.whozoss.agentos.namespace

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.Runs
import io.mockk.clearAllMocks
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.FavoriteService
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.namespace.AdminCaseListing
import io.whozoss.agentos.sdk.api.namespace.NamespaceDto
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.util.UUID

/**
 * Unit tests for [NamespaceController].
 *
 * Authorization is now declarative (`@PreAuthorize`) and only fires through Spring AOP.
 * Pure unit tests bypass the proxy, so authorization paths are NOT exercised here —
 * they are covered by [io.whozoss.agentos.security.declarative.MethodSecurityIntegrationSpec].
 *
 * What this spec covers:
 * - Mapping (toResource / toDomain, blank-configPath normalisation)
 * - `listAll` permission-filtered listing ( — branches on `User.isAdmin`,
 *   delegates to `NamespaceService.findIdsVisibleTo` to avoid N+1)
 * - `create` auto-grants ADMIN to the creator
 * - `delete` cascade-revokes ADMIN/MEMBER relations before service.delete
 * - `update` 404-on-missing path
 */
class NamespaceControllerSpec : StringSpec({
    val namespaceService = mockk<NamespaceService>()
    val userService = mockk<UserService>()
    val permissionService = mockk<PermissionService>()
    val favoriteService = mockk<FavoriteService>()
    val controller = NamespaceController(namespaceService, userService, permissionService, favoriteService)

    val superAdminId = UUID.randomUUID()
    val superAdmin = User(
        metadata = EntityMetadata(id = superAdminId),
        externalId = "super@example.com",
        email = "super@example.com",
        isAdmin = true,
    )
    val regularUserId = UUID.randomUUID()
    val regularUser = User(
        metadata = EntityMetadata(id = regularUserId),
        externalId = "user@example.com",
        email = "user@example.com",
        isAdmin = false,
    )

    fun ns(
        id: UUID = UUID.randomUUID(),
        name: String = "engineering",
        description: String? = null,
        configPath: String? = null,
        externalId: String? = null,
    ) = Namespace(
        metadata = EntityMetadata(id = id),
        name = name,
        description = description,
        configPath = configPath,
        externalId = externalId,
    )

    fun resource(
        id: UUID? = UUID.randomUUID(),
        name: String = "engineering",
        description: String? = null,
        configPath: String? = null,
        externalId: String? = null,
        defaultAgentName: String? = null,
    ) = NamespaceDto(
        id = id,
        name = name,
        description = description,
        configPath = configPath,
        externalId = externalId,
        defaultAgentName = defaultAgentName,
    )

    beforeTest {
        clearAllMocks()
        every { namespaceService.resolveAdminCaseListing(any<Namespace>()) } returns AdminCaseListing.OWN
        every { favoriteService.listFavoriteIds(any(), any()) } returns emptySet()
        every { favoriteService.replaceFavorite(any(), any(), any()) } returns true
        every { favoriteService.replaceFavoriteIfUnchanged(any(), any(), any(), any()) } returns true
    }

    // -------------------------------------------------------------------------
    // Mapping
    // -------------------------------------------------------------------------

    "toDto maps all fields including configPath" {
        val id = UUID.randomUUID()
        ns(id = id, name = "coday", description = "Coday project", configPath = "/opt/coday").toDto() shouldBe
            NamespaceDto(id = id, name = "coday", description = "Coday project", configPath = "/opt/coday")
    }

    "toDto preserves null configPath" {
        ns(configPath = null).toDto().configPath shouldBe null
    }

    "toDto exposes maxToolRounds, null when the namespace sets none" {
        ns().copy(maxToolRounds = 250).toDto().maxToolRounds shouldBe 250
        ns().toDto().maxToolRounds shouldBe null
    }

    "toDto exposes the adminCaseListing override as is, null to inherit" {
        AdminCaseListing.entries.forEach { value ->
            ns().copy(adminCaseListing = value).toDto().adminCaseListing shouldBe value
        }
        ns().toDto().adminCaseListing shouldBe null
    }

    // -------------------------------------------------------------------------
    // listByExternalIds
    // -------------------------------------------------------------------------

    "listByExternalIds returns empty list immediately when input is empty" {
        controller.listByExternalIds(emptyList()) shouldBe emptyList()
    }

    "listByExternalIds returns all matches for a super-admin caller" {
        val ns1 = ns(externalId = "fed-1")
        val ns2 = ns(externalId = "fed-2")
        every { namespaceService.findByExternalIds(listOf("fed-1", "fed-2")) } returns listOf(ns1, ns2)
        every { userService.getCurrentUser() } returns superAdmin

        val result = controller.listByExternalIds(listOf("fed-1", "fed-2"))

        result.map { it.externalId } shouldBe listOf("fed-1", "fed-2")
    }

    "listByExternalIds filters to readable namespaces for a regular user" {
        val readable = ns(externalId = "fed-readable")
        val forbidden = ns(externalId = "fed-forbidden")
        every { namespaceService.findByExternalIds(listOf("fed-readable", "fed-forbidden")) } returns listOf(readable, forbidden)
        every { userService.getCurrentUser() } returns regularUser
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.READ) } returns listOf(readable.id)

        val result = controller.listByExternalIds(listOf("fed-readable", "fed-forbidden"))

        result.map { it.externalId } shouldBe listOf("fed-readable")
    }

    "listByExternalIds returns empty list when regular user has no readable namespaces" {
        val ns1 = ns(externalId = "fed-1")
        every { namespaceService.findByExternalIds(listOf("fed-1")) } returns listOf(ns1)
        every { userService.getCurrentUser() } returns regularUser
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.READ) } returns emptyList()

        controller.listByExternalIds(listOf("fed-1")) shouldBe emptyList()
    }

    "listByExternalIds silently omits external ids that match no namespace" {
        every { namespaceService.findByExternalIds(listOf("fed-ghost")) } returns emptyList()
        every { userService.getCurrentUser() } returns superAdmin

        controller.listByExternalIds(listOf("fed-ghost")) shouldBe emptyList()
    }

    // -------------------------------------------------------------------------
    // listAll — permission-filtered
    // -------------------------------------------------------------------------

    "listAll returns all namespaces with role=SUPER-ADMIN for a super-admin caller" {
        val n1 = ns(name = "a")
        val n2 = ns(name = "b")
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.findAll() } returns listOf(n1, n2)

        val result = controller.listAll()

        result.map { it.role } shouldBe listOf("SUPER-ADMIN", "SUPER-ADMIN")
    }

    "listAll carries the resolved adminCaseListing of each namespace, not the raw override" {
        val switch = ns(name = "switch")
        val all = ns(name = "all")
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.findAll() } returns listOf(switch, all)
        every { namespaceService.resolveAdminCaseListing(switch) } returns AdminCaseListing.SWITCH
        every { namespaceService.resolveAdminCaseListing(all) } returns AdminCaseListing.ALL

        controller.listAll().associate { it.id to it.adminCaseListingEffective } shouldBe
            mapOf(switch.id to AdminCaseListing.SWITCH, all.id to AdminCaseListing.ALL)
    }

    "listAll carries the resolved adminCaseListing for a regular user too" {
        val member = ns(name = "member-ns")
        every { userService.getCurrentUser() } returns regularUser
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.READ) } returns listOf(member.id)
        every { namespaceService.findByIds(listOf(member.id)) } returns listOf(member)
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.WRITE) } returns emptyList()
        every { namespaceService.resolveAdminCaseListing(member) } returns AdminCaseListing.SWITCH

        controller.listAll().single().adminCaseListingEffective shouldBe AdminCaseListing.SWITCH
    }

    "listAll returns empty list for a regular user with no permissions" {
        every { userService.getCurrentUser() } returns regularUser
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.READ) } returns emptyList()

        controller.listAll() shouldBe emptyList()
    }

    "listAll assigns role=ADMIN for namespaces in the WRITE set, role=MEMBER otherwise" {
        val adminNs = ns(name = "admin-ns")
        val memberNs = ns(name = "member-ns")
        every { userService.getCurrentUser() } returns regularUser
        every {
            namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.READ)
        } returns listOf(adminNs.id, memberNs.id)
        every { namespaceService.findByIds(listOf(adminNs.id, memberNs.id)) } returns listOf(adminNs, memberNs)
        every {
            namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.WRITE)
        } returns listOf(adminNs.id)

        val result = controller.listAll().associate { it.id to it.role }

        result[adminNs.id] shouldBe "ADMIN"
        result[memberNs.id] shouldBe "MEMBER"
    }

    // -------------------------------------------------------------------------
    // listAll — caller-relative flags (favorite, personal)
    // -------------------------------------------------------------------------

    "listAll flags as favorite exactly the stored favorite, for a super-admin, without any write" {
        val starred = ns(name = "starred")
        val other = ns(name = "other")
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.findAll() } returns listOf(starred, other)
        every { favoriteService.listFavoriteIds(superAdminId.toString(), EntityType.NAMESPACE) } returns setOf(starred.id.toString())

        controller.listAll().associate { it.id to it.favorite } shouldBe mapOf(starred.id to true, other.id to false)

        verify(exactly = 0) { favoriteService.replaceFavoriteIfUnchanged(any(), any(), any(), any()) }
    }

    "listAll flags as favorite exactly the stored favorite, for a regular user, without any write" {
        val starred = ns(name = "starred")
        val other = ns(name = "other")
        every { userService.getCurrentUser() } returns regularUser
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.READ) } returns listOf(starred.id, other.id)
        every { namespaceService.findByIds(listOf(starred.id, other.id)) } returns listOf(starred, other)
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.WRITE) } returns emptyList()
        every { favoriteService.listFavoriteIds(regularUserId.toString(), EntityType.NAMESPACE) } returns setOf(starred.id.toString())

        controller.listAll().associate { it.id to it.favorite } shouldBe mapOf(starred.id to true, other.id to false)

        verify(exactly = 0) { favoriteService.replaceFavoriteIfUnchanged(any(), any(), any(), any()) }
    }

    "listAll makes the personal namespace the favorite when nothing is stored, and persists it" {
        val personal = ns(name = "zzz-personal", externalId = "user:user@example.com")
        val shared = ns(name = "aaa-shared")
        every { userService.getCurrentUser() } returns regularUser
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.READ) } returns listOf(shared.id, personal.id)
        every { namespaceService.findByIds(listOf(shared.id, personal.id)) } returns listOf(shared, personal)
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.WRITE) } returns emptyList()

        controller.listAll().associate { it.id to it.favorite } shouldBe mapOf(shared.id to false, personal.id to true)

        verify(exactly = 1) {
            favoriteService.replaceFavoriteIfUnchanged(regularUserId.toString(), EntityType.NAMESPACE, personal.id.toString(), emptySet())
        }
    }

    "listAll makes the first namespace by name, case-insensitively, the favorite when there is no personal one" {
        val bravo = ns(name = "bravo")
        val alpha = ns(name = "Alpha")
        val charlie = ns(name = "charlie")
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.findAll() } returns listOf(bravo, alpha, charlie)

        controller.listAll().associate { it.id to it.favorite } shouldBe
            mapOf(bravo.id to false, alpha.id to true, charlie.id to false)

        verify(exactly = 1) {
            favoriteService.replaceFavoriteIfUnchanged(superAdminId.toString(), EntityType.NAMESPACE, alpha.id.toString(), emptySet())
        }
    }

    "listAll keeps the response order and elects the first of the list when the stored favorite is not visible" {
        val b = ns(name = "b")
        val a = ns(name = "a")
        val gone = UUID.randomUUID().toString()
        every { userService.getCurrentUser() } returns regularUser
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.READ) } returns listOf(b.id, a.id)
        every { namespaceService.findByIds(listOf(b.id, a.id)) } returns listOf(b, a)
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.WRITE) } returns emptyList()
        every { favoriteService.listFavoriteIds(regularUserId.toString(), EntityType.NAMESPACE) } returns setOf(gone)

        val result = controller.listAll()

        result.map { it.id } shouldBe listOf(b.id, a.id)
        result.filter { it.favorite }.map { it.id } shouldBe listOf(a.id)
        verify(exactly = 1) {
            favoriteService.replaceFavoriteIfUnchanged(regularUserId.toString(), EntityType.NAMESPACE, a.id.toString(), setOf(gone))
        }
    }

    "listAll keeps the first stored favorite in list order when several legacy ones are stored" {
        val a = ns(name = "a")
        val b = ns(name = "b")
        val c = ns(name = "c")
        val stored = setOf(c.id.toString(), b.id.toString())
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.findAll() } returns listOf(c, b, a)
        every { favoriteService.listFavoriteIds(superAdminId.toString(), EntityType.NAMESPACE) } returns stored

        controller.listAll().filter { it.favorite }.map { it.id } shouldBe listOf(b.id)

        verify(exactly = 1) {
            favoriteService.replaceFavoriteIfUnchanged(superAdminId.toString(), EntityType.NAMESPACE, b.id.toString(), stored)
        }
    }

    "listAll uses the stored favorite when the repair lost against a concurrent choice" {
        val a = ns(name = "a")
        val b = ns(name = "b")
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.findAll() } returns listOf(a, b)
        every { favoriteService.replaceFavoriteIfUnchanged(any(), any(), any(), any()) } returns false
        every { favoriteService.listFavoriteIds(superAdminId.toString(), EntityType.NAMESPACE) } returnsMany
            listOf(emptySet(), setOf(b.id.toString()))

        controller.listAll().associate { it.id to it.favorite } shouldBe mapOf(a.id to false, b.id to true)

        verify(exactly = 1) { favoriteService.replaceFavoriteIfUnchanged(any(), any(), any(), any()) }
    }

    "listAll still answers with the resolved favorite when persisting it fails" {
        val a = ns(name = "a")
        val b = ns(name = "b")
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.findAll() } returns listOf(b, a)
        every { favoriteService.replaceFavoriteIfUnchanged(any(), any(), any(), any()) } throws IllegalStateException("db down")

        controller.listAll().associate { it.id to it.favorite } shouldBe mapOf(b.id to false, a.id to true)
    }

    "listAll flags no favorite and writes nothing for an empty list" {
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.findAll() } returns emptyList()

        controller.listAll() shouldBe emptyList()

        verify(exactly = 0) { favoriteService.replaceFavoriteIfUnchanged(any(), any(), any(), any()) }
    }

    "listAll flags as personal only the caller's own personal namespace, not another user's seen by a super-admin" {
        val mine = ns(name = "super", externalId = "user:super@example.com")
        val theirs = ns(name = "user", externalId = "user:user@example.com")
        val plain = ns(name = "plain")
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.findAll() } returns listOf(mine, theirs, plain)

        controller.listAll().associate { it.id to it.personal } shouldBe
            mapOf(mine.id to true, theirs.id to false, plain.id to false)
    }

    "listAll flags as personal the caller's own personal namespace for a regular user" {
        val mine = ns(name = "user", externalId = "user:user@example.com")
        val shared = ns(name = "shared", externalId = "fed-shared")
        every { userService.getCurrentUser() } returns regularUser
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.READ) } returns listOf(mine.id, shared.id)
        every { namespaceService.findByIds(listOf(mine.id, shared.id)) } returns listOf(mine, shared)
        every { namespaceService.findIdsVisibleTo(regularUserId.toString(), Action.WRITE) } returns listOf(mine.id)

        controller.listAll().associate { it.id to it.personal } shouldBe mapOf(mine.id to true, shared.id to false)
    }

    "listAll makes a lone namespace the favorite, without flagging it personal when it is not" {
        val plain = ns(name = "plain")
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.findAll() } returns listOf(plain)

        val item = controller.listAll().single()

        item.favorite shouldBe true
        item.personal shouldBe false
    }

    // -------------------------------------------------------------------------
    // starNamespace / unstarNamespace
    // -------------------------------------------------------------------------

    "starNamespace makes the namespace the caller's favorite" {
        val id = UUID.randomUUID()
        every { userService.getCurrentUser() } returns regularUser

        controller.starNamespace(id)

        verify(exactly = 1) { favoriteService.replaceFavorite(regularUserId.toString(), EntityType.NAMESPACE, id.toString()) }
    }

    "starNamespace answers 404 when the favorite store finds no such namespace" {
        val id = UUID.randomUUID()
        every { userService.getCurrentUser() } returns regularUser
        every { favoriteService.replaceFavorite(any(), any(), any()) } returns false

        shouldThrow<ResourceNotFoundException> { controller.starNamespace(id) }
    }

    "unstarNamespace is refused with a conflict and writes nothing" {
        val id = UUID.randomUUID()
        every { userService.getCurrentUser() } returns regularUser

        shouldThrow<ConflictException> { controller.unstarNamespace(id) }

        verify(exactly = 0) { favoriteService.setFavorite(any(), any(), any(), any()) }
        verify(exactly = 0) { favoriteService.replaceFavorite(any(), any(), any()) }
        verify(exactly = 0) { favoriteService.replaceFavoriteIfUnchanged(any(), any(), any(), any()) }
    }

    // -------------------------------------------------------------------------
    // create — auto-grant ADMIN
    // -------------------------------------------------------------------------

    "create auto-grants ADMIN on the new namespace to the creator" {
        val r = resource(id = null, name = "new-namespace")
        val savedEntity = ns(name = "new-namespace")
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.create(any()) } returns savedEntity
        every { permissionService.grantPermission(any(), any(), any(), any()) } just Runs

        controller.create(r).id shouldBe savedEntity.id

        verify(exactly = 1) {
            permissionService.grantPermission(
                superAdminId.toString(), EntityType.NAMESPACE, savedEntity.id.toString(), PermissionRelation.ADMIN,
            )
        }
    }

    "create still succeeds when auto-grant ADMIN fails (logs warning, no rollback)" {
        val r = resource(id = null, name = "new-namespace")
        val savedEntity = ns(name = "new-namespace")
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.create(any()) } returns savedEntity
        every {
            permissionService.grantPermission(any(), any(), any(), any())
        } throws RuntimeException("transient Neo4j failure")

        controller.create(r).id shouldBe savedEntity.id
        verify(exactly = 1) { namespaceService.create(any()) }
    }

    // -------------------------------------------------------------------------
    // update — 404-on-missing path + toDomainForUpdate mapping
    // -------------------------------------------------------------------------

    "update throws 404 when namespace not found" {
        val id = UUID.randomUUID()
        every { namespaceService.findById(id) } returns null

        shouldThrow<ResourceNotFoundException> { controller.update(id, resource(id = id)) }
    }

    "update preserves externalId from existing namespace regardless of resource value" {
        val existingExternalId = "fed-original"
        val existing = ns(externalId = existingExternalId)
        val r = resource(id = existing.id, externalId = "fed-attacker-supplied")
        every { namespaceService.findById(existing.id) } returns existing
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.update(any()) } answers {
            val saved = firstArg<Namespace>()
            saved.externalId shouldBe existingExternalId
            saved
        }

        controller.update(existing.id, r)

        verify(exactly = 1) { namespaceService.update(match { it.externalId == existingExternalId }) }
    }

    "update carries defaultAgentName from resource into the saved entity" {
        val existing = ns()
        val r = resource(id = existing.id, defaultAgentName = "my-agent")
        every { namespaceService.findById(existing.id) } returns existing
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.update(any()) } answers { firstArg() }

        controller.update(existing.id, r)

        verify(exactly = 1) { namespaceService.update(match { it.defaultAgentName == "my-agent" }) }
    }

    "update carries maxToolRounds from resource into the saved entity" {
        val existing = ns()
        val r = resource(id = existing.id).copy(maxToolRounds = 250)
        every { namespaceService.findById(existing.id) } returns existing
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.update(any()) } answers { firstArg() }

        controller.update(existing.id, r).maxToolRounds shouldBe 250

        verify(exactly = 1) { namespaceService.update(match { it.maxToolRounds == 250 }) }
    }

    "update clears maxToolRounds when resource sends null" {
        val existing = ns().copy(maxToolRounds = 250)
        val r = resource(id = existing.id).copy(maxToolRounds = null)
        every { namespaceService.findById(existing.id) } returns existing
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.update(any()) } answers { firstArg() }

        controller.update(existing.id, r)

        verify(exactly = 1) { namespaceService.update(match { it.maxToolRounds == null }) }
    }

    "update carries adminCaseListing from resource into the saved entity" {
        val existing = ns()
        val r = resource(id = existing.id).copy(adminCaseListing = AdminCaseListing.SWITCH)
        every { namespaceService.findById(existing.id) } returns existing
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.update(any()) } answers { firstArg() }

        controller.update(existing.id, r).adminCaseListing shouldBe AdminCaseListing.SWITCH

        verify(exactly = 1) { namespaceService.update(match { it.adminCaseListing == AdminCaseListing.SWITCH }) }
    }

    "update replaces an existing adminCaseListing with another value" {
        val existing = ns().copy(adminCaseListing = AdminCaseListing.ALL)
        val r = resource(id = existing.id).copy(adminCaseListing = AdminCaseListing.OWN)
        every { namespaceService.findById(existing.id) } returns existing
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.update(any()) } answers { firstArg() }

        controller.update(existing.id, r)

        verify(exactly = 1) { namespaceService.update(match { it.adminCaseListing == AdminCaseListing.OWN }) }
    }

    "update clears adminCaseListing when resource sends null" {
        val existing = ns().copy(adminCaseListing = AdminCaseListing.ALL)
        val r = resource(id = existing.id).copy(adminCaseListing = null)
        every { namespaceService.findById(existing.id) } returns existing
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.update(any()) } answers { firstArg() }

        controller.update(existing.id, r)

        verify(exactly = 1) { namespaceService.update(match { it.adminCaseListing == null }) }
    }

    "update does not need super-admin rights to set adminCaseListing (unlike sharedExchangePath)" {
        val existing = ns()
        val r = resource(id = existing.id).copy(adminCaseListing = AdminCaseListing.ALL)
        every { namespaceService.findById(existing.id) } returns existing
        every { userService.getCurrentUser() } returns regularUser
        every { namespaceService.update(any()) } answers { firstArg() }

        controller.update(existing.id, r).adminCaseListing shouldBe AdminCaseListing.ALL
    }

    "create carries adminCaseListing from resource into the saved entity" {
        val r = resource(id = null, name = "with-listing").copy(adminCaseListing = AdminCaseListing.SWITCH)
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.create(any()) } answers { firstArg() }
        every { permissionService.grantPermission(any(), any(), any(), any()) } just Runs

        controller.create(r).adminCaseListing shouldBe AdminCaseListing.SWITCH

        verify(exactly = 1) { namespaceService.create(match { it.adminCaseListing == AdminCaseListing.SWITCH }) }
    }

    "update clears defaultAgentName when resource sends null" {
        val existing = ns().copy(defaultAgentName = "old-agent")
        val r = resource(id = existing.id, defaultAgentName = null)
        every { namespaceService.findById(existing.id) } returns existing
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.update(any()) } answers { firstArg() }

        controller.update(existing.id, r)

        verify(exactly = 1) { namespaceService.update(match { it.defaultAgentName == null }) }
    }

    // -------------------------------------------------------------------------
    // delete — cascade revoke
    // -------------------------------------------------------------------------

    "delete cascade-revokes ADMIN and MEMBER relations BEFORE service.delete" {
        val entity = ns()
        val userA = UUID.randomUUID().toString()
        val userB = UUID.randomUUID().toString()
        every { namespaceService.findById(entity.id) } returns entity
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.delete(entity.id) } returns true
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, entity.id.toString(), null)
        } returns listOf(userA, userB)
        every { permissionService.revokePermission(any(), any(), any(), any()) } just Runs

        controller.delete(entity.id)

        verify(exactly = 1) { namespaceService.delete(entity.id) }
        listOf(userA, userB).forEach { uid ->
            verify(exactly = 1) {
                permissionService.revokePermission(uid, EntityType.NAMESPACE, entity.id.toString(), PermissionRelation.ADMIN)
            }
            verify(exactly = 1) {
                permissionService.revokePermission(uid, EntityType.NAMESPACE, entity.id.toString(), PermissionRelation.MEMBER)
            }
        }
    }

    "delete dedups affected users (cascade loops each user only once)" {
        val entity = ns()
        val userA = UUID.randomUUID().toString()
        every { namespaceService.findById(entity.id) } returns entity
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.delete(entity.id) } returns true
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, entity.id.toString(), null)
        } returns listOf(userA, userA)
        every { permissionService.revokePermission(any(), any(), any(), any()) } just Runs

        controller.delete(entity.id)

        verify(exactly = 1) {
            permissionService.revokePermission(userA, EntityType.NAMESPACE, entity.id.toString(), PermissionRelation.ADMIN)
        }
        verify(exactly = 1) {
            permissionService.revokePermission(userA, EntityType.NAMESPACE, entity.id.toString(), PermissionRelation.MEMBER)
        }
    }

    "delete throws 404 when namespace not found" {
        val id = UUID.randomUUID()
        every { namespaceService.findById(id) } returns null

        shouldThrow<ResourceNotFoundException> { controller.delete(id) }
        verify(exactly = 0) { permissionService.revokePermission(any(), any(), any(), any()) }
    }

    "delete re-raises when listUsersWithPermission fails (no orphan relations)" {
        val entity = ns()
        every { namespaceService.findById(entity.id) } returns entity
        every { userService.getCurrentUser() } returns superAdmin
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, entity.id.toString(), null)
        } throws RuntimeException("neo4j down")

        shouldThrow<RuntimeException> { controller.delete(entity.id) }

        verify(exactly = 0) { namespaceService.delete(any()) }
        verify(exactly = 0) { permissionService.revokePermission(any(), any(), any(), any()) }
    }

    "delete continues cascade when an individual revoke fails" {
        val entity = ns()
        val userA = UUID.randomUUID().toString()
        val userB = UUID.randomUUID().toString()
        every { namespaceService.findById(entity.id) } returns entity
        every { userService.getCurrentUser() } returns superAdmin
        every { namespaceService.delete(entity.id) } returns true
        every {
            permissionService.listUsersWithPermission(EntityType.NAMESPACE, entity.id.toString(), null)
        } returns listOf(userA, userB)
        every {
            permissionService.revokePermission(userA, EntityType.NAMESPACE, entity.id.toString(), PermissionRelation.ADMIN)
        } throws RuntimeException("transient")
        every {
            permissionService.revokePermission(userA, EntityType.NAMESPACE, entity.id.toString(), PermissionRelation.MEMBER)
        } just Runs
        every {
            permissionService.revokePermission(userB, EntityType.NAMESPACE, entity.id.toString(), PermissionRelation.ADMIN)
        } just Runs
        every {
            permissionService.revokePermission(userB, EntityType.NAMESPACE, entity.id.toString(), PermissionRelation.MEMBER)
        } just Runs

        controller.delete(entity.id)

        verify(exactly = 1) {
            permissionService.revokePermission(userB, EntityType.NAMESPACE, entity.id.toString(), PermissionRelation.ADMIN)
        }
        verify(exactly = 1) {
            permissionService.revokePermission(userB, EntityType.NAMESPACE, entity.id.toString(), PermissionRelation.MEMBER)
        }
    }
})
