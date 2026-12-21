package io.whozoss.agentos.permissions

import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Core implementation of the PermissionService with fail-closed security model.
 *
 * Permission evaluation order:
 * 1. Super-admin check (user.isAdmin flag) - bypasses all other checks
 * 2. Cache lookup - for performance
 * 3. Direct permission check - explicit relationships
 * 4. Transitive permission check - through namespace hierarchy
 *
 * All exceptions result in permission denied (fail-closed).
 */
@Service
@ConditionalOnExpression(
    "'\${agentos.persistence.mode:embedded-neo4j}' == 'neo4j' " +
        "or '\${agentos.persistence.mode:embedded-neo4j}' == 'embedded-neo4j'",
)
class PermissionServiceImpl(
    private val userService: UserService,
    private val permissionRepository: PermissionRepository,
    private val permissionCache: PermissionCache,
) : PermissionService {
    companion object : KLogging()

    override fun hasPermission(
        userId: String,
        entityType: EntityType,
        entityId: String?,
        action: Action,
    ): Boolean {
        return try {
            // 1. Super-admin bypass check
            val user =
                try {
                    userService.findById(UUID.fromString(userId))
                } catch (e: IllegalArgumentException) {
                    logger.debug { "Invalid UUID format for userId: $userId" }
                    null
                }
            if (user?.isAdmin == true) {
                logger.debug { "Super-admin bypass: user=$userId has all permissions" }
                return true
            }

            // 2. Platform-scope check (entityId = null means the entity belongs to no namespace).
            //    READ is open to any authenticated user; WRITE/DELETE are super-admin only
            //    (already handled by the bypass above, so we deny here for non-admins).
            if (entityId == null) {
                val granted = action == Action.READ
                logger.debug { "Platform-scope check: user=$userId, action=$action -> $granted" }
                return granted
            }

            // 3. Cache lookup
            val cacheKey = PermissionCache.generateKey(userId, entityType, entityId, action)
            permissionCache.get(cacheKey)?.let { cached ->
                logger.debug { "Cache hit for permission check: $cacheKey -> $cached" }
                return cached
            }

            // 4. Evaluate permissions
            val hasPermission = evaluatePermission(userId, entityType, entityId, action)

            // 5. Cache the result
            permissionCache.put(cacheKey, hasPermission)

            hasPermission
        } catch (e: Exception) {
            // safe: permission graph failure on our own ids
            logger.error(e) { "Error checking permission for user=$userId, entity=$entityType:$entityId, action=$action" }
            false // Fail-closed: any error denies permission
        }
    }

    /**
     * Evaluates permission through direct and transitive checks.
     */
    private fun evaluatePermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        action: Action,
    ): Boolean {
        // Determine required relation based on action
        val requiredRelation =
            when (action) {
                Action.READ -> PermissionRelation.MEMBER

                // MEMBER or ADMIN can READ
                Action.WRITE, Action.DELETE -> PermissionRelation.ADMIN // Only ADMIN can WRITE/DELETE
            }

        // Check direct permission first
        if (permissionRepository.hasDirectPermission(userId, entityType, entityId, requiredRelation)) {
            logger.debug { "Direct permission granted: user=$userId, entity=$entityType:$entityId, action=$action" }
            return true
        }

        // Check transitive permission through namespace hierarchy
        if (permissionRepository.hasTransitivePermission(userId, entityType, entityId, requiredRelation)) {
            logger.debug { "Transitive permission granted: user=$userId, entity=$entityType:$entityId, action=$action" }
            return true
        }

        logger.debug { "Permission denied: user=$userId, entity=$entityType:$entityId, action=$action" }
        return false
    }

    override fun grantPermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    ) {
        try {
            permissionRepository.grantPermission(userId, entityType, entityId, relation)
            // Invalidate entire cache: transitive permissions can affect any user in the namespace
            permissionCache.clear()
            logger.info { "Granted $relation permission to user=$userId on $entityType:$entityId" }
        } catch (e: Exception) {
            // safe: permission graph failure on our own ids
            logger.error(e) { "Failed to grant permission: user=$userId, entity=$entityType:$entityId, relation=$relation" }
            throw e
        }
    }

    override fun revokePermission(
        userId: String,
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation,
    ) {
        try {
            permissionRepository.revokePermission(userId, entityType, entityId, relation)
            // Invalidate entire cache: transitive permissions can affect any user in the namespace
            permissionCache.clear()
            logger.info { "Revoked $relation permission from user=$userId on $entityType:$entityId" }
        } catch (e: Exception) {
            // safe: permission graph failure on our own ids
            logger.error(e) { "Failed to revoke permission: user=$userId, entity=$entityType:$entityId, relation=$relation" }
            throw e
        }
    }

    override fun listUsersWithPermission(
        entityType: EntityType,
        entityId: String,
        relation: PermissionRelation?,
    ): List<String> =
        try {
            permissionRepository.listUsersWithPermission(entityType, entityId, relation)
        } catch (e: Exception) {
            // safe: permission graph failure on our own ids
            logger.error(e) { "Failed to list users with permission on $entityType:$entityId, relation=$relation" }
            emptyList() // Fail-closed: return empty list on error
        }

    override fun listEntitiesForUser(
        userId: String,
        entityType: EntityType,
        action: Action,
    ): List<String> =
        try {
            val requiredRelation =
                when (action) {
                    Action.READ -> PermissionRelation.MEMBER
                    Action.WRITE, Action.DELETE -> PermissionRelation.ADMIN // Only ADMIN can WRITE/DELETE
                }
            permissionRepository.listEntitiesForUser(userId, entityType, requiredRelation)
        } catch (e: Exception) {
            // safe: permission graph failure on our own ids
            logger.error(e) { "Failed to list entities for user=$userId, type=$entityType, action=$action" }
            emptyList() // Fail-closed: return empty list on error
        }

    override fun filterVisibleIds(
        userId: String,
        entityType: EntityType,
        ids: Collection<String>,
        action: Action,
    ): Set<String> {
        if (ids.isEmpty()) return emptySet()
        return try {
            val requiredRelation =
                when (action) {
                    Action.READ -> PermissionRelation.MEMBER
                    Action.WRITE, Action.DELETE -> PermissionRelation.ADMIN // Only ADMIN can WRITE/DELETE
                }
            permissionRepository.filterVisibleIds(userId, entityType, ids, requiredRelation)
        } catch (e: Exception) {
            // safe: permission graph failure on our own ids
            logger.error(e) { "Failed to filter visible ids for user=$userId, type=$entityType, action=$action" }
            emptySet() // Fail-closed: any error denies access
        }
    }

    override fun promoteMemberToAdmin(
        userId: String,
        entityType: EntityType,
        entityId: String,
    ): Boolean {
        return try {
            val promoted = permissionRepository.promoteMemberToAdmin(userId, entityType, entityId)
            permissionCache.clear()
            logger.info { "Promoted MEMBER to ADMIN for user=$userId on $entityType:$entityId (hadMember=$promoted)" }
            promoted
        } catch (e: Exception) {
            // safe: permission graph failure on our own ids
            logger.error(e) { "Failed to promote MEMBER to ADMIN: user=$userId, entity=$entityType:$entityId" }
            throw e
        }
    }

    override fun demoteAdminToMember(
        userId: String,
        entityType: EntityType,
        entityId: String,
    ): Boolean {
        return try {
            val demoted = permissionRepository.demoteAdminToMember(userId, entityType, entityId)
            permissionCache.clear()
            logger.info { "Demoted ADMIN to MEMBER for user=$userId on $entityType:$entityId (hadAdmin=$demoted)" }
            demoted
        } catch (e: Exception) {
            // safe: permission graph failure on our own ids
            logger.error(e) { "Failed to demote ADMIN to MEMBER: user=$userId, entity=$entityType:$entityId" }
            throw e
        }
    }

    override fun listRelationsForUsers(
        entityType: EntityType,
        entityId: String,
        userIds: Collection<String>,
    ): Map<String, PermissionRelation> =
        try {
            permissionRepository.listRelationsForUsers(entityType, entityId, userIds)
        } catch (e: Exception) {
            // safe: permission graph failure on our own ids
            logger.error(e) { "Failed to list relations for users on $entityType:$entityId" }
            throw e
        }

    override fun applyShareBatch(
        entityType: EntityType,
        entityId: String,
        entries: List<Pair<String, PermissionRelation?>>,
    ): List<String> {
        if (entries.isEmpty()) return emptyList()
        return try {
            val result = permissionRepository.applyShareBatch(entityType, entityId, entries)
            // Sharing affects multiple users — invalidate the whole cache.
            permissionCache.clear()
            logger.info { "applyShareBatch on $entityType:$entityId — ${result.size} user(s) affected" }
            result
        } catch (e: Exception) {
            // safe: permission graph failure on our own ids
            logger.error(e) { "Failed to apply share batch on $entityType:$entityId" }
            throw e
        }
    }

    override fun invalidateAll() {
        permissionCache.clear()
        logger.info { "Cleared the whole permission cache" }
    }

    override fun clearUserCache(userId: String) {
        try {
            permissionCache.invalidateUser(userId)
            logger.info { "Cleared permission cache for user: $userId" }
        } catch (e: Exception) {
            // safe: in-memory permission cache, own ids
            logger.warn(e) { "Failed to clear cache for user: $userId — cache clearing is best-effort, not rethrowing" }
        }
    }
}
