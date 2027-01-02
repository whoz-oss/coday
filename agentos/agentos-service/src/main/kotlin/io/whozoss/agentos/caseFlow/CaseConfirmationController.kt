package io.whozoss.agentos.caseFlow

import io.swagger.v3.oas.annotations.Operation
import io.whozoss.agentos.confirmation.ConfirmationAuthority
import io.whozoss.agentos.confirmation.openConfirmation
import io.whozoss.agentos.confirmation.principalOf
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationAnswerabilityDto
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/**
 * `GET /api/cases/{caseId}/confirmations/{pendingEventId}/answerability`: whether the caller may approve or reject a
 * pending tool confirmation, by the rule of [ConfirmationAuthority] and with the settings as they are now.
 *
 * A standalone controller, and not part of `CaseApi`: adding an abstract method to an interface that external
 * consumers implement would break them at startup (same reasoning as [CaseAgentRoomController]). It reads only: the
 * answer itself goes through `POST /api/cases/{caseId}/messages`, which applies the rule again.
 */
@RestController
@RequestMapping("/api/cases", produces = [MediaType.APPLICATION_JSON_VALUE])
class CaseConfirmationController(
    private val caseService: CaseService,
    private val namespaceService: NamespaceService,
    private val confirmationAuthority: ConfirmationAuthority,
    private val userService: UserService,
) {
    @Operation(
        summary = "Whether the caller may answer a pending tool confirmation",
        description =
            "GET /api/cases/{caseId}/confirmations/{pendingEventId}/answerability: true when the caller is the user " +
                "the run acts for, or a case administrator whom the confirmation delegation of the namespace (and of the " +
                "case, under PER_CASE) allows for this tool. Otherwise false, with the reason naming the setting. 404 " +
                "when no such confirmation is pending.",
    )
    @GetMapping("/{caseId}/confirmations/{pendingEventId}/answerability")
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun answerability(
        @PathVariable caseId: UUID,
        @PathVariable pendingEventId: UUID,
    ): ConfirmationAnswerabilityDto {
        val case = caseService.getById(caseId)
        val namespace =
            namespaceService.findById(case.namespaceId)
                ?: throw ResourceNotFoundException("Namespace not found: ${case.namespaceId}")
        val events = caseService.getCaseRuntime(caseId).conversationSnapshot()
        val pending =
            events.openConfirmation()?.takeIf { it.id == pendingEventId }
                ?: throw ResourceNotFoundException("No pending confirmation $pendingEventId in case $caseId")
        val principal = events.principalOf(pending)
        val caller = userService.getCurrentUser()
        val decision = confirmationAuthority.mayAnswer(caller.id, pending.copy(principalUserId = principal), case, namespace)
        return ConfirmationAnswerabilityDto(
            pendingEventId = pending.id,
            toolName = pending.toolName,
            principalUserId = principal,
            principalDisplayName = principal?.let { runCatching { userService.findById(it)?.displayName() }.getOrNull() },
            mayAnswer = decision == ConfirmationAuthority.Decision.Allowed,
            reason = (decision as? ConfirmationAuthority.Decision.Refused)?.reason,
        )
    }
}
