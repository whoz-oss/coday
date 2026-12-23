package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.membership.findGuestAdmins
import io.whozoss.agentos.membership.findGuests
import io.whozoss.agentos.membership.findInviteesOutsideNamespace
import io.whozoss.agentos.membership.requireNoDuplicateUserIds
import io.whozoss.agentos.membership.resolveMembers
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.membership.CaseGuestCandidate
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
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Membership endpoints for [Case]: list members and delta-update their roles.
 *
 * Routes:
 * - `GET  /api/cases/{entityId}/members` — list users with direct ADMIN/MEMBER relation
 * - `PATCH /api/cases/{entityId}/members` — delta update (add / change role / revoke)
 * - `POST /api/cases/{entityId}/guests` — invite a user outside the case's namespace, as a guest
 * - `GET  /api/cases/{entityId}/guest-candidates?query=` — search the platform's users who could be invited as guests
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
 * - GET guest-candidates: Case WRITE, `@HideOnAccessDenied` (404 otherwise). It is the only directory search a
 *   non-super-admin can reach, hence bounded: at least [MIN_GUEST_QUERY_LENGTH] characters, at most
 *   [MAX_GUEST_CANDIDATES] results, only users who would be guests of the case and are not on it yet, and
 *   only the minimal fields of [CaseGuestCandidate].
 *
 * Guests: a case member with no relation on the case's namespace who is not a super-admin (computed by
 * [io.whozoss.agentos.membership.findGuests], flagged by [MemberItem.guest]). A guest can only be MEMBER, so they
 * never hold Case WRITE. The guest invitation and the candidate search are separate endpoints, deliberately not
 * methods of [MembershipApi]:
 * external consumers implement that SDK interface as Feign clients, and a new abstract method would break them.
 *
 * Project cases: a case of a project is shared with the people of the project only. PATCH refuses (422) a new user who
 * holds no relation on the project, before the namespace rule; `POST guests` is refused (422): the guest is invited on
 * the project; `guest-candidates` is empty. Namespace-level cases are unchanged.
 *
 * Delta semantics: only listed users are affected; users absent from the list are
 * untouched. A null role means revoke. Non-existent userIds are silently skipped
 * (the Cypher MATCH on User filters them at the persistence layer).
 *
 * Notifications: once a grant is applied, each user who was **newly added** (no relation on the case before, not the
 * caller) is notified through [CaseAddedNotifier]. A role change and a revocation are not additions. The notification
 * is best-effort and comes after the write: it never changes the outcome of the grant.
 */
@RestController
@RequestMapping("/api/cases", produces = [MediaType.APPLICATION_JSON_VALUE])
class CaseMembershipController(
    private val caseService: CaseService,
    private val userService: UserService,
    private val permissionService: PermissionService,
    private val caseAddedNotifier: CaseAddedNotifier,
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
     * The MAINTAINER role exists on namespaces only: any entry carrying it is rejected with 422 before any write.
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
        if (members.any { it.role == PermissionRelation.MAINTAINER.name }) {
            throw UnprocessableEntityException("The MAINTAINER role exists on namespaces only, not on cases")
        }
        val case = caseService.getById(entityId)
        val caller = userService.getCurrentUser()
        val currentUserId = caller.id
        val caseIdStr = entityId.toString()

        val filtered = members.filter { it.userId != currentUserId }
        if (filtered.size < members.size) {
            logger.debug { "Filtered out self-modification entry for user $currentUserId on case $entityId" }
        }

        val entries = filtered.map { entry ->
            entry.userId.toString() to entry.role?.let { PermissionRelation.valueOf(it) }
        }

        requireInviteesInProject(case, caseIdStr, entries)
        requireInviteesInNamespace(case, caseIdStr, entries)
        requireNoGuestAdmin(case, entries)

        if (entries.isNotEmpty()) {
            // Read before the write: after it, nobody can tell who was already on the case.
            val onCaseBefore = relationsOnCase(caseIdStr, entries)
            val applied = permissionService.applyShareBatch(EntityType.CASE, caseIdStr, entries).toSet()
            logger.info { "Case $entityId members updated by $currentUserId — ${entries.size} entry(ies) applied" }
            newlyAdded(entries, onCaseBefore, applied)
                .takeIf { it.isNotEmpty() }
                ?.let { caseAddedNotifier.notifyAdded(case, caller, it) }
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
        if (case.projectId != null) {
            throw UnprocessableEntityException("This case belongs to a project: invite the guest on the project instead")
        }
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
            caseAddedNotifier.notifyAdded(case, caller, mapOf(target.id to PermissionRelation.MEMBER))
        }
        return resolveMembers(entityId, EntityType.CASE, permissionService, userService, case.namespaceId)
    }

    /**
     * GET /api/cases/{entityId}/guest-candidates — users of the platform who could be invited as guests.
     *
     * Returns an empty list, without any lookup, for a query shorter than [MIN_GUEST_QUERY_LENGTH] characters once
     * trimmed. Otherwise searches the platform's users (externalId, email, first and last name), then leaves out
     * the caller, the users already on the case, the members of the case's namespace and the super-admins (see
     * [findGuests]), and keeps at most [MAX_GUEST_CANDIDATES] in the search order.
     */
    @GetMapping("/{entityId}/guest-candidates")
    @PreAuthorize("hasPermission(#entityId, 'Case', 'WRITE')")
    @HideOnAccessDenied
    fun searchGuestCandidates(
        @PathVariable entityId: UUID,
        @RequestParam(defaultValue = "") query: String,
    ): List<CaseGuestCandidate> {
        val trimmed = query.trim()
        // A project case is shared with the people of its project only: nobody is a candidate.
        val case = trimmed.takeIf { it.length >= MIN_GUEST_QUERY_LENGTH }?.let { caseService.getById(entityId) }
        return when {
            case == null || case.projectId != null -> emptyList()
            else -> {
                val callerId = userService.getCurrentUser().id
                val found = userService.search(trimmed, GUEST_SEARCH_FETCH_LIMIT).filter { it.id != callerId }
                val onCase =
                    found
                        .takeIf { it.isNotEmpty() }
                        ?.let { users ->
                            permissionService
                                .listRelationsForUsers(EntityType.CASE, entityId.toString(), users.map { it.id.toString() })
                                .keys
                        }.orEmpty()
                val outsiders = found.filter { it.id.toString() !in onCase }
                val guestIds = findGuests(case.namespaceId, outsiders, permissionService)
                outsiders
                    .filter { it.id in guestIds }
                    .take(MAX_GUEST_CANDIDATES)
                    .map { user ->
                        CaseGuestCandidate(
                            id = user.id,
                            externalId = user.externalId,
                            email = user.email,
                            firstname = user.firstname,
                            lastname = user.lastname,
                        )
                    }
            }
        }
    }

    /** The users of the grants among [entries] who already hold a relation on the case; none looked up without a grant. */
    private fun relationsOnCase(
        caseIdStr: String,
        entries: List<Pair<String, PermissionRelation?>>,
    ): Set<String> =
        entries
            .filter { it.second != null }
            .map { it.first }
            .takeIf { it.isNotEmpty() }
            ?.let { ids -> permissionService.listRelationsForUsers(EntityType.CASE, caseIdStr, ids).keys }
            .orEmpty()

    /** The grants of [entries] that really added a user: applied, and nobody on the case before. */
    private fun newlyAdded(
        entries: List<Pair<String, PermissionRelation?>>,
        onCaseBefore: Set<String>,
        applied: Set<String>,
    ): Map<UUID, PermissionRelation> =
        entries
            .mapNotNull { (userId, role) -> role?.takeIf { userId !in onCaseBefore && userId in applied }?.let { userId to it } }
            .associate { (userId, role) -> UUID.fromString(userId) to role }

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
     * Rejects (422) any entry granting a role to a user who is not yet on a project case and holds no relation on its
     * project: a direct relation on a project case grants nothing to somebody outside the project. Nothing to check for
     * a namespace-level case.
     */
    private fun requireInviteesInProject(
        case: Case,
        caseIdStr: String,
        entries: List<Pair<String, PermissionRelation?>>,
    ) {
        val projectId = case.projectId ?: return
        val outsiders =
            findInviteesOutsideProject(caseIdStr, projectId, entries)
        if (outsiders.isNotEmpty()) {
            throw UnprocessableEntityException(
                "NOT_IN_PROJECT: only members of the project of the case can be added to it: ${outsiders.joinToString()}",
            )
        }
    }

    /** The new users granted a role by [entries] who hold no relation on the project [projectId]. */
    private fun findInviteesOutsideProject(
        caseIdStr: String,
        projectId: UUID,
        entries: List<Pair<String, PermissionRelation?>>,
    ): List<String> {
        val grantedIds = entries.filter { it.second != null }.map { it.first }
        val newIds =
            grantedIds
                .takeIf { it.isNotEmpty() }
                ?.let { ids -> ids - permissionService.listRelationsForUsers(EntityType.CASE, caseIdStr, ids).keys }
                .orEmpty()
        return newIds
            .takeIf { it.isNotEmpty() }
            ?.let { ids -> ids - permissionService.listRelationsForUsers(EntityType.PROJECT, projectId.toString(), ids).keys }
            .orEmpty()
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

    companion object : KLogging() {
        /** Shortest trimmed query the guest-candidate search accepts: below it, no lookup and an empty result. */
        const val MIN_GUEST_QUERY_LENGTH = 2

        /** Most candidates returned by the guest-candidate search. */
        const val MAX_GUEST_CANDIDATES = 20

        /** Users read from the directory before filtering, so that exclusions rarely leave fewer than the maximum. */
        const val GUEST_SEARCH_FETCH_LIMIT = 50
    }
}
