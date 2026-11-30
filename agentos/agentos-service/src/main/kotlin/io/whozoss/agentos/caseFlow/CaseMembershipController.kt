package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.membership.findGuestAdmins
import io.whozoss.agentos.membership.findInviteesOutsideNamespace
import io.whozoss.agentos.membership.requireNoDuplicateUserIds
import io.whozoss.agentos.membership.resolveMembers
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.membership.CaseGuestInviteRequest
import io.whozoss.agentos.sdk.api.membership.MemberItem
import io.whozoss.agentos.sdk.api.membership.MembershipApi
import io.whozoss.agentos.sdk.api.user.UserMembershipRole
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Membership endpoints for [Case]: list members and delta-update their roles.
 *
 * Routes:
 * - `GET  /api/cases/{entityId}/members` — list users with direct ADMIN/MEMBER relation
 * - `PATCH /api/cases/{entityId}/members` — delta update (add / change role / revoke)
 * - `POST /api/cases/{entityId}/guests` — invite a user outside the case's namespace, as a guest
 *
 * Authorization:
 * - GET: Case READ; `@HideOnAccessDenied` converts 403 → 404
 * - PATCH: Case WRITE (case ADMIN); self-modification entries are silently filtered to prevent
 *   callers from revoking or demoting themselves. Invitees must already hold a relation
 *   (ADMIN or MEMBER) on the case's namespace, whoever the caller (super-admins included);
 *   changing the role of an existing case member or revoking one needs no namespace check.
 *   Violations are rejected with 422. A guest (see below) can only be MEMBER: giving ADMIN to one is rejected
 *   with 422 too.
 * - POST guests: Case WRITE, `@HideOnAccessDenied`. The only way to add a user who holds no role on the namespace.
 *
 * Guests: a case member with no relation on the case's namespace who is not a super-admin (computed by
 * [io.whozoss.agentos.membership.findGuests], flagged by [MemberItem.guest]). A guest can only be MEMBER, so they
 * never hold Case WRITE. The guest invitation is a separate endpoint, deliberately not a method of [MembershipApi]:
 * external consumers implement that SDK interface as Feign clients, and a new abstract method would break them.
 *
 * Delta semantics: only listed users are affected; users absent from the list are
 * untouched. A null role means revoke. Non-existent userIds are silently skipped
 * (the Cypher MATCH on User filters them at the persistence layer).
 */
@RestController
@RequestMapping("/api/cases", produces = [MediaType.APPLICATION_JSON_VALUE])
class CaseMembershipController(
    private val caseService: CaseService,
    private val userService: UserService,
    private val permissionService: PermissionService,
) : MembershipApi {

    @GetMapping("/{entityId}/members")
    @PreAuthorize("hasPermission(#entityId, 'Case', 'READ')")
    @HideOnAccessDenied
    override fun getMembers(
        @PathVariable entityId: UUID,
    ): List<MemberItem> {
        val case = caseService.getById(entityId)
        return resolveMembers(entityId, EntityType.CASE, permissionService, userService, case.namespaceId)
    }

    /**
     * PATCH /api/cases/{entityId}/members — delta membership update.
     *
     * Entries targeting the current caller are silently filtered to prevent
     * self-modification (promotion, demotion, or revocation).
     * Non-existent userIds are silently skipped.
     * Returns the resulting membership list after the update.
     */
    @PatchMapping("/{entityId}/members", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#entityId, 'Case', 'WRITE')")
    @HideOnAccessDenied
    override fun updateMembers(
        @PathVariable entityId: UUID,
        @RequestBody members: List<UserMembershipRole>,
    ): List<MemberItem> {
        requireNoDuplicateUserIds(members)
        val case = caseService.getById(entityId)
        val currentUserId = userService.getCurrentUser().id
        val caseIdStr = entityId.toString()

        val filtered = members.filter { it.userId != currentUserId }
        if (filtered.size < members.size) {
            logger.info { "Filtered out self-modification entry for user $currentUserId on case $entityId" }
        }

        val entries = filtered.map { entry ->
            entry.userId.toString() to entry.role?.let { PermissionRelation.valueOf(it) }
        }

        requireInviteesInNamespace(case, caseIdStr, entries)
        requireNoGuestAdmin(case, entries)

        if (entries.isNotEmpty()) {
            permissionService.applyShareBatch(EntityType.CASE, caseIdStr, entries)
            logger.info { "Case $entityId members updated by $currentUserId — ${entries.size} entry(ies) applied" }
        }

        return resolveMembers(entityId, EntityType.CASE, permissionService, userService, case.namespaceId)
    }

    /**
     * POST /api/cases/{entityId}/guests — invites a user who may hold no role on the case's namespace, as a MEMBER.
     *
     * Every refusal comes before any write: 400 without the risk acknowledgement or with a blank id, 404 for an
     * unknown case, 422 for an unknown user (users are never auto-created) or for the caller. A user already on the
     * case is left as is (an ADMIN is never downgraded). Returns the resulting members.
     */
    @PostMapping("/{entityId}/guests", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#entityId, 'Case', 'WRITE')")
    @HideOnAccessDenied
    fun inviteGuest(
        @PathVariable entityId: UUID,
        @RequestBody request: CaseGuestInviteRequest,
    ): List<MemberItem> {
        if (!request.acknowledgedNamespaceRisk) {
            throw BadRequestException("The namespace risk must be acknowledged before inviting a guest")
        }
        val externalId = request.externalId.trim()
        if (externalId.isEmpty()) throw BadRequestException("The externalId of the guest must not be blank")

        val case = caseService.getById(entityId)
        val target =
            userService.findByExternalId(externalId)
                ?: throw UnprocessableEntityException(
                    "No AgentOS user with this id: they must sign in once before a case can be shared with them",
                )
        val caller = userService.getCurrentUser()
        if (target.id == caller.id) throw UnprocessableEntityException("You are already on the case")

        val targetIdStr = target.id.toString()
        val caseIdStr = entityId.toString()
        val alreadyOnCase =
            permissionService.listRelationsForUsers(EntityType.CASE, caseIdStr, listOf(targetIdStr)).isNotEmpty()
        if (!alreadyOnCase) {
            permissionService.applyShareBatch(EntityType.CASE, caseIdStr, listOf(targetIdStr to PermissionRelation.MEMBER))
            logger.info { "Case $entityId: user $targetIdStr invited by ${caller.id} as MEMBER (guest invitation)" }
        }
        return resolveMembers(entityId, EntityType.CASE, permissionService, userService, case.namespaceId)
    }

    /** Rejects (422) any entry giving ADMIN to a guest of the case: a guest can only be MEMBER. */
    private fun requireNoGuestAdmin(
        case: Case,
        entries: List<Pair<String, PermissionRelation?>>,
    ) {
        val guestAdmins = findGuestAdmins(case.namespaceId, entries, permissionService, userService)
        if (guestAdmins.isNotEmpty()) {
            throw UnprocessableEntityException(
                "A guest of the case (outside its namespace) can only be a MEMBER: ${guestAdmins.joinToString()}",
            )
        }
    }

    /**
     * Rejects (422) any entry granting a role to a user who is not yet on the case
     * and holds no relation on the case's namespace. Lookups are skipped when no entry
     * could add a new user (role changes and revocations only).
     */
    private fun requireInviteesInNamespace(
        case: Case,
        caseIdStr: String,
        entries: List<Pair<String, PermissionRelation?>>,
    ) {
        val outsiders =
            findInviteesOutsideNamespace(EntityType.CASE, caseIdStr, case.namespaceId, entries, permissionService)
        if (outsiders.isNotEmpty()) {
            throw UnprocessableEntityException(
                "Only members of the case's namespace can be invited: ${outsiders.joinToString()}",
            )
        }
    }

    companion object : KLogging()
}
