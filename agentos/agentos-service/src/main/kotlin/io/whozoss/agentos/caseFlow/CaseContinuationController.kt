package io.whozoss.agentos.caseFlow

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.permissions.PermissionRelation
import io.whozoss.agentos.sdk.api.case.CaseDto
import io.whozoss.agentos.user.UserService
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** Body of `POST /api/cases/{id}/continue`. */
@Schema(name = "ContinueCaseRequest")
data class ContinueCaseRequest(
    @field:Schema(description = "The namespace the conversation is continued in. The caller must be able to read it.")
    val targetNamespaceId: UUID,
    @field:Schema(
        description =
            "Optional id of the case to create, chosen by the client. Sending the same value again returns the " +
                "case already created by this continuation instead of creating another one.",
    )
    val caseId: UUID? = null,
    @field:Schema(
        description =
            "Whether the files of the case are copied to the new case (never its Git workspace, and in total at " +
                "most 50 MB). False when omitted. Ignored when the call replays an existing continuation.",
        defaultValue = "false",
    )
    val includeFiles: Boolean = false,
)

/**
 * REST entry point of "Continue in...": the conversation of a case is handed over to a new case, in the same or
 * another namespace. The work is done by [CaseContinuationService]; this class declares the route.
 *
 * A standalone controller, and deliberately not part of `CaseApi`: adding an abstract method to an interface that
 * external consumers implement would break them at startup (same reasoning as [CaseSideQuestionController]).
 *
 * WRITE on the source is required (a case ADMIN), which excludes the guests of the case. The service enforces it
 * itself, so that the `ContinueInNewCase` tool follows the same rule; the `@PreAuthorize` stays as a second barrier.
 * The rules about the target namespace are the service's. The caller is refused with 403, which does not hide the
 * case: they can read it.
 */
@RestController
class CaseContinuationController(
    private val continuationService: CaseContinuationService,
    private val userService: UserService,
) {
    @Operation(
        summary = "Continue a case in a new case",
        description =
            "POST /api/cases/{id}/continue: creates a new case in the target namespace (the namespace of the case " +
                "or another one the caller can read) that holds the conversation of this one as transcript.md " +
                "and starts with a handoff message answered by the default agent of that namespace. " +
                "The source case is not modified. A case of a project continued in its own namespace stays in that " +
                "project (projectId of the response); continued in another namespace it is a namespace-level case. " +
                "400 for an invalid body, " +
                "403 without write access to the case, as a guest of it, without read access to the target or without " +
                "the right to create cases in the project of the case, " +
                "404 for an unknown target namespace, 409 when caseId designates another case or, with includeFiles, " +
                "when the files of the case are not available right now, 422 when the files to copy exceed the " +
                "50 MB limit (nothing is created). With includeFiles the files of the case (never repo/) are " +
                "copied and listed in transcript.md.",
    )
    @PostMapping(
        "/api/cases/{id}/continue",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#id, 'Case', 'WRITE')")
    fun continueCase(
        @PathVariable id: UUID,
        @RequestBody request: ContinueCaseRequest,
    ): CaseDto {
        val continued =
            continuationService.continueCase(
                sourceCaseId = id,
                targetNamespaceId = request.targetNamespaceId,
                requestedCaseId = request.caseId,
                includeFiles = request.includeFiles,
                caller = userService.getCurrentUser(),
            )
        // The caller holds ADMIN on it: the grant is part of the creation, and a replay requires WRITE.
        return toDto(continued.case).copy(role = PermissionRelation.ADMIN.name)
    }
}
