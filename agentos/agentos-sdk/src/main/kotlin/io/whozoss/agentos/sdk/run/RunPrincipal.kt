package io.whozoss.agentos.sdk.run

import java.util.UUID

/**
 * Who a run acts for: the identity whose rights, credentials and usage the whole run uses.
 *
 * It is fixed when a turn starts, from the author of the message that started it, and is never resolved again
 * during that turn: a message another member posts while the turn runs starts (or queues) a turn of its own, with
 * its own principal, and changes nothing of the turn in progress.
 *
 * @property userId The internal id of the user, or null when the author is not a known user (a system actor).
 * @property externalId The identity-provider key of the user, for plugins that resolve the user in their own system.
 * @property triggeredByEventId The id of the event that started the turn: the user message, or the answer that
 *   resumed it. It is what lets a restarted service find the principal again from the stored history.
 * @property origin Why the run started, [RunOrigin.INTERACTIVE] unless said otherwise.
 */
data class RunPrincipal(
    val userId: UUID?,
    val externalId: String? = null,
    val triggeredByEventId: UUID? = null,
    val origin: RunOrigin = RunOrigin.INTERACTIVE,
) {
    /** The same principal, once the identity provider key of the user is known. */
    fun withExternalId(externalId: String?): RunPrincipal = copy(externalId = externalId)

    /** The same principal, for a run that started for another [origin]. */
    fun withOrigin(origin: RunOrigin): RunPrincipal = copy(origin = origin)
}
