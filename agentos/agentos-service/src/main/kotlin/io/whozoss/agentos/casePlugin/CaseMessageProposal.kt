package io.whozoss.agentos.casePlugin

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.util.UUID

/** Schema tag of the proposal frozen in the structuredOutput of the interrupted `SendCaseMessage` call. */
const val CASE_MESSAGE_SCHEMA = "agentos.case-message/v1"

/** The two answers of the question that asks the user to confirm a message to another case. */
object CaseMessageOptions {
    /** The only answer that lets the agent's next identical `SendCaseMessage` call send the message. */
    const val CONFIRM = "Send"

    /** Any other answer declines the message. */
    const val CANCEL = "Cancel"
}

/**
 * A message to another case, frozen until the user confirms it. Stored as the structuredOutput of the
 * `SendCaseMessage` `ToolResponseEvent` recorded when the run was suspended, and read back from the history of
 * [askedInCaseId].
 *
 * The confirmation holds for exactly this message: the target, the agent addressed and the text (its SHA-256 in
 * [textSha256], so that the proposal does not repeat a long text). The timestamp is an epoch-millis `Long` because the
 * Jackson mapper of the tool has no JSR-310 module.
 *
 * @param askedInCaseId The case the agent runs in, where the question is asked and its answer read.
 * @param targetCaseId The case the message goes to.
 * @param agentName The agent addressed in the target, null for a note.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseMessageProposal(
    val schema: String = CASE_MESSAGE_SCHEMA,
    val questionId: UUID,
    val askedInCaseId: UUID,
    val callerUserId: UUID,
    val targetCaseId: UUID,
    val agentName: String?,
    val textSha256: String,
    val createdAtEpochMillis: Long,
)

/**
 * Thrown by [CaseMessagingService.send] when the message is allowed but the user has not confirmed it. Nothing was
 * written. Control flow, like [CaseMessageRefusedException]: it carries no stack trace. [question] is the text shown to
 * the user, written by the server.
 */
class CaseMessageConfirmationRequiredException(
    val proposal: CaseMessageProposal,
    val question: String,
) : RuntimeException("The message needs the user's confirmation", null, false, false)
