package io.whozoss.agentos.project

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ResourceNotFoundException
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
import io.whozoss.agentos.sdk.api.membership.MemberItem
import io.whozoss.agentos.sdk.api.membership.MembershipApi
import io.whozoss.agentos.sdk.api.project.ProjectGuestInviteRequest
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
 * Membership endpoints of a [Project]: list members, delta-update their roles, invite a guest.
 *
 * Routes:
 * - `GET   /api/projects/{entityId}/members`: Project READ, `@HideOnAccessDenied`.
 * - `PATCH /api/projects/{entityId}/members`: Project WRITE (project ADMIN, namespace ADMIN). The caller's own entry is
 *   silently ignored. A user who is not on the project yet must hold a relation on its namespace (422 otherwise, with a
 *   pointer to the guest invitation). A guest can only be MEMBER (422 for ADMIN).
 * - `POST  /api/projects/{entityId}/guests`: Project WRITE. The only way to add a user with no relation on the namespace.
 * - `GET   /api/projects/{entityId}/guest-candidates?query=`: Project WRITE, `@HideOnAccessDenied`. Bounded like the
 *   case one: at least [MIN_GUEST_QUERY_LENGTH] characters, at most [MAX_GUEST_CANDIDATES] results.
 *
 * Same structure as [io.whozoss.agentos.caseFlow.CaseMembershipController]. A guest of a project is a member with no
 * relation on the namespace, flagged by [MemberItem.guest].
 */
@RestController
@RequestMapping("/api/projects", produces = [MediaType.APPLICATION_JSON_VALUE])
class ProjectMembershipController(
    private val projectService: ProjectService,
    private val userService: UserService,
    private val permissionService: PermissionService,
) : MembershipApi {
    @GetMapping("/{entityId}/members")
    @PreAuthorize("hasPermission(#entityId, 'Project', 'READ')")
    @HideOnAccessDenied
    override fun getMembers(
        @PathVariable entityId: UUID,
    ): List<MemberItem> = membersOf(requireProject(entityId))

    @PatchMapping("/{entityId}/members", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#entityId, 'Project', 'WRITE')")
    @HideOnAccessDenied
    override fun updateMembers(
        @PathVariable entityId: UUID,
        @RequestBody members: List<UserMembershipRole>,
    ): List<MemberItem> {
        requireNoDuplicateUserIds(members)
        val project = requireProject(entityId)
        val callerId = userService.getCurrentUser().id
        val entries =
            members
                .filter { it.userId != callerId }
                .map { entry -> entry.userId.toString() to entry.role?.let { PermissionRelation.valueOf(it) } }

        val outsiders =
            findInviteesOutsideNamespace(EntityType.PROJECT, entityId.toString(), project.namespaceId, entries, permissionService)
        if (outsiders.isNotEmpty()) {
            throw UnprocessableEntityException(
                "Only members of the project's namespace can be added as members, others can only be invited as a guest: " +
                    outsiders.joinToString(),
            )
        }
        val guestAdmins = findGuestAdmins(project.namespaceId, entries, permissionService, userService)
        if (guestAdmins.isNotEmpty()) {
            throw UnprocessableEntityException(
                "A guest of the project (outside its namespace) can only be a MEMBER: ${guestAdmins.joinToString()}",
            )
        }

        if (entries.isNotEmpty()) {
            val applied = permissionService.applyShareBatch(EntityType.PROJECT, entityId.toString(), entries)
            logger.info { "Project $entityId members updated by $callerId: ${entries.size} entry(ies), ${applied.size} applied" }
        }
        return membersOf(project)
    }

    /**
     * POST /api/projects/{entityId}/guests: invites a user who may hold no role on the namespace, as a MEMBER.
     *
     * Every refusal comes before any write: 400 without the risk acknowledgement or with a blank id, 404 for an unknown
     * project, 422 for an unknown user or for the caller. A user already on the project is left as is (an ADMIN is
     * never downgraded).
     */
    @PostMapping("/{entityId}/guests", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#entityId, 'Project', 'WRITE')")
    @HideOnAccessDenied
    fun inviteGuest(
        @PathVariable entityId: UUID,
        @RequestBody request: ProjectGuestInviteRequest,
    ): List<MemberItem> {
        if (!request.acknowledgedRisk) {
            throw BadRequestException("The risk must be acknowledged before inviting a guest")
        }
        val externalId = request.externalId.trim()
        if (externalId.isEmpty()) throw BadRequestException("The externalId of the guest must not be blank")

        val project = requireProject(entityId)
        val target =
            userService.findByExternalId(externalId)
                ?: throw UnprocessableEntityException(
                    "No AgentOS user with this id: they must sign in once before they can be invited to a project",
                )
        val caller = userService.getCurrentUser()
        if (target.id == caller.id) throw UnprocessableEntityException("You are already on the project")

        val targetIdStr = target.id.toString()
        val alreadyOnProject =
            permissionService.listRelationsForUsers(EntityType.PROJECT, entityId.toString(), listOf(targetIdStr)).isNotEmpty()
        if (!alreadyOnProject) {
            permissionService.applyShareBatch(EntityType.PROJECT, entityId.toString(), listOf(targetIdStr to PermissionRelation.MEMBER))
            logger.info { "Project $entityId: user $targetIdStr invited by ${caller.id} as MEMBER (guest invitation)" }
        }
        return membersOf(project)
    }

    /**
     * GET /api/projects/{entityId}/guest-candidates: users of the platform who could be invited as guests: no relation
     * on the namespace, not a super-admin, not on the project yet, not the caller. An empty list, without any lookup,
     * for a query shorter than [MIN_GUEST_QUERY_LENGTH] characters once trimmed.
     */
    @GetMapping("/{entityId}/guest-candidates")
    @PreAuthorize("hasPermission(#entityId, 'Project', 'WRITE')")
    @HideOnAccessDenied
    fun searchGuestCandidates(
        @PathVariable entityId: UUID,
        @RequestParam(defaultValue = "") query: String,
    ): List<CaseGuestCandidate> {
        val trimmed = query.trim()
        return when {
            trimmed.length < MIN_GUEST_QUERY_LENGTH -> emptyList()
            else -> {
                val project = requireProject(entityId)
                val callerId = userService.getCurrentUser().id
                val found = userService.search(trimmed, GUEST_SEARCH_FETCH_LIMIT).filter { it.id != callerId }
                val onProject =
                    found
                        .takeIf { it.isNotEmpty() }
                        ?.let { users ->
                            permissionService
                                .listRelationsForUsers(EntityType.PROJECT, entityId.toString(), users.map { it.id.toString() })
                                .keys
                        }.orEmpty()
                val outsiders = found.filter { it.id.toString() !in onProject }
                val guestIds = findGuests(project.namespaceId, outsiders, permissionService)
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

    private fun requireProject(id: UUID): Project =
        projectService.findById(id) ?: throw ResourceNotFoundException("Project not found: $id")

    private fun membersOf(project: Project): List<MemberItem> =
        resolveMembers(project.id, EntityType.PROJECT, permissionService, userService, project.namespaceId)

    companion object : KLogging() {
        /** Shortest trimmed query the guest-candidate search accepts: below it, no lookup and an empty result. */
        const val MIN_GUEST_QUERY_LENGTH = 2

        /** Most candidates returned by the guest-candidate search. */
        const val MAX_GUEST_CANDIDATES = 20

        /** Users read from the directory before filtering, so that exclusions rarely leave fewer than the maximum. */
        const val GUEST_SEARCH_FETCH_LIMIT = 50
    }
}
