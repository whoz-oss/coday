package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.caseEvent.CaseEventService
import io.swagger.v3.oas.annotations.Operation
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.FavoriteService
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.permissions.PermissionService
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
    private val sharedCaseInfoResolver: SharedCaseInfoResolver,
) : CaseApi {
    @GetMapping("/{id}")
    @PreAuthorize("hasPermission(#id, 'Case', 'READ')")
    @HideOnAccessDenied
    override fun getById(
        @PathVariable id: UUID,
    ): CaseDto = caseService.getById(id).withCallerMeta(userService.getCurrentUser().id.toString())

    @PostMapping("/by-ids", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("isAuthenticated()")
    override fun getByIds(
        @RequestBody request: SdkGetByIdsRequest,
    ): List<CaseDto> =
        caseService
            .findByIds(request.ids, request.withRemoved)
            .withCallerMeta(userService.getCurrentUser().id.toString())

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
        return cases.withCallerMeta(userId)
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
        val cases = caseService.findConcerningUserInNamespace(user.id, parentId)
        return cases.withCallerMeta(user.id.toString())
    }

    /**
     * GET /api/cases/shared-with-me — the cases someone else shared with the caller, across namespaces: the caller
     * holds a direct relation on them and did not create them (a legacy case without a recorded creator counts only
     * when the caller has no role on its namespace, see [CaseService.findSharedWithUser]).
     *
     * Additive and for the current user only: it takes no user parameter and is not part of [CaseApi], whose abstract
     * methods would break its external implementers. Each case carries the usual caller metadata (`role`, `favorite`,
     * `readAt`, `lastMessageAt`) plus `sharedBy`, `guest` and `namespaceName`, see [SharedCaseInfoResolver].
     */
    @Operation(
        summary = "Cases shared with me",
        description =
            "Lists the cases someone else shared with the caller, across namespaces, as a guest or as a namespace " +
                "member. Never lists the cases the caller created, and never another user's cases.",
    )
    @GetMapping("/shared-with-me")
    @PreAuthorize("isAuthenticated()")
    fun listSharedWithMe(): List<CaseDto> {
        val caller = userService.getCurrentUser()
        val cases = caseService.findSharedWithUser(caller.id)
        val info = sharedCaseInfoResolver.resolve(caller, cases)
        return cases.withCallerMeta(caller.id.toString()).map { dto ->
            info[dto.id]?.let { dto.copy(sharedBy = it.sharedBy, guest = it.guest, namespaceName = it.namespaceName) } ?: dto
        }
    }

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
        // The creator is recorded: it is what tells a case someone else shared apart from one the caller created.
        val metadata = EntityMetadata(id = resource.id ?: UUID.randomUUID(), createdBy = userId)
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
                parentCaseId = resource.parentCaseId,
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
                logger.info { "User $userId created case ${saved.id} with auto-ADMIN grant" }
            }.onFailure { e ->
                logger.warn(e) {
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
        logger.info { "Case $id reasoning effort set to ${request.reasoningEffort}" }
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
        logger.info { "Case $id model set to ${request.modelName}" }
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
        val cases = caseService.findConcerningUser(userId)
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
        logger.debug { "Listing cases for user ${user.id} (externalId=$externalId)" }
        val caller = userService.getCurrentUser()
        val cases = caseService.findConcerningUser(user.id)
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
        val cases = caseService.findConcerningUserInNamespace(user.id, namespace.id)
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
        logger.info { "Adding message to case: $caseId" }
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
            sessionContext = request.sessionContext,
        )
        logger.info { "Message added to case: $caseId" }
    }

    @PostMapping("/{caseId}/interrupt")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    override fun interruptCase(
        @PathVariable caseId: UUID,
    ) {
        logger.info { "Interrupting case: $caseId" }
        caseService.interruptCase(caseId)
        logger.info { "Case interrupted: $caseId" }
    }

    @PostMapping("/{caseId}/kill")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'DELETE')")
    override fun killCase(
        @PathVariable caseId: UUID,
    ) {
        logger.info { "Killing case: $caseId" }
        caseService.killCase(caseId)
        logger.info { "Case killed: $caseId" }
    }

    /** POST /api/cases/{caseId}/reopen — reopen a terminal case, transitioning it back to IDLE. */
    @PostMapping("/{caseId}/reopen")
    @ResponseStatus(HttpStatus.OK)
    @PreAuthorize("hasPermission(#caseId, 'Case', 'DELETE')")
    override fun reopenCase(
        @PathVariable caseId: UUID,
    ): CaseDto {
        logger.info { "Reopening case: $caseId" }
        val userId = userService.getCurrentUser().id.toString()
        val reopened = caseService.reopenCase(caseId)
        logger.info { "Case reopened: $caseId" }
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
        logger.info { "Rewinding case: $caseId to event ${request.eventId}" }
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
        logger.info { "Deleting message $eventId of case: $caseId" }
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
        logger.info { "User $userId favorited case $id" }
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
        logger.info { "User $userId unfavorited case $id" }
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
        summary = entity.summary,
        invitedAgentNames = entity.invitedAgentNames,
        created = entity.metadata.created,
        modified = entity.metadata.modified,
        // lastMessageAt is not stored on Case — it is resolved at list time by
        // withCallerMeta via CaseEventService.findLastMessageTimestamps and injected
        // via .copy() after this mapping. Single-case endpoints leave it null.
        removed = entity.metadata.removed,
    )
