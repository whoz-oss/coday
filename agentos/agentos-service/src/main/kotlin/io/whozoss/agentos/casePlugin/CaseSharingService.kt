package io.whozoss.agentos.casePlugin

import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseAddedNotifier
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.membership.findGuestAdmins
import io.whozoss.agentos.membership.findInviteesOutsideNamespace
import io.whozoss.agentos.membership.resolveMembers
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.membership.MemberItem
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Service backing the `ShareCase` tool of the `CASE` integration: gives users of the namespace the MEMBER or ADMIN
 * role on a case.
 *
 * It replays, for the tool, the rules of `PATCH /api/cases/{id}/members` (`CaseMembershipController`), which a tool
 * does not go through (`@PreAuthorize` does not apply). Every refusal is decided **before anything is written**
 * ([CaseShareRefusedException]), in this order:
 *
 * 1. The caller must hold Case WRITE on the case (case ADMIN, namespace ADMIN or super-admin). Like
 *    `@PreAuthorize`, it is checked before the case is read.
 * 2. The case must exist, not be deleted, and belong to the caller's namespace. Steps 1 and 2 refuse with the same
 *    [CaseShareRefusal.NOT_FOUND], so that a caller learns nothing about a case it may not share.
 * 3. Every user given by `userId` or `externalId` must exist ([CaseShareRefusal.UNKNOWN_USER]). The REST endpoint
 *    silently skips unknown ids; a tool tells the LLM instead.
 * 4. The caller's own entry is dropped, so that an agent never changes the role of its own user. A user given
 *    twice keeps ADMIN. When nothing remains, [CaseShareRefusal.NOTHING_TO_SHARE].
 * 5. Invitees must already hold a relation on the namespace, unless they hold one on the case already
 *    ([CaseShareRefusal.NOT_IN_NAMESPACE], the rule of #1630, shared with the REST endpoint through
 *    [findInviteesOutsideNamespace]). All or nothing.
 * 6. A user who is a guest of the case (no relation on the namespace, not a super-admin) can only be MEMBER
 *    ([CaseShareRefusal.GUEST_CANNOT_BE_ADMIN], shared with the REST endpoint through [findGuestAdmins]). The tool
 *    never invites guests: that is the Share dialog's explicit, acknowledged path.
 *
 * It only grants or changes roles, never revokes.
 *
 * Once the grant is applied, each user newly added to the case (no relation on it before, never the caller) is
 * notified through [CaseAddedNotifier], best-effort: a notification failure never fails the share.
 *
 * ## Why this service injects repositories, not [io.whozoss.agentos.caseFlow.CaseService]
 *
 * Same constraint as [CaseToolService]: `CaseService -> AgentService -> ToolRegistryService -> plugins`, so a
 * service wired into the `CASE` plugin must not inject `CaseService`, which would close a cycle.
 * [CaseRepository], [PermissionService] and [UserService] have no upward dependency on the tool registry.
 */
@Service
class CaseSharingService(
    private val caseRepository: CaseRepository,
    private val permissionService: PermissionService,
    private val userService: UserService,
    private val caseAddedNotifier: CaseAddedNotifier,
) {
    /**
     * Applies the share and returns the resulting members of the case.
     *
     * @throws CaseShareRefusedException when a business rule refuses the share, before anything is written. Any
     *   other failure is thrown as is.
     */
    fun share(request: CaseShareRequest): List<MemberItem> {
        val case = requireCanShare(request)
        val users = resolveUsers(request.members)
        val entries = toShareEntries(request, users)
        val externalIdById = users.associate { (user, _) -> user.id.toString() to user.externalId }
        val caseIdStr = request.caseId.toString()

        val outsiders =
            findInviteesOutsideNamespace(
                entityType = EntityType.CASE,
                entityId = caseIdStr,
                namespaceId = request.callerNamespaceId,
                entries = entries,
                permissionService = permissionService,
            )
        if (outsiders.isNotEmpty()) {
            refuse(
                CaseShareRefusal.NOT_IN_NAMESPACE,
                "Only members of the case's namespace can be invited. Not in the namespace: " +
                    outsiders.joinToString { externalIdById[it] ?: it },
            )
        }

        val guestAdmins = findGuestAdmins(request.callerNamespaceId, entries, permissionService, userService)
        if (guestAdmins.isNotEmpty()) {
            refuse(
                CaseShareRefusal.GUEST_CANNOT_BE_ADMIN,
                "A guest of the case (outside its namespace) can only be a MEMBER, not ADMIN: " +
                    guestAdmins.joinToString { externalIdById[it] ?: it },
            )
        }

        // Read before the write: after it, nobody can tell who was already on the case.
        val onCaseBefore = permissionService.listRelationsForUsers(EntityType.CASE, caseIdStr, entries.map { it.first }).keys
        val applied = permissionService.applyShareBatch(EntityType.CASE, caseIdStr, entries).toSet()
        logger.info {
            "[CaseSharing] case ${request.caseId} shared by user ${request.callerUserId}: " +
                "${entries.size} entry(ies) applied"
        }
        notifyAdded(request, case, entries, onCaseBefore, applied)
        return resolveMembers(
            request.caseId,
            EntityType.CASE,
            permissionService,
            userService,
            guestNamespaceId = request.callerNamespaceId,
        )
    }

    /** Case WRITE first, then existence and namespace: all refused as one and the same NOT_FOUND. Returns the case. */
    private fun requireCanShare(request: CaseShareRequest): Case {
        val canWrite =
            permissionService.hasPermission(
                request.callerUserId.toString(),
                EntityType.CASE,
                request.caseId.toString(),
                Action.WRITE,
            )
        val case =
            canWrite
                .takeIf { it }
                ?.let { caseRepository.findByIds(listOf(request.caseId)).firstOrNull() }
                ?.takeIf { it.namespaceId == request.callerNamespaceId }
        return case ?: refuse(CaseShareRefusal.NOT_FOUND, "No such case, or you may not share it.")
    }

    /**
     * Tells the users the share really added. The caller is never in [entries]; a user already on the case before is a
     * role change, not an addition. Never throws: the share is done.
     */
    private fun notifyAdded(
        request: CaseShareRequest,
        case: Case,
        entries: List<Pair<String, PermissionRelation?>>,
        onCaseBefore: Set<String>,
        applied: Set<String>,
    ) {
        try {
            val added =
                entries
                    .mapNotNull { (userId, role) ->
                        role?.takeIf { userId !in onCaseBefore && userId in applied }?.let { UUID.fromString(userId) to it }
                    }.toMap()
            val initiator = added.takeIf { it.isNotEmpty() }?.let { userService.findByIds(listOf(request.callerUserId)).firstOrNull() }
            when {
                added.isEmpty() -> Unit
                initiator == null ->
                    logger.warn { "[CaseSharing] initiator ${request.callerUserId} not found: no notification sent" }
                else -> caseAddedNotifier.notifyAdded(case, initiator, added)
            }
        } catch (e: Exception) {
            logger.warn(e) { "[CaseSharing] could not notify the users added to case ${request.caseId}" }
        }
    }

    /** Each entry with the user it designates; an entry matching no active user refuses the whole share. */
    private fun resolveUsers(members: List<CaseShareEntry>): List<Pair<User, PermissionRelation>> {
        val userIds = members.mapNotNull { it.userId }.toSet()
        val externalIds = members.mapNotNull { it.externalId }.toSet()
        val byId =
            userIds
                .takeIf { it.isNotEmpty() }
                ?.let { ids -> userService.findByIds(ids.toList()).associateBy { it.id } }
                .orEmpty()
        val byExternalId =
            externalIds
                .takeIf { it.isNotEmpty() }
                ?.let { ids -> userService.findByExternalIds(ids).associateBy { it.externalId } }
                .orEmpty()

        val resolved =
            members.map { entry ->
                entry to (entry.userId?.let { byId[it] } ?: entry.externalId?.let { byExternalId[it] })
            }
        val unknown = resolved.filter { it.second == null }.map { (entry, _) -> entry.userId?.toString() ?: entry.externalId }
        if (unknown.isNotEmpty()) {
            refuse(CaseShareRefusal.UNKNOWN_USER, "Unknown user(s), nothing was shared: ${unknown.joinToString()}")
        }
        return resolved.mapNotNull { (entry, user) -> user?.let { it to entry.role } }
    }

    /**
     * The (userId, role) pairs to apply: one per user, ADMIN winning when a user is given with both roles, and
     * the caller left out.
     */
    private fun toShareEntries(
        request: CaseShareRequest,
        users: List<Pair<User, PermissionRelation>>,
    ): List<Pair<String, PermissionRelation?>> {
        val entries =
            users
                .filter { (user, _) -> user.id != request.callerUserId }
                .groupBy({ it.first.id }, { it.second })
                .map { (userId, roles) ->
                    userId.toString() to (PermissionRelation.ADMIN.takeIf { it in roles } ?: PermissionRelation.MEMBER)
                }
        if (entries.isEmpty()) {
            refuse(CaseShareRefusal.NOTHING_TO_SHARE, "The only user given is yourself.")
        }
        return entries
    }

    /** Logs and throws the refusal: the business rule that failed, before anything is written. */
    private fun refuse(
        reason: CaseShareRefusal,
        message: String,
    ): Nothing {
        logger.info { "[CaseSharing] refused ($reason): $message" }
        throw CaseShareRefusedException(reason = reason, message = message)
    }

    companion object : KLogging()
}

/**
 * What the `ShareCase` tool asks for: give [members] their role on [caseId].
 *
 * The `caller*` fields come from the run, never from LLM input.
 */
data class CaseShareRequest(
    val callerUserId: UUID,
    val callerNamespaceId: UUID,
    val caseId: UUID,
    val members: List<CaseShareEntry>,
)

/** One user to share with, designated by exactly one of [userId] or [externalId], and the [role] to give. */
data class CaseShareEntry(
    val userId: UUID?,
    val externalId: String?,
    val role: PermissionRelation,
)

/** Why a share was refused: a business rule, never a failure. The name is the stable `errorType` of the tool. */
enum class CaseShareRefusal {
    /** The case does not exist, is in another namespace, or the caller may not share it: the three look the same. */
    NOT_FOUND,

    /** A user given matches no active user. */
    UNKNOWN_USER,

    /** A user to invite holds no relation on the namespace of the case. */
    NOT_IN_NAMESPACE,

    /** Once the caller's own entry is dropped, nobody is left. */
    NOTHING_TO_SHARE,

    /** ADMIN was asked for a guest of the case: someone with no relation on the namespace can only be MEMBER. */
    GUEST_CANNOT_BE_ADMIN,
}

/**
 * A share refused by a business rule of [CaseSharingService], decided before anything is written. [reason] is the
 * `errorType` the tool reports; [message] is safe to show to the LLM. Like [CaseStarterRefusedException], it is
 * control flow and carries no stack trace.
 */
class CaseShareRefusedException(
    val reason: CaseShareRefusal,
    override val message: String,
) : RuntimeException(message, null, false, false)
