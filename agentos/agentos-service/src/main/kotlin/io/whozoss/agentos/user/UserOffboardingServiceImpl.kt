package io.whozoss.agentos.user

import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.logging.warnSafe
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.userGroup.UserGroupRepository
import mu.KLogging
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.*

@Service
class UserOffboardingServiceImpl(
    private val userService: UserService,
    private val userGroupRepository: UserGroupRepository,
    private val permissionService: PermissionService,
) : UserOffboardingService {
    @Transactional
    override fun revokeNamespaceAccess(
        userId: UUID,
        namespaceId: UUID,
    ) {
        val userIdStr = userId.toString()
        val namespaceIdStr = namespaceId.toString()

        userGroupRepository.removeUserFromGroupsInNamespace(userIdStr, namespaceId)

        runCatching {
            permissionService.applyShareBatch(EntityType.NAMESPACE, namespaceIdStr, listOf(userIdStr to null))
        }.onFailure { e -> logger.warnSafe(e) { "Failed to revoke permissions on namespace $namespaceId for user $userIdStr" } }

        // removeUserFromGroupsInNamespace bypasses the permission cache (direct Cypher write on
        // the group edges); applyShareBatch clears the whole cache, but not when the revoke failed.
        permissionService.clearUserCache(userIdStr)
        logger.info { "Revoked group and namespace access for user $userIdStr on namespace $namespaceId" }
    }

    @Transactional
    override fun revokeNamespaceAccessByExternalId(
        userExternalId: String,
        namespaceId: UUID,
    ) {
        val user = userService.findByExternalId(userExternalId) ?: run {
            logger.warn { "[UserOffboardingService] User not found for the given externalId (namespace $namespaceId)" }
            throw ResourceNotFoundException("User not found for the given externalId")
        }
        revokeNamespaceAccess(userId = user.id, namespaceId = namespaceId)
    }

    companion object : KLogging()
}
