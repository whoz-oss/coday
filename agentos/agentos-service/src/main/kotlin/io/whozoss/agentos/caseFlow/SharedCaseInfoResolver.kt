package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.membership.findGuests
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * What the "Shared with me" list says about one case, from the point of view of the caller.
 *
 * @property sharedBy display name of the person who shared the case with the caller, null when nobody is found
 * @property guest whether the caller is a guest of the case: no role on its namespace (see [findGuests])
 * @property namespaceName name of the namespace of the case, only when the caller can read the namespace
 */
data class SharedCaseInfo(
    val sharedBy: String?,
    val guest: Boolean,
    val namespaceName: String?,
)

/**
 * Resolves, for the cases shared with a caller, who shared them, whether the caller is a guest of them and the name of
 * their namespace when the caller may read it.
 *
 * It injects [UserService], [NamespaceService] and [PermissionService], not [CaseService], so that it never closes the
 * `CaseService -> AgentService -> plugins` cycle (same constraint as [CaseGuestPolicy]).
 *
 * Lookups are batched: one user lookup for every sharer, and one guest and one read check per distinct namespace.
 * Only a legacy case, whose creator was never recorded, costs one more lookup of its own: the number of such cases
 * only goes down over time.
 */
@Component
class SharedCaseInfoResolver(
    private val permissionService: PermissionService,
    private val userService: UserService,
    private val namespaceService: NamespaceService,
) {
    /** The [SharedCaseInfo] of each of [cases], by case id. */
    fun resolve(
        caller: User,
        cases: List<Case>,
    ): Map<UUID, SharedCaseInfo> {
        val sharerIds = cases.associate { it.id to sharerOf(caller, it) }
        val sharerNames =
            sharerIds.values
                .filterNotNull()
                .distinct()
                .takeIf { it.isNotEmpty() }
                ?.let { ids -> userService.findByIds(ids).associate { it.id to it.displayName() } }
                .orEmpty()
        val namespaceIds = cases.map { it.namespaceId }.distinct()
        val guestIn = namespaceIds.associateWith { caller.id in findGuests(it, listOf(caller), permissionService) }
        val readable =
            namespaceIds.filter {
                permissionService.hasPermission(caller.id.toString(), EntityType.NAMESPACE, it.toString(), Action.READ)
            }
        val namespaceNames =
            readable
                .takeIf { it.isNotEmpty() }
                ?.let { ids -> namespaceService.findByIds(ids).associate { it.id to it.name } }
                .orEmpty()
        return cases.associate { case ->
            case.id to
                SharedCaseInfo(
                    sharedBy = sharerIds[case.id]?.let { sharerNames[it] },
                    guest = guestIn[case.namespaceId] == true,
                    namespaceName = namespaceNames[case.namespaceId],
                )
        }
    }

    /**
     * The user who shared [case] with [caller]: its creator. A legacy case has none recorded, so it is the first
     * ADMIN of the case who is not the caller; null when there is none.
     */
    private fun sharerOf(
        caller: User,
        case: Case,
    ): UUID? =
        case.metadata.createdBy
            ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
            ?: permissionService
                .listUsersWithPermission(EntityType.CASE, case.id.toString(), PermissionRelation.ADMIN)
                .mapNotNull { runCatching { UUID.fromString(it) }.getOrNull() }
                .firstOrNull { it != caller.id }
}
