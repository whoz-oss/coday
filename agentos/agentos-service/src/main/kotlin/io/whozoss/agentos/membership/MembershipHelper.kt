package io.whozoss.agentos.membership

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.membership.MemberItem
import io.whozoss.agentos.sdk.api.user.UserMembershipRole
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import mu.KotlinLogging
import java.util.UUID

private val logger = KotlinLogging.logger {}

/**
 * Validates that [members] contains no duplicate [UserMembershipRole.userId] values.
 * Throws 400 if duplicates are found.
 *
 * This replaces the `@NoDuplicateUserIds` parameter annotation which cannot be applied
 * on an interface-override parameter due to Hibernate Validator HV000151 (an overriding
 * method must not redefine the parameter constraint configuration of the interface).
 */
internal fun requireNoDuplicateUserIds(members: List<UserMembershipRole>) {
    val duplicates = members.groupingBy { it.userId }.eachCount().filter { it.value > 1 }.keys
    if (duplicates.isNotEmpty()) {
        throw BadRequestException("members list must not contain duplicate userIds: $duplicates")
    }
}

/**
 * The users among [entries] who are granted a role on the entity, do not already hold a relation on it, and hold
 * none on [namespaceId]: those who may not be invited (#1630). No lookup when no entry adds anyone.
 *
 * Shared by [CaseMembershipController] (which rejects with 422) and the `ShareCase` tool (which returns an error
 * result), so that the namespace boundary is written once. Entries are (userId, targetRole?) pairs, a null role
 * being a revocation, which adds nobody.
 */
internal fun findInviteesOutsideNamespace(
    entityType: EntityType,
    entityId: String,
    namespaceId: UUID,
    entries: List<Pair<String, PermissionRelation?>>,
    permissionService: PermissionService,
): List<String> {
    val grantedIds = entries.filter { it.second != null }.map { it.first }
    val newIds =
        grantedIds
            .takeIf { it.isNotEmpty() }
            ?.let { ids -> ids - permissionService.listRelationsForUsers(entityType, entityId, ids).keys }
            .orEmpty()
    return newIds
        .takeIf { it.isNotEmpty() }
        ?.let { ids ->
            ids - permissionService.listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), ids).keys
        }.orEmpty()
}

/**
 * The users among [users] who are guests of an entity of [namespaceId]: not super-admin and holding no relation
 * (ADMIN, MAINTAINER or MEMBER) on the namespace. A guest is computed, never stored. Super-admins are never guests, because they
 * can read the namespace anyway. One batch lookup; none when there is nobody to look up.
 *
 * Shared by the case members listing, the guest-ADMIN rule ([findGuestAdmins]) and
 * [io.whozoss.agentos.caseFlow.CaseGuestPolicy].
 */
internal fun findGuests(
    namespaceId: UUID,
    users: Collection<User>,
    permissionService: PermissionService,
): Set<UUID> {
    val candidates = users.filter { !it.isAdmin }
    if (candidates.isEmpty()) return emptySet()
    val withNamespaceRole =
        permissionService
            .listRelationsForUsers(EntityType.NAMESPACE, namespaceId.toString(), candidates.map { it.id.toString() })
            .keys
    return candidates.filter { it.id.toString() !in withNamespaceRole }.map { it.id }.toSet()
}

/**
 * The users granted ADMIN by [entries] who are guests of [namespaceId] (see [findGuests]): a guest may only be
 * MEMBER. Entries are (userId, targetRole?) pairs. No lookup when no entry is ADMIN.
 *
 * Shared by [io.whozoss.agentos.caseFlow.CaseMembershipController] (422) and the `ShareCase` tool (error result).
 * Returns the user ids, as given in [entries].
 */
internal fun findGuestAdmins(
    namespaceId: UUID,
    entries: List<Pair<String, PermissionRelation?>>,
    permissionService: PermissionService,
    userService: UserService,
): List<String> {
    val adminIds =
        entries
            .filter { it.second == PermissionRelation.ADMIN }
            .mapNotNull { runCatching { UUID.fromString(it.first) }.getOrNull() }
    if (adminIds.isEmpty()) return emptyList()
    val guests = findGuests(namespaceId, userService.findByIds(adminIds), permissionService)
    return adminIds.filter { it in guests }.map { it.toString() }
}

/**
 * Resolves the users holding a direct ADMIN, MAINTAINER (namespaces only) or MEMBER relation on [entityId]
 * for the given [entityType]. [MemberItem.role] is the user's actual relation; with role precedence
 * ADMIN > MAINTAINER > MEMBER for a user holding several (should not normally happen given the
 * single-relation invariant, but defended anyway).
 *
 * Shared by [NamespaceMembershipController], [CaseMembershipController], and
 * [NamespacePermissionServiceImpl.updateMembers] (which needs the current-state snapshot
 * for its two-tier authorization check, role delta, and anti-lockout guard).
 *
 * When [guestNamespaceId] is given (case members), [MemberItem.guest] is set from [findGuests] on the users
 * already loaded; otherwise it stays false.
 */
internal fun resolveMembers(
    entityId: UUID,
    entityType: EntityType,
    permissionService: PermissionService,
    userService: UserService,
    guestNamespaceId: UUID? = null,
): List<MemberItem> {
    val entityIdString = entityId.toString()
    // Weakest first, so a stronger relation overwrites a weaker one held by the same user.
    val roleByUserId = mutableMapOf<String, PermissionRelation>()
    PermissionRelation.entries
        .asReversed()
        .filter { it != PermissionRelation.MAINTAINER || entityType == EntityType.NAMESPACE }
        .forEach { relation ->
            permissionService
                .listUsersWithPermission(entityType, entityIdString, relation)
                .forEach { roleByUserId[it] = relation }
        }
    val allUserIds = roleByUserId.keys
    if (allUserIds.isEmpty()) return emptyList()

    val uuids =
        allUserIds.mapNotNull { raw ->
            runCatching { UUID.fromString(raw) }.getOrNull()
                ?: run {
                    logger.warn { "Dropping malformed user id from permission listing on $entityType $entityId: '$raw'" }
                    null
                }
        }
    val users = userService.findByIds(uuids)

    val missingCount = uuids.size - users.size
    if (missingCount > 0) {
        logger.warn {
            "$entityType $entityId has $missingCount permission relation(s) pointing to " +
                "non-existent users — filtered from response"
        }
    }

    val guestIds = guestNamespaceId?.let { findGuests(it, users, permissionService) }.orEmpty()

    return users.map { user ->
        val userIdString = user.metadata.id.toString()
        MemberItem(
            id = user.metadata.id,
            externalId = user.externalId,
            email = user.email,
            firstname = user.firstname,
            lastname = user.lastname,
            role = roleByUserId.getValue(userIdString).name,
            guest = user.metadata.id in guestIds,
        )
    }
}
