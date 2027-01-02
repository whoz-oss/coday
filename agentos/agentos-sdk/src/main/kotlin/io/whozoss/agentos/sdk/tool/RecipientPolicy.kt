package io.whozoss.agentos.sdk.tool

/**
 * Who a tool may send something to: the contract of the tools that address people outside the conversation
 * (mail, calendar invitations, chat messages).
 *
 * A plugin builds one from its integration's list of allowed recipient domains and the two platform settings
 * (`agentos.tools.recipients.require-allowlist`, `agentos.tools.calendar.notify-attendees-by-default`), then asks
 * [check] with every address of the call before it sends anything, and [resolveNotifyAttendees] for the
 * notification flag of an event.
 *
 * Rules:
 * - A domain matches exactly, ignoring case: `corp.com` allows `a@corp.com` and not `a@mail.corp.com`. There is
 *   no wildcard and no parent-domain match.
 * - A non-empty allowlist is always enforced.
 * - An empty allowlist denies every recipient while [requireAllowlist] is true (the default): a tool that
 *   addresses people is unusable until an administrator lists the domains it may reach. With [requireAllowlist]
 *   false, an empty allowlist means no restriction.
 * - An address that is not a plain `local@domain` is denied whenever a restriction applies.
 * - Attendees of an event are notified only when the call asks for it, unless [notifyAttendeesByDefault]
 *   says otherwise (false by default).
 */
class RecipientPolicy(
    allowedDomains: Collection<String> = emptyList(),
    val requireAllowlist: Boolean = true,
    val notifyAttendeesByDefault: Boolean = false,
) {
    /** The normalized allowlist: lower case, without a leading `@`, blank entries dropped. */
    val allowedDomains: Set<String> =
        allowedDomains
            .map { it.trim().removePrefix("@").lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    /** Whether [check] restricts anything at all. */
    val restricts: Boolean get() = requireAllowlist || allowedDomains.isNotEmpty()

    /** Checks every address of one call. An empty list is allowed: nobody is addressed. */
    fun check(recipients: Collection<String>): RecipientCheck {
        val denied = if (restricts) recipients.filterNot(::isAllowed) else emptyList()
        return if (denied.isEmpty()) RecipientCheck.Allowed else RecipientCheck.Denied(denied)
    }

    /** The notification flag of an event: what the call asked for, else [notifyAttendeesByDefault]. */
    fun resolveNotifyAttendees(requested: Boolean?): Boolean = requested ?: notifyAttendeesByDefault

    private fun isAllowed(address: String): Boolean {
        val parts = address.trim().split('@')
        val domain = parts.getOrNull(1)?.lowercase()
        return parts.size == 2 &&
            parts[0].isNotEmpty() &&
            !address.any { it.isWhitespace() } &&
            domain != null &&
            domain in allowedDomains
    }
}

/** The answer of [RecipientPolicy.check]. */
sealed interface RecipientCheck {
    /** Every address may be reached. */
    data object Allowed : RecipientCheck

    /** These addresses, as the call gave them, may not be reached: the call must not send anything. */
    data class Denied(
        val recipients: List<String>,
    ) : RecipientCheck
}
