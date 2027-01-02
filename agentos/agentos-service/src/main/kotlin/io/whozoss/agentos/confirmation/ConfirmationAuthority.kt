package io.whozoss.agentos.confirmation

import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseConfigProperties
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegationMode
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * Decides who may approve or reject a pending tool confirmation: the one place that holds the rule.
 *
 * The principal (the user the run acts for) may always answer. Anyone else must be an administrator of the case and
 * the effective delegation must allow it, for this tool. A confirmation recorded before principals existed has no
 * principal: the service reads it from the history first (see [principalOf]) and passes it here on the event.
 *
 * - the namespace setting (else the platform default `agentos.case.confirmation-delegation-default`) is `DISALLOW`:
 *   nobody else;
 * - `ALLOW`: its tool list decides (empty means every tool);
 * - `PER_CASE`: the case setting decides, starting at `DISALLOW`, and it can only narrow the namespace list: a tool
 *   must be covered by both;
 * - a tool that runs with the principal's own account ([PendingConfirmationEvent.personalCredential]) is covered by an
 *   exact name only, in every list that applies.
 *
 * The settings are read when the answer is given, never when the confirmation was asked: a change applies to the
 * confirmations already pending. Whoever answers, the tool runs as the principal with the principal's credentials;
 * stopping a run is not an answer and is not decided here.
 *
 * "Case administrator" is the Case WRITE permission, which also reaches namespace and project administrators and
 * super-administrators, and never a guest.
 */
@Component
class ConfirmationAuthority(
    private val caseConfig: CaseConfigProperties,
    private val permissionService: PermissionService,
) {
    /** The outcome of [mayAnswer]: [Allowed], or [Refused] with a message that names the setting to change. */
    sealed interface Decision {
        data object Allowed : Decision

        data class Refused(
            val reason: String,
        ) : Decision
    }

    fun mayAnswer(
        answerer: UUID,
        confirmation: PendingConfirmationEvent,
        case: Case,
        namespace: Namespace,
    ): Decision {
        val principal = confirmation.principalUserId
        return when {
            principal == answerer -> Decision.Allowed
            !isCaseAdmin(answerer, case.id) -> Decision.Refused(NOT_ADMIN)
            else -> delegation(confirmation, case, namespace)
        }
    }

    private fun delegation(
        confirmation: PendingConfirmationEvent,
        case: Case,
        namespace: Namespace,
    ): Decision {
        val ceiling = namespace.effectiveConfirmationDelegation(caseConfig.confirmationDelegationDefault)
        val tool = confirmation.toolName
        val personal = confirmation.personalCredential
        return when (ceiling.mode) {
            ConfirmationDelegationMode.DISALLOW -> Decision.Refused(DISALLOWED)
            ConfirmationDelegationMode.ALLOW -> covered(ceiling.allowedTools, tool, personal, SETTING_NAMESPACE)
            ConfirmationDelegationMode.PER_CASE -> {
                val own = case.confirmationDelegation
                when {
                    own == null || own.mode != ConfirmationDelegationMode.ALLOW -> Decision.Refused(DISALLOWED_BY_CASE)
                    else ->
                        covered(ceiling.allowedTools, tool, personal, SETTING_NAMESPACE).takeIf { it is Decision.Refused }
                            ?: covered(own.allowedTools, tool, personal, SETTING_CASE)
                }
            }
        }
    }

    private fun covered(
        patterns: List<String>,
        tool: String,
        personal: Boolean,
        setting: String,
    ): Decision =
        when {
            ConfirmationDelegations.allows(patterns, tool, personal) -> Decision.Allowed
            personal -> Decision.Refused("$PERSONAL_PREFIX $setting")
            else -> Decision.Refused("$NOT_COVERED_PREFIX $setting")
        }

    private fun isCaseAdmin(
        userId: UUID,
        caseId: UUID,
    ): Boolean = permissionService.hasPermission(userId.toString(), EntityType.CASE, caseId.toString(), Action.WRITE)

    companion object {
        private const val SETTING_NAMESPACE = "the namespace setting confirmationDelegation"
        private const val SETTING_CASE = "the case setting confirmationDelegation"

        internal const val NOT_ADMIN =
            "Only the user this run acts for, or a case administrator when confirmation delegation allows it, can answer this confirmation"
        internal const val DISALLOWED =
            "Confirmation delegation is DISALLOW (namespace setting confirmationDelegation, or platform default " +
                "agentos.case.confirmation-delegation-default): only the user this run acts for can answer this confirmation"
        internal const val DISALLOWED_BY_CASE =
            "The namespace delegates confirmations per case (PER_CASE) and the case setting confirmationDelegation " +
                "does not allow it: only the user this run acts for can answer this confirmation"
        internal const val NOT_COVERED_PREFIX = "This tool is not covered by the tools listed in"
        internal const val PERSONAL_PREFIX =
            "This tool runs with the personal account of the user this run acts for, so it must be named exactly (no wildcard) in"
    }
}
