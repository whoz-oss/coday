package io.whozoss.agentos.caseFlow

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.agent.SteeringInbox
import io.whozoss.agentos.agent.SteeringMessage
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.case.AddMessageRequest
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
 * REST entry point of the steering messages (issue #1785): the user who started a run sends it a message while it
 * works. The agent gets it as soon as the tool calls of its current step are done, or instead of finishing; nothing is
 * stopped. Until then the user can take the message back. The waiting messages are in [SteeringInboxes], the taking
 * is [io.whozoss.agentos.agent.AgentSimple]'s own.
 *
 * A standalone controller, and deliberately not part of `CaseApi` (same reasoning as [CaseSideQuestionController]).
 *
 * WRITE on the case, as for a message that starts an agent, and only the user of the run: its tools act with that
 * user's access, so another user, an admin included, is refused with 403. The text of a message stays out of the logs.
 */
@RestController
class CaseSteeringController(
    private val caseService: CaseService,
    private val steeringInboxes: SteeringInboxes,
    private val userService: UserService,
) {
    @Operation(
        summary = "Send a message to the running agent",
        description =
            "POST /api/cases/{caseId}/steering-messages: queues a message that the running agent receives when " +
                "the tool calls of its current step are done, or instead of finishing. Answers the id the message " +
                "will have in the case. 400 for a blank or too long message, 403 for a user other than the one of " +
                "the run, 404 for an unknown case, 409 when no run takes messages now (no run, an advanced or " +
                "loop agent, a run that is ending).",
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
        when {
            request.content.isBlank() -> throw BadRequestException("The message must not be blank")
            request.content.length > MAX_CONTENT_LENGTH ->
                throw BadRequestException("The message must not exceed $MAX_CONTENT_LENGTH characters")
        }
        val user = userService.getCurrentUser()
        val inbox = inboxOfRunOf(caseId, user)
        // Built as CaseController builds the message of a normal text turn.
        val displayName =
            listOfNotNull(user.firstname, user.lastname)
                .joinToString(" ")
                .ifBlank { user.metadata.id.toString() }
        val actor = Actor(id = user.metadata.id.toString(), displayName = displayName, role = ActorRole.USER)
        val message = SteeringMessage(UUID.randomUUID(), actor, AddMessageRequest(content = request.content).toMessageContent())
        if (!inbox.offer(message)) throw ConflictException(NOT_TAKING_MESSAGES)
        logger.info { "Steering message ${message.id} sent to the agent of case $caseId (${request.content.length} chars)" }
        return SteeringMessageResponse(message.id)
    }

    @Operation(
        summary = "Take back a message sent to the running agent",
        description =
            "DELETE /api/cases/{caseId}/steering-messages/{messageId}: 204 when the message was still waiting, " +
                "409 when the agent already has it (or the run is over), 403 for a user other than the one of the " +
                "run, 404 for an unknown case.",
    )
    @DeleteMapping("/api/cases/{caseId}/steering-messages/{messageId}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun takeBackSteeringMessage(
        @PathVariable caseId: UUID,
        @PathVariable messageId: UUID,
    ) {
        val inbox = inboxOfRunOf(caseId, userService.getCurrentUser())
        if (!inbox.remove(messageId)) throw ConflictException("The agent already has this message")
        logger.info { "Steering message $messageId taken back on case $caseId" }
    }

    /** The inbox of the run of [caseId], which only [user], the user of that run, may use. */
    private fun inboxOfRunOf(
        caseId: UUID,
        user: User,
    ): SteeringInbox {
        caseService.findById(caseId) ?: throw ResourceNotFoundException("Case not found: $caseId")
        val inbox = steeringInboxes.find(caseId) ?: throw ConflictException(NOT_TAKING_MESSAGES)
        // AccessDeniedException is a 403: this endpoint does not hide the case from a caller who has WRITE on it.
        if (inbox.userId != user.id) throw AccessDeniedException("Only the user who started the run can send it a message")
        return inbox
    }

    companion object : KLogging() {
        /** The text of a turn has no limit of its own: this one only keeps a pasted log from being unbounded. */
        const val MAX_CONTENT_LENGTH = 100_000

        private const val NOT_TAKING_MESSAGES = "No agent of this case takes messages now"
    }
}
