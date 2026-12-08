package io.whozoss.agentos.caseFlow

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import mu.KLogging
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

/** Body of `POST /api/cases/{caseId}/side-questions`. */
@Schema(name = "SideQuestionRequest")
data class SideQuestionRequest(
    @field:Schema(
        description = "The question, asked about the conversation of the case. Not blank, at most 4000 characters.",
        minLength = 1,
        maxLength = CaseSideQuestionController.MAX_QUESTION_LENGTH,
    )
    val question: String,
)

/** Response of `POST /api/cases/{caseId}/side-questions`. */
@Schema(name = "SideQuestionResponse")
data class SideQuestionResponse(
    @field:Schema(description = "The answer, in Markdown. It is not saved anywhere.")
    val answer: String,
)

/**
 * REST entry point of the side questions (`/btw`): a quick question about a case, answered from its
 * conversation, that is neither saved in the case nor broadcast and never interrupts its run.
 * The work is done by [CaseSideQuestionService]; this class declares the route, checks the access and the
 * question.
 *
 * A standalone controller, and deliberately not part of `CaseApi`: adding an abstract method to an interface
 * that external consumers implement would break them at startup (same reasoning as
 * [io.whozoss.agentos.transcription.VoiceMessageController]).
 *
 * READ on the case is enough: nothing is written. As on the other reads of a case, a caller who cannot read
 * it is answered 404, which does not tell that it exists.
 *
 * A guest of the case (no role on its namespace, see [CaseGuestPolicy]) is refused with 403: the question is
 * answered by the namespace's default model, which is an agent-like call a guest must not make.
 */
@RestController
class CaseSideQuestionController(
    private val sideQuestionService: CaseSideQuestionService,
    private val caseGuestPolicy: CaseGuestPolicy,
    private val userService: UserService,
) {
    @Operation(
        summary = "Ask a side question about a case",
        description =
            "POST /api/cases/{caseId}/side-questions: answers a quick question from the conversation of the case, " +
                "without tools. Nothing is persisted or broadcast, and a running turn is not interrupted. " +
                "400 for a blank or too long question, 409 when the namespace has no default AI model, " +
                "502 when the model fails to answer, 403 for a guest of the case.",
    )
    @PostMapping(
        "/api/cases/{caseId}/side-questions",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun askSideQuestion(
        @PathVariable caseId: UUID,
        @RequestBody request: SideQuestionRequest,
    ): SideQuestionResponse {
        val question = request.question.trim()
        // ResponseStatusException, not AccessDeniedException: @HideOnAccessDenied would turn the latter into a 404.
        if (caseGuestPolicy.isGuest(userService.getCurrentUser().id, caseId)) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Side questions are not available to guests of the case")
        }
        if (question.isEmpty()) throw BadRequestException("The question must not be blank")
        if (question.length > MAX_QUESTION_LENGTH) {
            throw BadRequestException("The question must not exceed $MAX_QUESTION_LENGTH characters")
        }
        // The question is the user's text: it stays out of the logs.
        logger.debug { "Side question asked on case $caseId (${question.length} chars)" }
        return SideQuestionResponse(answer = sideQuestionService.answer(caseId, question))
    }

    companion object : KLogging() {
        const val MAX_QUESTION_LENGTH = 4000
    }
}
