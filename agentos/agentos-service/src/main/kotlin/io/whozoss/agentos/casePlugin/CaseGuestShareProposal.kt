package io.whozoss.agentos.casePlugin

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import java.util.UUID

/** Schema tag of the proposal frozen in the structuredOutput of the interrupted `ShareCase` call. */
const val GUEST_SHARE_SCHEMA = "agentos.case-guest-share/v1"

/** The two answers of the question that asks the requester to confirm a share with guests. */
object CaseGuestShareOptions {
    /** The only answer that lets the agent's next identical `ShareCase` call apply the share. */
    const val CONFIRM = "Share with guest"

    /** Any other answer declines the share. */
    const val CANCEL = "Cancel"
}

/** One (user, role) the proposal will apply. [role] is the name of the `PermissionRelation`. */
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseGuestShareEntry(
    val userId: UUID,
    val role: String,
)

/**
 * A share that adds guests, frozen until the requester confirms it. Stored as the structuredOutput of the `ShareCase`
 * `ToolResponseEvent` recorded when the run was suspended, and read back from the history of [askedInCaseId].
 *
 * The timestamp is an epoch-millis `Long` because the Jackson mapper of the tool has no JSR-310 module.
 *
 * @param questionId Id of the question asked to the requester, which the answer refers to.
 * @param caseId The case being shared.
 * @param askedInCaseId The case the question is asked in: the case the tool runs in.
 * @param callerUserId The requester, the only user whose answer counts.
 * @param entries Every entry of the share, not only the guests.
 * @param guestUserIds The users of [entries] who are outside the namespace.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseGuestShareProposal(
    val schema: String = GUEST_SHARE_SCHEMA,
    val questionId: UUID,
    val caseId: UUID,
    val askedInCaseId: UUID,
    val callerUserId: UUID,
    val entries: List<CaseGuestShareEntry>,
    val guestUserIds: List<UUID>,
    val createdAtEpochMillis: Long,
)

/**
 * Thrown by [CaseSharingService.share] when the share adds guests and no valid confirmation exists. Nothing was
 * written. Control flow, like [CaseShareRefusedException]: it carries no stack trace. [question] is the text shown to
 * the requester, written by the server.
 */
class CaseGuestConfirmationRequiredException(
    val proposal: CaseGuestShareProposal,
    val question: String,
) : RuntimeException("Guest share needs the requester's confirmation", null, false, false)
