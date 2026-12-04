package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.membership.findGuests
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.user.UserService
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * The single predicate "is this user a guest of this case": a user holding no relation on the case's namespace and
 * not a super-admin (see [findGuests]). A guest is computed, never stored.
 *
 * It injects [CaseRepository], not [CaseService], so that it never closes the
 * `CaseService -> AgentService -> plugins` cycle (same constraint as `CaseSharingService`).
 */
@Component
class CaseGuestPolicy(
    private val caseRepository: CaseRepository,
    private val permissionService: PermissionService,
    private val userService: UserService,
) {
    /** Whether [userId] is a guest of [caseId]. False when the case or the user is unknown. */
    fun isGuest(
        userId: UUID,
        caseId: UUID,
    ): Boolean {
        val case = caseRepository.findByIds(listOf(caseId)).firstOrNull()
        val user = userService.findByIds(listOf(userId)).firstOrNull()
        return case != null && user != null && userId in findGuests(case.namespaceId, listOf(user), permissionService)
    }
}
