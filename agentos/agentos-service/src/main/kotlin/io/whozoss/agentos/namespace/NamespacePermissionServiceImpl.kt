package io.whozoss.agentos.namespace

import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.membership.resolveMembers
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.membership.MemberItem
import io.whozoss.agentos.sdk.api.user.UserMembershipRole
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.security.access.AccessDeniedException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

@Service
class NamespacePermissionServiceImpl(
    private val namespaceService: NamespaceService,
    private val userService: UserService,
    private val permissionService: PermissionService,
) : NamespacePermissionService {
    @Transactional
    override fun syncUserRoles(request: SyncUserRolesRequest) {
        val user =
            userService.findByExternalId(request.userExternalId)
                ?: throw ResourceNotFoundException("User not found: ${request.userExternalId}")
        val userIdStr = user.metadata.id.toString()

        // Resolve all listed namespaces in one batch — skip the call entirely when the
        // list is empty (empty-assignments sync is a valid "revoke everything" request).
        val requestedExternalIds = request.namespaceRoles.map { it.namespaceExternalId }.distinct()
        val namespacesByExternalId =
            if (requestedExternalIds.isEmpty()) {
                emptyMap()
            } else {
                val found =
                    namespaceService
                        .findByExternalIds(requestedExternalIds)
                        .associateBy { it.externalId!! }
                val missing = requestedExternalIds - found.keys
                if (missing.isNotEmpty()) {
                    logger.warn { "Namespace(s) not found: ${missing.joinToString(", ")}" }
                }
                found
            }

        // Map internal namespace id -> desired relation, skipping any external ids that
        // were not found (already warned above). A "NONE" role means no relation, like an omitted namespace.
        val targetRelationByNamespaceId =
            request.namespaceRoles.mapNotNull { entry ->
                namespacesByExternalId[entry.namespaceExternalId]
                    ?.metadata?.id?.toString()
                    ?.let { namespaceId ->
                        entry.role.takeUnless { it == "NONE" }?.let { namespaceId to PermissionRelation.valueOf(it) }
                    }
            }.toMap()

        val currentRelationByNamespaceId = permissionService.listRelationsForUser(userIdStr, EntityType.NAMESPACE)

        // Union of every namespace id that matters: currently held + desired.
        val fullNamespaceIds = currentRelationByNamespaceId.keys + targetRelationByNamespaceId.keys

        fullNamespaceIds.forEach { namespaceId ->
            val target = targetRelationByNamespaceId[namespaceId]
            val current = currentRelationByNamespaceId[namespaceId]

            when {
                target == current -> {
                    logger.debug { "Role unchanged ($current) for namespace $namespaceId — no-op" }
                }

                target == null -> {
                    revoke(userIdStr, namespaceId, checkNotNull(current))
                }

                // Sync can promote and revoke but never demote a Maintainer: MEMBER is no-op for one.
                target == PermissionRelation.MEMBER && current == PermissionRelation.MAINTAINER -> {
                    logger.info { "Namespace $namespaceId: MEMBER requested for MAINTAINER user $userIdStr — left as is" }
                }

                // The grant swaps whatever other relation the user holds, so it also promotes and demotes.
                else -> {
                    grant(userIdStr, namespaceId, target)
                }
            }
        }
    }

    override fun getMembers(namespaceId: UUID): List<MemberItem> {
        namespaceService.getById(namespaceId)
        return resolveMembers(namespaceId, EntityType.NAMESPACE, permissionService, userService)
    }

    @Transactional
    override fun updateMembers(
        namespaceId: UUID,
        members: List<UserMembershipRole>,
        callerIsSuperAdmin: Boolean,
    ): List<MemberItem> {
        namespaceService.getById(namespaceId)

        // Duplicate-userId check is enforced by @NoDuplicateUserIds at the controller level. The role is
        // checked here too: nothing guarantees Bean Validation ran on the request body.
        val targetRelationByUserId: Map<UUID, PermissionRelation> =
            members.mapNotNull { entry ->
                entry.role?.let { role ->
                    val relation =
                        PermissionRelation.entries.firstOrNull { it.name == role }
                            ?: throw UnprocessableEntityException("Unknown role '$role': expected ADMIN, MAINTAINER or MEMBER")
                    entry.userId to relation
                }
            }.toMap()
        val (toUpsert, toRevoke) = members.partition { it.role != null }
        val upsertUserIds = toUpsert.map { it.userId }
        val revokeUserIds = toRevoke.map { it.userId }
        val involvedIds = (upsertUserIds + revokeUserIds).toSet()
        val namespaceIdStr = namespaceId.toString()

        // Single targeted query: fetch current relations only for the users in this request.
        // Non-involved members are left untouched by delta semantics — no need to load them.
        val currentRelationByUserId: Map<UUID, PermissionRelation> =
            permissionService
                .listRelationsForUsers(
                    EntityType.NAMESPACE,
                    namespaceIdStr,
                    involvedIds.map { it.toString() },
                ).mapKeys { (k, _) -> UUID.fromString(k) }

        val unknownRevovals = revokeUserIds.toSet() - currentRelationByUserId.keys
        if (unknownRevovals.isNotEmpty()) {
            throw UnprocessableEntityException("userId(s) not currently on the namespace: $unknownRevovals")
        }

        val newUserIds = upsertUserIds.filter { it !in currentRelationByUserId }
        if (newUserIds.isNotEmpty() && !callerIsSuperAdmin) {
            throw AccessDeniedException("Only a super-admin may add a new user to a namespace")
        }
        if (newUserIds.isNotEmpty()) {
            val found = userService.findByIds(newUserIds).map { it.metadata.id }.toSet()
            val unknown = newUserIds.toSet() - found
            if (unknown.isNotEmpty()) {
                throw UnprocessableEntityException("Unknown userId(s): $unknown")
            }
        }

        // Anti-lockout guard: load all existing admins (needed to account for admins
        // not in this request who will still be admins after the update).
        // Then apply the delta: remove revoked/demoted admins, add promoted ones.
        val existingAdminIds: Set<UUID> =
            permissionService
                .listUsersWithPermission(EntityType.NAMESPACE, namespaceIdStr, PermissionRelation.ADMIN)
                .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
                .toSet()
        val hadAdminBefore = existingAdminIds.isNotEmpty()
        val removedFromAdmin: Set<UUID> =
            revokeUserIds.toSet() +
                toUpsert.filter { targetRelationByUserId[it.userId] != PermissionRelation.ADMIN }.map { it.userId }.toSet()
        val addedToAdmin: Set<UUID> =
            toUpsert.filter { targetRelationByUserId[it.userId] == PermissionRelation.ADMIN }.map { it.userId }.toSet()
        val hasAdminAfter = (existingAdminIds - removedFromAdmin + addedToAdmin).isNotEmpty()
        if (hadAdminBefore && !hasAdminAfter) {
            throw UnprocessableEntityException("This update would leave the namespace with no ADMIN")
        }

        val roleChanges: List<Pair<String, PermissionRelation?>> =
            toUpsert.mapNotNull { entry ->
                val targetRelation = targetRelationByUserId.getValue(entry.userId)
                val current = currentRelationByUserId[entry.userId]
                if (current == targetRelation) null
                else entry.userId.toString() to targetRelation
            }
        val revocations: List<Pair<String, PermissionRelation?>> =
            revokeUserIds.map { it.toString() to null }

        val entries = roleChanges + revocations
        if (entries.isNotEmpty()) {
            permissionService.applyShareBatch(EntityType.NAMESPACE, namespaceId.toString(), entries)
        }

        return resolveMembers(namespaceId, EntityType.NAMESPACE, permissionService, userService)
    }

    private fun grant(
        userIdStr: String,
        namespaceId: String,
        relation: PermissionRelation,
    ) {
        permissionService.grantPermission(userIdStr, EntityType.NAMESPACE, namespaceId, relation)
        logger.info { "Granted $relation on namespace $namespaceId to user $userIdStr" }
    }

    private fun revoke(
        userIdStr: String,
        namespaceId: String,
        relation: PermissionRelation,
    ) {
        permissionService.revokePermission(userIdStr, EntityType.NAMESPACE, namespaceId, relation)
        logger.info { "Revoked $relation on namespace $namespaceId from user $userIdStr" }
    }

    companion object : KLogging()
}
