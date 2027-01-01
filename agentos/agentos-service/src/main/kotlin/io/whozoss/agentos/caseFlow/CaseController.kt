package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.caseEvent.CaseEventService
import io.swagger.v3.oas.annotations.Operation
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.logging.warnSafe
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.FavoriteService
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.project.ProjectService
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.case.AddMessageRequest
import io.whozoss.agentos.sdk.api.case.CaseApi
import io.whozoss.agentos.sdk.api.case.CaseDto
import io.whozoss.agentos.sdk.api.case.CaseModelRequest
import io.whozoss.agentos.sdk.api.case.CaseMessageMode
import io.whozoss.agentos.sdk.api.case.CaseReasoningEffortRequest
import io.whozoss.agentos.sdk.api.case.ListByUserInNamespaceRequest
import io.whozoss.agentos.sdk.api.case.RewindCaseRequest
import io.whozoss.agentos.sdk.api.case.UnreadCountResponse
import io.whozoss.agentos.sdk.api.project.ProjectVisibility
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import jakarta.validation.Valid
import mu.KLogging
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.util.UUID
import io.whozoss.agentos.sdk.api.common.GetByIdsRequest as SdkGetByIdsRequest

/**
 * REST API for managing [Case] entities. Implements [CaseApi] so external consumers
 * can declare a Feign client against the SDK interface.
 *
 * Authorization declared via `@PreAuthorize`:
 * - READ on Case: namespace ADMIN (transitive) OR direct ADMIN/MEMBER on the case (FR15)
 * - WRITE/DELETE on Case: same permission model
 * - CREATE: namespace **READ** (FR — a MEMBER can create their own case;
 *   the ADMIN/MEMBER grant on the new case is auto-applied in the body)
 *
 * [userService] and [permissionService] are used for two non-authorization concerns:
 * (1) the auto-ADMIN grant on the new case after create, (2) the fast-path branch in
 * [listByParent] (namespace ADMIN → unfiltered listing).
 */
@RestController
@RequestMapping(
    "/api/cases",
    produces = [MediaType.APPLICATION_JSON_VALUE],
)
class CaseController(
    private val caseService: CaseService,
    private val caseEventService: CaseEventService,
    private val namespaceService: NamespaceService,
    private val userService: UserService,
    private val permissionService: PermissionService,
    private val favoriteService: FavoriteService,
    private val caseReadService: CaseReadService,
    private val caseListUpdateBroadcaster: NamespaceCaseListUpdateBroadcaster,
    private val projectService: ProjectService,
    private val projectAccessPolicy: ProjectAccessPolicy,
    /**
     * Builds the session context of a message typed by a client ([MessageSessionContext]). Optional, like the other
     * late additions: a controller built without it still drops every key a client may not post, and adds no identity.
     */
    private val messageSessionContext: MessageSessionContext? = null,
) : CaseApi {
    @GetMapping("/{id}")
    @PreAuthorize("hasPermission(#id, 'Case', 'READ')")
    @HideOnAccessDenied
    override fun getById(
        @PathVariable id: UUID,
    ): CaseDto = caseService.getById(id).withCallerMeta(userService.getCurrentUser().id.toString())

    /**
     * POST /api/cases/by-ids — the cases among the given ids that the caller may read.
     *
     * The read permission is checked for the whole set in one batch query, before any case is loaded, and an id that
     * is unknown, deleted or not readable is simply absent from the answer: the three cannot be told apart. Deleted
     * cases are never returned, whatever [SdkGetByIdsRequest.withRemoved] says: the field stays in the request for
     * compatibility and is ignored here.
     */
    @PostMapping("/by-ids", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("isAuthenticated()")
    override fun getByIds(
        @RequestBody request: SdkGetByIdsRequest,
    ): List<CaseDto> {
        val userId = userService.getCurrentUser().id.toString()
        val readable = permissionService.readableIds(userId, EntityType.CASE, request.ids.map { it.toString() })
        return caseService
            .findByIds(request.ids.filter { it.toString() in readable }, withRemoved = false)
            .withCallerMeta(userId)
    }

    /**
     * GET /api/cases/by-parentId/{parentId} — list cases in a namespace.
     *
     * Two performance paths:
     * 1. Namespace ADMIN → unfiltered listing (single query, no per-case check).
     * 2. Otherwise → permission-filtered listing via [CaseService.findAccessibleByUserInNamespace]
     *    which respects FR15 (MEMBERs see only their own cases or those they were directly
     *    granted READ on).
     *
     * The case list of the UI uses this endpoint when a namespace administrator sees all the cases, either by
     * choosing "All" or because the namespace shows them all
     * ([io.whozoss.agentos.namespace.NamespaceService.resolveAdminCaseListing], `agentos.case.admin-case-listing-default`).
     * That setting only drives the drawer: the authorization and the paths above do not depend on it. In that
     * listing a case the caller has no direct relation on has no `role`.
     */
    @GetMapping("/by-parentId/{parentId}")
    @PreAuthorize("hasPermission(#parentId, 'Namespace', 'READ')")
    override fun listByParent(
        @PathVariable parentId: UUID,
    ): List<CaseDto> {
        val user = userService.getCurrentUser()
        val userId = user.id.toString()
        val isNamespaceAdmin =
            permissionService.hasPermission(
                userId = userId,
                entityType = EntityType.NAMESPACE,
                entityId = parentId.toString(),
                action = Action.WRITE,
            )
        val cases =
            if (isNamespaceAdmin) {
                logger.debug { "User $userId is namespace-ADMIN on $parentId — short-circuit list (no filtering)" }
                caseService.findByParent(parentId)
            } else {
                logger.debug { "User $userId not namespace-ADMIN on $parentId — using permission-filtered listing" }
                caseService.findAccessibleByUserInNamespace(user.id, parentId)
            }
        // The cases of a project are listed by /by-project/{projectId}, never with the namespace ones.
        return cases.filter { it.projectId == null }.withCallerMeta(userId)
    }

    /**
     * GET /api/cases/by-parentId/{parentId}/mine — list ONLY the cases in [parentId]
     * that the CURRENT user has a DIRECT [:ADMIN|MEMBER] relation with.
     *
     * Deliberately excludes the namespace-admin fast path AND namespace-admin
     * transitivity used by [listByParent]: every returned case is one the user can
     * star (star requires a direct user↔case edge). This powers the AgentOS drawer.
     *
     * Single-case access by URL is unchanged ([getById] gates on `hasPermission(#id,'Case','READ')`),
     * so admins/super-admins can still open a case they don't own.
     */
    @GetMapping("/by-parentId/{parentId}/mine")
    @PreAuthorize("hasPermission(#parentId, 'Namespace', 'READ')")
    override fun listMineByParent(
        @PathVariable parentId: UUID,
    ): List<CaseDto> {
        val user = userService.getCurrentUser()
        logger.debug { "Listing directly-related cases for user ${user.id} in namespace $parentId" }
        val cases = caseService.findConcerningUserInNamespace(user.id, parentId).filter { it.projectId == null }
        return cases.withCallerMeta(user.id.toString())
    }

    /**
     * GET /api/cases/by-project/{projectId} — every case of a project, sub-cases included, with the caller's meta.
     *
     * Project READ (any relation on the project, namespace ADMIN, super-admin); 404 for anybody else, so that the
     * existence of a project is not revealed. A guest of the project reads this list too.
     */
    @Operation(summary = "List the cases of a project", description = "Every case of the project, sub-cases included.")
    @GetMapping("/by-project/{projectId}")
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun listByProject(
        @PathVariable projectId: UUID,
    ): List<CaseDto> = caseService.findByProject(projectId).withCallerMeta(userService.getCurrentUser().id.toString())

    /**
     * Map domain [Case] to [CaseDto]s, enriching each with [userId]'s direct
     * relation (`role`), favorite flag, [CaseDto.readAt], and [CaseDto.lastMessageAt].
     *
     * Two batch queries resolve the whole set (no per-case round-trips):
     * - [FavoriteService.listDirectRelations] for role/favorite/readAt metadata
     * - [CaseEventService.findLastMessageTimestamps] for the last-message timestamp
     *   used by the frontend to sort and group conversations.
     *
     * Cases the user has no direct edge on get `role = null`, `favorite = false`,
     * and `readAt = null` (e.g. the namespace-admin fast path in [listByParent]).
     */
    private fun List<Case>.withCallerMeta(userId: String): List<CaseDto> {
        val starred = favoriteService.listDirectRelations(userId, EntityType.CASE)
        val lastMessageTimestamps = caseEventService.findLastMessageTimestamps(this.map { it.id })
        return this.map {
            val meta = starred[it.metadata.id.toString()]
            toDto(it).copy(
                favorite = meta?.favorite ?: false,
                role = meta?.relation?.name,
                readAt = meta?.readAt,
                lastMessageAt = lastMessageTimestamps[it.id],
            )
        }
    }

    private fun Case.withCallerMeta(userId: String): CaseDto = listOf(this).withCallerMeta(userId).first()

    /**
     * POST /api/cases — create a Case. Permission gate is namespace READ (a MEMBER may
     * create their own cases). After persistence, auto-grants ADMIN on the new case to
     * the creator (best-effort, non-transactional).
     */
    @PostMapping(consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#resource.namespaceId, 'Namespace', 'READ')")
    @ResponseStatus(HttpStatus.CREATED)
    override fun create(
        @Valid @RequestBody resource: CaseDto,
    ): CaseDto {
        val userId = userService.getCurrentUser().id.toString()
        resource.parentCaseId?.let { checkParentCasePermission(userId, it) }
        resource.projectId?.let { checkProjectForCreate(userService.getCurrentUser().id, it, resource.namespaceId) }
        val metadata = EntityMetadata(id = resource.id ?: UUID.randomUUID())
        val domain =
            Case(
                metadata = metadata,
                namespaceId = resource.namespaceId,
                status = CaseStatus.CREATED,
                title = resource.title ?: "Case ${metadata.id}",
                // Left unset when the caller gives none: the service materialises the inherited value.
                runCostThreshold = resource.runCostThreshold,
                reasoningEffort = resource.reasoningEffort,
                modelName = resource.modelName?.trim()?.takeIf { it.isNotEmpty() },
                delegation = resource.delegation ?: true,
                parentCaseId = resource.parentCaseId,
                // A sub-case takes its parent's project in the service, whatever is given here.
                projectId = resource.projectId,
            )
        val saved = caseService.create(domain, resource.worktree)
        val granted =
            runCatching {
                permissionService.grantPermission(
                    userId = userId,
                    entityType = EntityType.CASE,
                    entityId = saved.id.toString(),
                    relation = PermissionRelation.ADMIN,
                )
                logger.debug { "User $userId created case ${saved.id} with auto-ADMIN grant" }
            }.onFailure { e ->
                logger.warnSafe(e) {
                    "Auto-ADMIN grant failed for case ${saved.id} (user $userId) — case persisted. " +
                        "Recovery: a super-admin or namespace ADMIN must grant ADMIN on the case manually."
                }
            }.isSuccess
        if (granted) {
            caseListUpdateBroadcaster.publishCaseCreated(saved.namespaceId)
        }

        // Surface the creator's fresh direct relation so the UI enables ADMIN-only actions
        // (delete) on the new case immediately, without waiting for a list refresh to enrich it.
        // lastMessageAt is intentionally omitted: a newly created case has no messages yet,
        // so the field is always null and the query would be a wasted round-trip.
        val dto = toDto(saved)
        return if (granted) dto.copy(role = PermissionRelation.ADMIN.name) else dto
    }

    @PutMapping("/{id}", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#id, 'Case', 'WRITE')")
    override fun update(
        @PathVariable id: UUID,
        @Valid @RequestBody resource: CaseDto,
    ): CaseDto {
        // namespaceId and status are mass-assignment-guarded by edit: namespaceId is the
        // transitivity key for permissions; status is driven by the runtime lifecycle, not PUT.
        // The change is applied again to the fresh case if a concurrent write wins.
        val updated =
            caseService.edit(id) { existing ->
                existing.copy(
                    title = resource.title ?: existing.title,
                    // runCostThreshold: keep the existing value when the caller omits the field
                    // (null in DTO = not provided, not an explicit reset). An explicit reset to
                    // the inherited regime is not supported via PUT — the value materialised at
                    // creation is sticky. The enforcement mechanism raises the limit by writing
                    // a concrete value here when the user chooses to continue after a breach.
                    runCostThreshold = resource.runCostThreshold ?: existing.runCostThreshold,
                    // reasoningEffort is not changed here: an absent field must not erase the
                    // override, and null is a meaningful value. See setReasoningEffort.
                    // modelName is not changed here for the same reason. See setModel.
                    // delegation is not changed here: it is set at creation only.
                    // summary and summaryMessageCount are not changed here either: they belong to
                    // CaseSummaryService, a client cannot overwrite them.
                    // invitedAgentNames is not changed here either: see PUT /api/cases/{caseId}/agents
                    // (CaseAgentRoomController), which validates the agents.
                )
            }
        return updated.withCallerMeta(userService.getCurrentUser().id.toString())
    }

    /**
     * PUT /api/cases/{id}/reasoning-effort — set the case-level reasoning effort, or remove it with a
     * null value. Same permission as renaming the case.
     */
    @PutMapping("/{id}/reasoning-effort", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#id, 'Case', 'WRITE')")
    override fun setReasoningEffort(
        @PathVariable id: UUID,
        @RequestBody request: CaseReasoningEffortRequest,
    ): CaseDto {
        val updated = caseService.setReasoningEffort(id, request.reasoningEffort)
        logger.debug { "Case $id reasoning effort set to ${request.reasoningEffort}" }
        return updated.withCallerMeta(userService.getCurrentUser().id.toString())
    }

    /**
     * PUT /api/cases/{id}/model — set the case-level AI model override, or remove it with a null value. An unknown
     * model name is refused with 400. Same permission as renaming the case.
     */
    @PutMapping("/{id}/model", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#id, 'Case', 'WRITE')")
    override fun setModel(
        @PathVariable id: UUID,
        @RequestBody request: CaseModelRequest,
    ): CaseDto {
        val updated = caseService.setModel(id, request.modelName)
        logger.debug { "Case $id model set to ${request.modelName}" }
        return updated.withCallerMeta(userService.getCurrentUser().id.toString())
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasPermission(#id, 'Case', 'DELETE')")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    override fun delete(
        @PathVariable id: UUID,
    ) {
        if (!caseService.delete(id)) throw ResourceNotFoundException("Case not found: $id")
    }

    @GetMapping("/by-user/{userId}")
    override fun listByUser(
        @PathVariable userId: UUID,
    ): List<CaseDto> {
        logger.debug { "Listing cases for user $userId" }
        val caller = userService.getCurrentUser()
        val cases = caseService.findConcerningUser(userId).visibleToProjectsOf(userId, caller.id)
        // Enrich with caller's meta only when the caller is the target user;
        // otherwise the caller has no direct relation on these cases so favorite would always be false.
        return if (caller.id == userId) cases.withCallerMeta(caller.id.toString()) else cases.withLastMessageAt()
    }

    @GetMapping("/by-user/external/{externalId}")
    override fun listByUserExternalId(
        @PathVariable externalId: String,
    ): List<CaseDto> {
        val user =
            userService.findByExternalId(externalId)
                ?: throw ResourceNotFoundException("User not found: $externalId")
        logger.debug { "Listing cases for user ${user.id}" }
        val caller = userService.getCurrentUser()
        val cases = caseService.findConcerningUser(user.id).visibleToProjectsOf(user.id, caller.id)
        // Enrich with caller's meta only when the caller is the target user;
        // otherwise the caller has no direct relation on these cases so favorite would always be false.
        return if (caller.id == user.id) cases.withCallerMeta(caller.id.toString()) else cases.withLastMessageAt()
    }

    @PostMapping("/by-user/in-namespace", consumes = [MediaType.APPLICATION_JSON_VALUE])
    override fun listByUserInNamespace(
        @RequestBody request: ListByUserInNamespaceRequest,
    ): List<CaseDto> {
        val user =
            userService.findByExternalId(request.userExternalId)
                ?: throw ResourceNotFoundException("User not found: ${request.userExternalId}")
        val namespace =
            namespaceService.findByExternalId(request.namespaceExternalId)
                ?: throw ResourceNotFoundException("Namespace not found: ${request.namespaceExternalId}")
        logger.debug { "Listing cases for user ${user.id} in namespace ${namespace.id}" }
        val caller = userService.getCurrentUser()
        val cases = caseService.findConcerningUserInNamespace(user.id, namespace.id).filter { it.projectId == null }
        // Enrich with caller's meta only when the caller is the target user;
        // otherwise the caller has no direct relation on these cases so favorite would always be false.
        return if (caller.id == user.id) cases.withCallerMeta(caller.id.toString()) else cases.withLastMessageAt()
    }

    /**
     * POST /api/cases/{caseId}/messages — add a user message.
     *
     * `HUMAN` (team discussion, no agent runs) needs Case READ, so that a case MEMBER, a guest included, can chat
     * with the people of the case. Every other body (legacy, `AGENT`, answer to a question, re-run) can start an
     * agent turn and needs Case WRITE: refused with 403, and not hidden as a 404 since the caller can read the case.
     */
    @PostMapping("/{caseId}/messages")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    override fun addMessage(
        @PathVariable caseId: UUID,
        @RequestBody request: AddMessageRequest,
    ) {
        val user = userService.getCurrentUser()
        if (request.mode != CaseMessageMode.HUMAN &&
            !permissionService.hasPermission(user.id.toString(), EntityType.CASE, caseId.toString(), Action.WRITE)
        ) {
            throw AccessDeniedException("Only a case admin can address an agent")
        }
        logger.debug { "Adding message to case: $caseId" }
        val displayName =
            listOfNotNull(user.firstname, user.lastname)
                .joinToString(" ")
                .ifBlank { user.metadata.id.toString() }
        val userActor = Actor(id = user.metadata.id.toString(), displayName = displayName, role = ActorRole.USER)
        caseService.addMessage(
            actor = userActor,
            agentName = request.agentName,
            answerToEventId = request.answerToEventId,
            caseId = caseId,
            content = request.toMessageContent(),
            mode = request.mode,
            rerunOf = request.rerunOf,
            sessionContext = sessionContextOf(request.sessionContext, user, caseId),
        )
        logger.debug { "Message added to case: $caseId" }
    }

    /**
     * What the session context of a message typed by a client becomes: only the keys an instance allows a client to post,
     * and the identity of the sender written by the server, never taken from the request ([MessageSessionContext]).
     * A case that cannot be read here is left to the service, which answers it.
     */
    private fun sessionContextOf(
        posted: Map<String, Any?>?,
        user: io.whozoss.agentos.user.User,
        caseId: UUID,
    ): Map<String, Any?>? =
        when (val builder = messageSessionContext) {
            null -> acceptClientContext(posted, SessionContextKeys.DEFAULT_CLIENT_KEYS).takeIf { it.isNotEmpty() }
            else ->
                caseService.findById(caseId)?.let { builder.forUserMessage(posted, user, it.namespaceId) }
                    ?: acceptClientContext(posted, SessionContextKeys.DEFAULT_CLIENT_KEYS).takeIf { it.isNotEmpty() }
        }

    @PostMapping("/{caseId}/interrupt")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    override fun interruptCase(
        @PathVariable caseId: UUID,
    ) {
        logger.debug { "Interrupting case: $caseId" }
        caseService.interruptCase(caseId)
        logger.debug { "Case interrupted: $caseId" }
    }

    @PostMapping("/{caseId}/kill")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'DELETE')")
    override fun killCase(
        @PathVariable caseId: UUID,
    ) {
        logger.debug { "Killing case: $caseId" }
        caseService.killCase(caseId)
        logger.debug { "Case killed: $caseId" }
    }

    /** POST /api/cases/{caseId}/reopen — reopen a terminal case, transitioning it back to IDLE. */
    @PostMapping("/{caseId}/reopen")
    @ResponseStatus(HttpStatus.OK)
    @PreAuthorize("hasPermission(#caseId, 'Case', 'DELETE')")
    override fun reopenCase(
        @PathVariable caseId: UUID,
    ): CaseDto {
        logger.debug { "Reopening case: $caseId" }
        val userId = userService.getCurrentUser().id.toString()
        val reopened = caseService.reopenCase(caseId)
        logger.debug { "Case reopened: $caseId" }
        return reopened.withCallerMeta(userId)
    }

    /** POST /api/cases/{caseId}/rewind — rewind an idle case to one of its user messages. */
    @PostMapping("/{caseId}/rewind", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @ResponseStatus(HttpStatus.OK)
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    override fun rewindCase(
        @PathVariable caseId: UUID,
        @RequestBody request: RewindCaseRequest,
    ): CaseDto {
        logger.debug { "Rewinding case: $caseId to event ${request.eventId}" }
        val userId = userService.getCurrentUser().id.toString()
        val rewound = caseService.rewindCase(caseId, request.eventId)
        return rewound.withCallerMeta(userId)
    }

    /**
     * DELETE /api/cases/{caseId}/messages/{eventId}: hard-delete one message of an idle case.
     *
     * Additive: it is not part of [CaseApi], whose abstract methods would break its external implementers. A user
     * message can only be deleted by its author (403 otherwise); see [CaseService.deleteMessage] for the other
     * statuses (404, 400, 409).
     */
    @Operation(summary = "Delete a message", description = "Hard-deletes one message of an idle case.")
    @DeleteMapping("/{caseId}/messages/{eventId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun deleteMessage(
        @PathVariable caseId: UUID,
        @PathVariable eventId: UUID,
    ) {
        logger.debug { "Deleting message $eventId of case: $caseId" }
        caseService.deleteMessage(caseId, eventId, userService.getCurrentUser().id.toString())
    }

    /** POST /api/cases/{caseId}/read — record that the current user has read this case. Returns the updated case. */
    @PostMapping("/{caseId}/read", consumes = [MediaType.APPLICATION_JSON_VALUE, MediaType.ALL_VALUE])
    @ResponseStatus(HttpStatus.OK)
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    override fun markCaseRead(
        @PathVariable caseId: UUID,
    ): CaseDto {
        val userId = userService.getCurrentUser().id.toString()
        caseReadService.markRead(userId, caseId)
        logger.debug { "User $userId marked case $caseId as read" }
        return caseService.getById(caseId).withCallerMeta(userId)
    }

    /** GET /api/cases/unread-count?namespaceId= — count of unread cases for the current user. */
    @GetMapping("/unread-count")
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    override fun countUnread(
        @RequestParam namespaceId: UUID,
    ): UnreadCountResponse {
        val userId = userService.getCurrentUser().id.toString()
        return UnreadCountResponse(unreadCount = caseReadService.countUnread(userId, namespaceId))
    }

    /** PUT /api/cases/{id}/star — mark the case as favorite for the current user. */
    @PutMapping("/{id}/star")
    @ResponseStatus(HttpStatus.OK)
    @PreAuthorize("hasPermission(#id, 'Case', 'READ')")
    override fun starCase(
        @PathVariable id: UUID,
    ) {
        val userId = userService.getCurrentUser().id.toString()
        callFavoriteService(userId = userId, id = id, favorite = true)
        logger.debug { "User $userId favorited case $id" }
    }

    /** DELETE /api/cases/{id}/star — remove the case from the current user's favorites. */
    @DeleteMapping("/{id}/star")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasPermission(#id, 'Case', 'READ')")
    override fun unstarCase(
        @PathVariable id: UUID,
    ) {
        val userId = userService.getCurrentUser().id.toString()
        callFavoriteService(userId = userId, id = id, favorite = false)
        logger.debug { "User $userId unfavorited case $id" }
    }

    private fun callFavoriteService(
        userId: String,
        id: UUID,
        favorite: Boolean,
    ) {
        if (!favoriteService.setFavorite(
                userId = userId,
                entityType = EntityType.CASE,
                entityId = id.toString(),
                favorite = favorite,
            )
        ) {
            val action = if (favorite) "favorite" else "unfavorite"
            throw ResponseStatusException(
                HttpStatus.CONFLICT,
                "Cannot $action case $id: the caller has no direct relation on it",
            )
        }
    }

    /**
     * Enrich a list of [Case]s with [CaseDto.lastMessageAt] only — no role/favorite.
     *
     * Used by the "list by target user" endpoints where role and favorite are caller-relative
     * and would be misleading, but [CaseDto.lastMessageAt] is objective and always useful.
     */
    private fun List<Case>.withLastMessageAt(): List<CaseDto> {
        val lastMessageTimestamps = caseEventService.findLastMessageTimestamps(map { it.id })
        return map { toDto(it).copy(lastMessageAt = lastMessageTimestamps[it.id]) }
    }

    /**
     * Creating a case in a project: the project must exist (404) in the namespace of the case (400), and the caller must
     * be able to contribute to it (403): a member of the project who is not a guest, a namespace admin, a super-admin.
     */
    private fun checkProjectForCreate(
        callerId: UUID,
        projectId: UUID,
        namespaceId: UUID,
    ) {
        val project = projectService.findById(projectId) ?: throw ResourceNotFoundException("Project not found: $projectId")
        // A private project the caller cannot read does not exist for them: same 404 as an unknown id, before any other check.
        if (project.visibility == ProjectVisibility.PRIVATE && !projectAccessPolicy.canRead(callerId, projectId)) {
            throw ResourceNotFoundException("Project not found: $projectId")
        }
        if (project.namespaceId != namespaceId) {
            throw BadRequestException("The project does not belong to the namespace of the case")
        }
        if (!projectAccessPolicy.canContribute(callerId, projectId)) {
            throw AccessDeniedException("No right to create a case in this project")
        }
    }

    /**
     * Keeps the namespace-level cases, and the project cases whose project [userId] reads: the cases concerning a user
     * across the namespaces must not name a project the user has no longer any access to. The cases of a PRIVATE project
     * the caller [callerId] cannot read are dropped too: asking about somebody else must not reveal a project (its id,
     * the title of its cases) that does not exist for the caller.
     */
    private fun List<Case>.visibleToProjectsOf(
        userId: UUID,
        callerId: UUID,
    ): List<Case> {
        val projectIds = mapNotNull { it.projectId }.toSet()
        if (projectIds.isEmpty()) return this
        val readable = projectAccessPolicy.readableProjectIds(userId, projectIds)
        val ofUser = filter { it.projectId == null || it.projectId in readable }
        return ofUser.withoutPrivateProjectsHiddenFrom(callerId)
    }

    private fun List<Case>.withoutPrivateProjectsHiddenFrom(callerId: UUID): List<Case> {
        val projectIds = mapNotNull { it.projectId }.toSet()
        if (projectIds.isEmpty()) return this
        val privateIds = projectService.findByIds(projectIds).filter { it.visibility == ProjectVisibility.PRIVATE }.map { it.id }.toSet()
        if (privateIds.isEmpty()) return this
        val callerReads = projectAccessPolicy.readableProjectIds(callerId, privateIds)
        return filter { it.projectId !in privateIds || it.projectId in callerReads }
    }

    /**
     * Namespace READ lets a member create a case; attaching it under another case also
     * needs WRITE on that parent, as delegation from it would.
     */
    private fun checkParentCasePermission(
        userId: String,
        parentCaseId: UUID,
    ) {
        if (!permissionService.hasPermission(userId, EntityType.CASE, parentCaseId.toString(), Action.WRITE)) {
            throw AccessDeniedException("No write permission on the parent case")
        }
    }

    companion object : KLogging()
}

internal fun toDto(entity: Case) =
    CaseDto(
        id = entity.metadata.id,
        namespaceId = entity.namespaceId,
        status = entity.status,
        title = entity.title,
        parentCaseId = entity.parentCaseId,
        scheduledPromptId = entity.scheduledPromptId,
        runCostThreshold = entity.runCostThreshold,
        reasoningEffort = entity.reasoningEffort,
        modelName = entity.modelName,
        delegation = entity.delegation,
        summary = entity.summary,
        invitedAgentNames = entity.invitedAgentNames,
        projectId = entity.projectId,
        created = entity.metadata.created,
        modified = entity.metadata.modified,
        // lastMessageAt is not stored on Case — it is resolved at list time by
        // withCallerMeta via CaseEventService.findLastMessageTimestamps and injected
        // via .copy() after this mapping. Single-case endpoints leave it null.
        removed = entity.metadata.removed,
    )
