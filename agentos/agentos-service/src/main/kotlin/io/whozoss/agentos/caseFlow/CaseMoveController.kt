package io.whozoss.agentos.caseFlow

import io.swagger.v3.oas.annotations.Operation
import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.FavoriteService
import io.whozoss.agentos.sdk.api.case.CaseDto
import io.whozoss.agentos.sdk.api.project.CaseMovePreview
import io.whozoss.agentos.sdk.api.project.CaseMoveRequest
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * Moves a root case between the namespace level and the projects of its namespace (`POST /api/cases/{caseId}/move`),
 * and previews the move. See [CaseMoveService] for the rules.
 *
 * Case READ opens the route and hides the case from anybody who cannot read it (404, `@HideOnAccessDenied`); the right
 * to move is Namespace WRITE, checked in the service (403 for a reader who is not an administrator of the namespace).
 * Implements no SDK interface, so that the external implementers of `CaseApi` keep compiling.
 */
@RestController
@RequestMapping("/api/cases", produces = [MediaType.APPLICATION_JSON_VALUE])
class CaseMoveController(
    private val caseMoveService: CaseMoveService,
    private val userService: UserService,
    private val favoriteService: FavoriteService,
    private val caseEventService: CaseEventService,
) {
    @Operation(
        summary = "Preview the move of a case",
        description = "Warnings and the members who would lose access. Changes nothing.",
    )
    @PostMapping("/{caseId}/move/preview", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun preview(
        @PathVariable caseId: UUID,
        @RequestBody request: CaseMoveRequest,
    ): CaseMovePreview = caseMoveService.preview(userService.getCurrentUser().id, caseId, request.targetProjectId)

    @Operation(
        summary = "Move a case",
        description =
            "Moves a root case and its sub-cases to a project of its namespace, or back to the namespace level " +
                "(targetProjectId null). Namespace administrators only; refused while the case is running.",
    )
    @PostMapping("/{caseId}/move", consumes = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun move(
        @PathVariable caseId: UUID,
        @RequestBody request: CaseMoveRequest,
    ): CaseDto {
        val callerId = userService.getCurrentUser().id
        val moved = caseMoveService.move(callerId, caseId, request.targetProjectId)
        val meta = favoriteService.listDirectRelations(callerId.toString(), EntityType.CASE)[moved.id.toString()]
        return toDto(moved).copy(
            favorite = meta?.favorite ?: false,
            role = meta?.relation?.name,
            readAt = meta?.readAt,
            lastMessageAt = caseEventService.findLastMessageTimestamps(listOf(moved.id))[moved.id],
        )
    }
}
