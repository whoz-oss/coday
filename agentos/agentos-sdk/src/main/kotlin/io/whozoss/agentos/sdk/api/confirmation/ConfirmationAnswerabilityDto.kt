package io.whozoss.agentos.sdk.api.confirmation

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

/**
 * Whether the caller may approve or reject a pending tool confirmation, as decided by the server when asked.
 *
 * Read-only and per caller: it lets a client show the approve and reject actions only to someone who may use them,
 * without knowing the delegation rules. The rules are applied again when the answer is posted.
 *
 * @property pendingEventId The pending confirmation event this answers for.
 * @property toolName The tool the confirmation is about, with the name agents see.
 * @property principalUserId The user the run acts for: the tool runs with their credentials, whoever approves.
 * @property principalDisplayName Readable name of that user, or null when it is not known.
 * @property mayAnswer True when the caller may approve or reject it.
 * @property reason When [mayAnswer] is false, the server's explanation, which names the setting to change.
 */
@Schema(name = "ConfirmationAnswerability")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ConfirmationAnswerabilityDto(
    val pendingEventId: UUID,
    val toolName: String,
    val principalUserId: UUID? = null,
    val principalDisplayName: String? = null,
    val mayAnswer: Boolean,
    val reason: String? = null,
)
