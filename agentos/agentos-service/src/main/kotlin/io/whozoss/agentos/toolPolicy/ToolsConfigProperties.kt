package io.whozoss.agentos.toolPolicy

import io.whozoss.agentos.sdk.tool.RecipientPolicy
import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Platform settings of how tool calls and tool outputs are handled, bound from the `agentos.tools` prefix.
 *
 * Every default is the safe behaviour. A setting that restores an older, looser behaviour is named as such and is
 * off by default.
 *
 * Override with environment variables (Spring Boot relaxed binding):
 * - `AGENTOS_TOOLS_UNTRUSTED_ENVELOPE_ENABLED`
 * - `AGENTOS_TOOLS_CONFIRMATION_AFTER_EXTERNAL_READ`
 * - `AGENTOS_TOOLS_CONFIRMATION_OUTBOUND_ALWAYS`
 * - `AGENTOS_TOOLS_CONFIRMATION_SIMPLE_AGENT_WITHOUT_CONFIRMATION`
 * - `AGENTOS_TOOLS_RECIPIENTS_REQUIRE_ALLOWLIST`
 * - `AGENTOS_TOOLS_CALENDAR_NOTIFY_ATTENDEES_BY_DEFAULT`
 *
 * ```yaml
 * agentos:
 *   tools:
 *     untrusted-envelope:
 *       enabled: true
 *     confirmation:
 *       after-external-read: true
 *       outbound-always: true
 *     recipients:
 *       require-allowlist: true
 *     calendar:
 *       notify-attendees-by-default: false
 * ```
 */
@ConfigurationProperties(prefix = "agentos.tools")
data class ToolsConfigProperties(
    val untrustedEnvelope: UntrustedEnvelope = UntrustedEnvelope(),
    val confirmation: Confirmation = Confirmation(),
    val recipients: Recipients = Recipients(),
    val calendar: Calendar = Calendar(),
) {
    /**
     * Whether the output of every tool is wrapped in a `tool-output` element marking it as data, and the system prompt
     * says so (see `toolResponseText`). The rendering is a pure function of the output, so prompt caching is not
     * affected.
     */
    data class UntrustedEnvelope(
        val enabled: Boolean = true,
    )

    data class Confirmation(
        /**
         * A call that changes something asks for confirmation once the turn has read content from outside the
         * platform (see [io.whozoss.agentos.sdk.tool.StandardTool.externalContent]).
         */
        val afterExternalRead: Boolean = true,
        /** A call whose effect is [io.whozoss.agentos.sdk.tool.ToolEffect.OUTBOUND] always asks for confirmation. */
        val outboundAlways: Boolean = true,
        /**
         * Legacy behaviour, off by default: the simple execution mode ignores the [io.whozoss.agentos.sdk.tool.ConfirmationMode]
         * a tool declares and runs the call without asking. Off, a call that needs the tool's own confirmation is
         * not run by an agent that cannot ask for it. It never lifts the two rules above.
         */
        val simpleAgentWithoutConfirmation: Boolean = false,
    )

    data class Recipients(
        /**
         * A tool that addresses people sends nothing until the integration lists the recipient domains it may reach
         * (see [RecipientPolicy]).
         */
        val requireAllowlist: Boolean = true,
    )

    data class Calendar(
        /** Whether the attendees of an event are notified when the call does not say. */
        val notifyAttendeesByDefault: Boolean = false,
    )

    /** The confirmation settings of the platform, the starting point a namespace can only tighten. */
    fun confirmationSettings(): ConfirmationSettings =
        ConfirmationSettings(
            afterExternalRead = confirmation.afterExternalRead,
            outboundAlways = confirmation.outboundAlways,
        )

    /** The recipient policy of an integration that lists [allowedDomains], under the platform settings. */
    fun recipientPolicy(allowedDomains: Collection<String>): RecipientPolicy =
        RecipientPolicy(
            allowedDomains = allowedDomains,
            requireAllowlist = recipients.requireAllowlist,
            notifyAttendeesByDefault = calendar.notifyAttendeesByDefault,
        )
}
