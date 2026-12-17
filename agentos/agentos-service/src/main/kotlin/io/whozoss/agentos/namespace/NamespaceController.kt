package io.whozoss.agentos.namespace

import io.whozoss.agentos.entity.EntityCrudDelegate
import io.whozoss.agentos.entity.GetByIdsRequest
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.FavoriteService
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.namespace.AdminCaseListing
import io.whozoss.agentos.sdk.api.namespace.NamespaceAgentDeployRequest
import io.whozoss.agentos.sdk.api.namespace.NamespaceApi
import io.whozoss.agentos.sdk.api.namespace.NamespaceDto
import io.whozoss.agentos.sdk.api.namespace.NamespaceListItem
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.PersonalNamespaceProvisioner
import io.whozoss.agentos.user.UserService
import jakarta.validation.Valid
import mu.KLogging
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.nio.file.Path
import java.util.UUID
import io.whozoss.agentos.sdk.api.common.GetByIdsRequest as SdkGetByIdsRequest

/**
 * REST API for managing Namespaces. Implements [NamespaceApi] so external consumers
 * can declare a Feign client against the SDK interface.
 *
 * Standard CRUD operations are delegated to [crud] explicitly by name.
 * [NamespaceApi] does not include a `listByParent` (namespaces are root-level).
 */
@RestController
@RequestMapping(
    "/api/namespaces",
    produces = [MediaType.APPLICATION_JSON_VALUE],
)
class NamespaceController(
    private val namespaceService: NamespaceService,
    private val userService: UserService,
    private val permissionService: PermissionService,
    private val favoriteService: FavoriteService,
) : NamespaceApi {
    private val crud =
        EntityCrudDelegate<NamespaceDto>(
            service = namespaceService,
            userService = userService,
            permissions = permissionService,
            entityType = EntityType.NAMESPACE,
            toResource = { (it as Namespace).toDto() },
            toDomain = { resource ->
                Namespace(
                    metadata = EntityMetadata(id = resource.id ?: UUID.randomUUID()),
                    name = resource.name,
                    description = resource.description,
                    configPath = resource.configPath?.takeIf { it.isNotBlank() },
                    externalId = resource.externalId?.takeIf { it.isNotBlank() },
                    defaultAgentName = resource.defaultAgentName?.takeIf { it.isNotBlank() },
                    runCostThreshold = resource.runCostThreshold,
                    // Creation is super-admin only (see create), which is the rule for this field too.
                    sharedExchangePath = requireAbsolutePath(resource.sharedExchangePath),
                    maxToolRounds = resource.maxToolRounds,
                    adminCaseListing = resource.adminCaseListing,
                )
            },
        )

    @GetMapping
    @ResponseStatus(HttpStatus.OK)
    @PreAuthorize("isAuthenticated()")
    override fun listAll(): List<NamespaceListItem> {
        val currentUser = userService.getCurrentUser()
        val userId = currentUser.id.toString()
        val favorites = favoriteService.listFavoriteIds(userId, EntityType.NAMESPACE)
        val personalKey = PersonalNamespaceProvisioner.namespaceExternalId(currentUser.externalId)
        val adminIdsSet: Set<UUID>
        val visible: List<Namespace>
        if (currentUser.isAdmin) {
            adminIdsSet = emptySet()
            visible = namespaceService.findAll().filter { it.metadata.removed != true }
        } else {
            val readableIds = namespaceService.findIdsVisibleTo(userId, Action.READ)
            if (readableIds.isEmpty()) return emptyList()
            adminIdsSet = namespaceService.findIdsVisibleTo(userId, Action.WRITE).toSet()
            visible = namespaceService.findByIds(readableIds)
        }
        val favoriteId = resolveFavorite(userId, visible, favorites, personalKey)
        return visible.map { ns ->
            ns.toListItem(
                role =
                    when {
                        currentUser.isAdmin -> SUPER_ADMIN
                        ns.metadata.id in adminIdsSet -> ADMIN
                        else -> MEMBER
                    },
                adminCaseListingEffective = namespaceService.resolveAdminCaseListing(ns),
                favorite = ns.metadata.id == favoriteId,
                personal = ns.externalId == personalKey,
            )
        }
    }

    /**
     * The caller's favorite among [visible]: the stored one still visible (the first in list order if several legacy
     * ones), else the first of the user's list (personal first, then by name). When the stored state differs, the
     * choice is persisted with a compare-and-set on [favorites]; if a concurrent PUT changed it, the stored favorite
     * is re-read and used instead (when still visible). Best effort: a failure is logged and the resolved value
     * returned.
     */
    private fun resolveFavorite(
        userId: String,
        visible: List<Namespace>,
        favorites: Set<String>,
        personalKey: String,
    ): UUID? {
        val ordered =
            visible.sortedWith(
                compareBy<Namespace> { it.externalId != personalKey }
                    .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
                    .thenBy { it.metadata.id.toString() },
            )

        fun pick(stored: Set<String>): UUID? =
            (ordered.firstOrNull { it.metadata.id.toString() in stored } ?: ordered.firstOrNull())?.metadata?.id

        val resolved = pick(favorites)
        val written =
            when {
                resolved == null || favorites == setOf(resolved.toString()) -> true
                else ->
                    runCatching {
                        favoriteService.replaceFavoriteIfUnchanged(userId, EntityType.NAMESPACE, resolved.toString(), favorites)
                    }.onFailure {
                        logger.warn(it) { "Could not persist the resolved favorite namespace $resolved of user $userId" }
                    }.getOrDefault(true)
            }
        return if (written) resolved else pick(favoriteService.listFavoriteIds(userId, EntityType.NAMESPACE))
    }

    /**
     * PUT /api/namespaces/{id}/star — make the namespace the current user's favorite, replacing the previous one.
     *
     * The right to star a namespace is the right to read it (`@PreAuthorize` below), so the favorite store only
     * needs both nodes to exist: false means the user or the namespace is missing or removed.
     */
    @PutMapping("/{id}/star")
    @ResponseStatus(HttpStatus.OK)
    @PreAuthorize("hasPermission(#id, 'Namespace', 'READ')")
    override fun starNamespace(
        @PathVariable id: UUID,
    ) {
        val userId = userService.getCurrentUser().id.toString()
        if (!favoriteService.replaceFavorite(userId, EntityType.NAMESPACE, id.toString())) {
            throw ResourceNotFoundException("Namespace not found: $id")
        }
        logger.debug { "User $userId made namespace $id their favorite" }
    }

    /** DELETE /api/namespaces/{id}/star — no longer supported: the favorite is replaced, never cleared. */
    @DeleteMapping("/{id}/star")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasPermission(#id, 'Namespace', 'READ')")
    override fun unstarNamespace(
        @PathVariable id: UUID,
    ) {
        throw ConflictException("A favorite namespace cannot be cleared, only replaced: star another namespace")
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasPermission(#id, 'Namespace', 'READ')")
    @HideOnAccessDenied
    override fun getById(
        @PathVariable id: UUID,
    ): NamespaceDto = crud.getById(id)

    @PostMapping("/by-ids", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("isAuthenticated()")
    override fun getByIds(
        @RequestBody request: SdkGetByIdsRequest,
    ): List<NamespaceDto> = crud.getByIds(GetByIdsRequest(request.ids, request.withRemoved))

    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @ResponseStatus(HttpStatus.CREATED)
    override fun create(
        @Valid @RequestBody resource: NamespaceDto,
    ): NamespaceDto {
        val created = crud.create(resource)
        val namespaceId = created.id ?: error("Created namespace must have an id")
        val userId = userService.getCurrentUser().id.toString()
        runCatching {
            permissionService.grantPermission(
                userId,
                EntityType.NAMESPACE,
                namespaceId.toString(),
                PermissionRelation.ADMIN,
            )
        }.onFailure { e ->
            logger.warn(e) { "Auto-ADMIN grant failed for namespace $namespaceId — super-admin bypass still applies" }
        }
        return created
    }

    @PutMapping("/{id}", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#id, 'Namespace', 'WRITE')")
    override fun update(
        @PathVariable id: UUID,
        @Valid @RequestBody resource: NamespaceDto,
    ): NamespaceDto {
        val existing = namespaceService.findById(id) ?: throw ResourceNotFoundException("Entity not found: $id")
        return namespaceService
            .update(
                existing.copy(
                    name = resource.name,
                    description = resource.description,
                    configPath = resource.configPath?.takeIf { it.isNotBlank() },
                    defaultAgentName = resource.defaultAgentName?.takeIf { it.isNotBlank() },
                    externalId = existing.externalId, // immutable post-create
                    runCostThreshold = resource.runCostThreshold,
                    sharedExchangePath = resolveSharedExchangePath(existing, resource),
                    maxToolRounds = resource.maxToolRounds,
                    // Editable by a namespace ADMIN like the other behaviour settings: it only changes the list
                    // the UI shows and grants no access (unlike sharedExchangePath, a host-level decision).
                    adminCaseListing = resource.adminCaseListing,
                ),
            ).toDto()
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    override fun delete(
        @PathVariable id: UUID,
    ) {
        namespaceService.findById(id) ?: throw ResourceNotFoundException("Entity not found: $id")
        cascadeRevokeNamespacePermissions(id)
        crud.delete(id)
    }

    @PostMapping("/by-external-ids", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @ResponseStatus(HttpStatus.OK)
    @PreAuthorize("isAuthenticated()")
    override fun listByExternalIds(
        @RequestBody externalIds: List<String>,
    ): List<NamespaceDto> {
        if (externalIds.isEmpty()) return emptyList()
        val found = namespaceService.findByExternalIds(externalIds)
        val currentUser = userService.getCurrentUser()
        return if (currentUser.isAdmin) {
            found
        } else {
            val readableIds = namespaceService.findIdsVisibleTo(currentUser.id.toString(), Action.READ).toSet()
            found.filter { it.metadata.id in readableIds }
        }.map { it.toDto() }
    }

    @PostMapping("/{namespaceId}/deploy-agents", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    override fun deployAgents(
        @PathVariable namespaceId: UUID,
        @RequestBody request: NamespaceAgentDeployRequest,
    ) {
        namespaceService.deployAgents(namespaceId, request.agentIds)
    }

    @PostMapping("/{namespaceId}/undeploy-agents", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    override fun undeployAgents(
        @PathVariable namespaceId: UUID,
        @RequestBody request: NamespaceAgentDeployRequest,
    ) {
        namespaceService.undeployAgents(namespaceId, request.agentIds)
    }

    /**
     * The path to store after an update.
     *
     * Where the shared files of a namespace live is a host-level decision (it can point at any directory
     * the service user can read and write), so only a super-admin may set or change it: any other caller
     * sending a different value is refused with 403, whatever their rights on the namespace. Sending the
     * stored value back unchanged is always fine, since a form round-trips the whole resource.
     *
     * An omitted (null) value keeps the stored one, so a client that does not know the field cannot erase
     * it by accident; a blank value clears it, for a super-admin.
     */
    private fun resolveSharedExchangePath(
        existing: Namespace,
        resource: NamespaceDto,
    ): String? {
        val requested = resource.sharedExchangePath
        return when {
            requested == null -> existing.sharedExchangePath
            requested.trim() == existing.sharedExchangePath.orEmpty() -> existing.sharedExchangePath
            !userService.getCurrentUser().isAdmin ->
                throw AccessDeniedException("Only a super-admin can set or change the shared exchange path of a namespace")
            else -> requireAbsolutePath(requested)
        }
    }

    /** A blank value means no path. A relative one would name a different place per process, so it is refused. */
    private fun requireAbsolutePath(raw: String?): String? =
        raw?.trim()?.takeIf { it.isNotEmpty() }?.also { path ->
            val valid = runCatching { Path.of(path).isAbsolute }.getOrDefault(false)
            if (!valid) throw BadRequestException("sharedExchangePath must be an absolute path")
        }

    private fun cascadeRevokeNamespacePermissions(namespaceId: UUID): Int {
        val nsStr = namespaceId.toString()
        val affectedUserIds = permissionService.listUsersWithPermission(EntityType.NAMESPACE, nsStr, null).distinct()
        var revoked = 0
        affectedUserIds.forEach { uid ->
            listOf(PermissionRelation.ADMIN, PermissionRelation.MEMBER).forEach { rel ->
                runCatching {
                    permissionService.revokePermission(uid, EntityType.NAMESPACE, nsStr, rel)
                    revoked++
                }.onFailure { e -> logger.warn(e) { "Failed to revoke $rel on namespace $namespaceId for user $uid" } }
            }
        }
        return revoked
    }

    companion object : KLogging() {
        private const val SUPER_ADMIN = "SUPER-ADMIN"
        private const val ADMIN = "ADMIN"
        private const val MEMBER = "MEMBER"
    }
}

// ---------------------------------------------------------------------------
// Extensions
// ---------------------------------------------------------------------------

fun Namespace.toDto() =
    NamespaceDto(
        id = metadata.id,
        name = name,
        description = description,
        configPath = configPath,
        externalId = externalId,
        defaultAgentName = defaultAgentName,
        runCostThreshold = runCostThreshold,
        sharedExchangePath = sharedExchangePath,
        maxToolRounds = maxToolRounds,
        adminCaseListing = adminCaseListing,
    )

// runCostThreshold is intentionally absent from NamespaceListItem — it is an admin-configuration
// detail not needed in list views. Full value is available via getById / update.
// adminCaseListingEffective is the exception: the UI needs the resolved value, not the raw override.
// favorite and personal are caller-relative, resolved by the controller for the current user.
private fun Namespace.toListItem(
    role: String,
    adminCaseListingEffective: AdminCaseListing,
    favorite: Boolean,
    personal: Boolean,
) =
    NamespaceListItem(
        id = metadata.id,
        name = name,
        description = description,
        configPath = configPath?.takeIf { it.isNotBlank() },
        externalId = externalId,
        defaultAgentName = defaultAgentName,
        role = role,
        adminCaseListingEffective = adminCaseListingEffective,
        favorite = favorite,
        personal = personal,
    )
