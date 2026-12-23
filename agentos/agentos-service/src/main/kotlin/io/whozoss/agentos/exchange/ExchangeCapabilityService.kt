package io.whozoss.agentos.exchange

import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.exchange.ExchangeCapability
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Single source of truth for the exchange scope permission checks ([canRead], [canWrite]) and the
 * resulting [ExchangeCapability].
 *
 * Consumed both by the REST layer ([ExchangeController] — the manifest's server-computed capability)
 * and by the agent tool-grant path ([io.whozoss.agentos.agent.AgentServiceImpl.resolveNamespaceScope]
 * — the namespace grant's READ gate and its `readOnly` flag), so the two never diverge: the rules are
 * defined here once. Read == the entity's READ permission. Write is per scope: Case WRITE for a case
 * (case or namespace ADMIN), Namespace MAINTAIN for the namespace's shared files (maintainer or admin),
 * super-admin included, per the permission model. Namespace WRITE is not the namespace write rule:
 * it is what the `{{NAMESPACE_EXCHANGE}}` token asks for (see [ExchangePathRunIntegration]).
 */
@Service
class ExchangeCapabilityService(
    private val permissionService: PermissionService,
) {
    /**
     * Access to a case whose Exchange directory is owned by [ResolvedExchangeRoot.ownerCaseId].
     * Sharing a directory never grants access to the case that owns it, so both are checked.
     */
    fun canAccessCase(
        userId: String?,
        caseId: UUID,
        root: ResolvedExchangeRoot,
        action: Action,
    ): Boolean {
        if (userId == null) return false
        val ownerId = root.ownerCaseId
        return permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), action) &&
            (ownerId == caseId || permissionService.hasPermission(userId, EntityType.CASE, ownerId.toString(), action))
    }

    fun requireCaseAccess(
        userId: String?,
        caseId: UUID,
        root: ResolvedExchangeRoot,
        action: Action,
    ) {
        if (!canAccessCase(userId, caseId, root, action)) throw AccessDeniedException("Case exchange access denied")
    }

    fun caseCapability(
        userId: String,
        caseId: UUID,
        root: ResolvedExchangeRoot,
    ): ExchangeCapability = if (canAccessCase(userId, caseId, root, Action.WRITE)) ExchangeCapability.READ_WRITE else ExchangeCapability.READ

    /** True when [userId] may read the given exchange scope entity. */
    fun canRead(
        userId: String,
        entityType: EntityType,
        entityId: String,
    ): Boolean = permissionService.hasPermission(userId, entityType, entityId, Action.READ)

    /** True when [userId] may write the given exchange scope entity: Namespace MAINTAIN, otherwise WRITE. */
    fun canWrite(
        userId: String,
        entityType: EntityType,
        entityId: String,
    ): Boolean =
        permissionService.hasPermission(
            userId,
            entityType,
            entityId,
            if (entityType == EntityType.NAMESPACE) Action.MAINTAIN else Action.WRITE,
        )

    /**
     * The caller's capability over the scope. READ is the floor (the REST callers already hold READ
     * via `@PreAuthorize`); upgrades to READ_WRITE when [canWrite] holds.
     */
    fun capability(
        userId: String,
        entityType: EntityType,
        entityId: String,
    ): ExchangeCapability =
        if (canWrite(userId, entityType, entityId)) ExchangeCapability.READ_WRITE else ExchangeCapability.READ
}
