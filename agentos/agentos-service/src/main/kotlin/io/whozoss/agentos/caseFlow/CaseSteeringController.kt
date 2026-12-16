package io.whozoss.agentos.caseFlow

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.agent.SteeringInbox
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.case.AddMessageRequest
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

/** Body of `POST /api/cases/{caseId}/steering-messages`. */
@Schema(name = "SteeringMessageRequest")
data class SteeringMessageRequest(
    @field:Schema(
        description = "The message for the running agent. Not blank, at most 100000 characters.",
        minLength = 1,
        maxLength = CaseSteeringController.MAX_CONTENT_LENGTH,
    )
    val content: String,
)

/** Response of `POST /api/cases/{caseId}/steering-messages`. */
@Schema(name = "SteeringMessageResponse")
data class SteeringMessageResponse(
    @field:Schema(description = "Id of the message: the one it has in the case once the agent has taken it.")
    val id: UUID,
)

/**
 * Messages to the agents of the running turn, see [SteeringInbox]. Only for the user who started the turn: its tools act
 * with the access of that user. A standalone controller, not part of `CaseApi` (same reasoning as
 * [CaseSideQuestionController]).
 */
@RestController
class CaseSteeringController(
    private val caseService: CaseService,
    private val userService: UserService,
) {
    @Operation(
        summary = "Send a message to the running agent",
        description =
            "Accepted from the start of the turn to its end. An agent of the turn receives it once the tool calls of its " +
                "current step are done, or instead of finishing; one that no agent read becomes the next turn of the case. " +
                "Answers the id the message will have in the case. It is dropped when the turn is stopped, an agent fails " +
                "or asks the user a question first. 400 for a blank or too long message, 403 for an unknown case or a user other " +
                "than the one who started the turn, 409 when no turn runs or ${SteeringInbox.MAX_WAITING} messages already wait.",
    )
    @PostMapping(
        "/api/cases/{caseId}/steering-messages",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun sendSteeringMessage(
        @PathVariable caseId: UUID,
        @RequestBody request: SteeringMessageRequest,
    ): SteeringMessageResponse {
        if (request.content.isBlank() || request.content.length > MAX_CONTENT_LENGTH) {
            throw BadRequestException("The message must have 1 to $MAX_CONTENT_LENGTH characters, not all blank")
        }
        val user = userService.getCurrentUser()
        val case = caseService.findById(caseId) ?: throw ResourceNotFoundException("Case not found: $caseId")
        // The name of the user in a normal message (CaseController).
        val name = listOfNotNull(user.firstname, user.lastname).joinToString(" ").ifBlank { user.id.toString() }
        val message =
            MessageEvent(
                namespaceId = case.namespaceId,
                caseId = caseId,
                actor = Actor(id = user.id.toString(), displayName = name, role = ActorRole.USER),
                content = AddMessageRequest(content = request.content).toMessageContent(),
                startsAgentTurn = false,
            )
        if (inboxOf(caseId, user)?.offer(message) != true) throw ConflictException("No turn of this case runs now")
        logger.info { "Steering message ${message.id} (${request.content.length} characters) sent to case $caseId" }
        return SteeringMessageResponse(message.id)
    }

    @Operation(
        summary = "Take back a message sent to the running agent",
        description =
            "204 when the message was still waiting, 409 when an agent already has it or the turn is over, 403 for an " +
                "unknown case or a user other than the one who started the turn.",
    )
    @DeleteMapping("/api/cases/{caseId}/steering-messages/{messageId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun takeBackSteeringMessage(
        @PathVariable caseId: UUID,
        @PathVariable messageId: UUID,
    ) {
        if (inboxOf(caseId, userService.getCurrentUser())?.remove(messageId) != true) {
            throw ConflictException("An agent already has this message, or the turn is over")
        }
        logger.info { "Steering message $messageId taken back from case $caseId" }
    }

    private fun inboxOf(
        caseId: UUID,
        user: User,
    ): SteeringInbox? =
        caseService.findActiveRuntime(caseId)?.steeringInbox?.also {
            if (it.userId != user.id) throw AccessDeniedException("Only the user who started the turn can send its agents a message")
        }

    companion object : KLogging() {
        /** A message of a turn has no limit: this one only bounds what is kept in memory. */
        const val MAX_CONTENT_LENGTH = 100_000
    }
}
