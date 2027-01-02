package io.whozoss.agentos.confirmation

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegation
import io.whozoss.agentos.sdk.api.confirmation.ConfirmationDelegationMode

/**
 * Rules on the tool patterns of a [ConfirmationDelegation], the only place that knows what a pattern means.
 *
 * A pattern is written with the names agents see: an exact tool name (`FILES__writeFile`) or every tool of an
 * integration (`GITHUB__*`, a wildcard is only ever the whole tool part after the `__`). An empty list of patterns
 * stands for every tool.
 */
object ConfirmationDelegations {
    private const val SEPARATOR = "__"
    private const val WILDCARD = "__*"

    /** Rebuilds a stored delegation; an unknown stored mode reads as no setting, which inherits the default. */
    fun fromStored(
        mode: String,
        tools: List<String>,
    ): ConfirmationDelegation? =
        runCatching { ConfirmationDelegationMode.valueOf(mode) }
            .getOrNull()
            ?.let { ConfirmationDelegation(it, tools) }

    /** Whether [pattern] designates [tool]: the same name, or the integration prefix of a wildcard pattern. */
    fun covers(
        pattern: String,
        tool: String,
    ): Boolean =
        when {
            pattern.endsWith(WILDCARD) -> tool.startsWith(pattern.dropLast(1))
            else -> pattern == tool
        }

    /**
     * Whether [patterns] let an administrator answer for [tool].
     *
     * An empty list covers every tool, except a tool that runs with the principal's personal account
     * ([personal]): that one is covered by its exact name only, never by a wildcard nor by an empty list.
     */
    fun allows(
        patterns: List<String>,
        tool: String,
        personal: Boolean,
    ): Boolean =
        when {
            personal -> tool in patterns
            patterns.isEmpty() -> true
            else -> patterns.any { covers(it, tool) }
        }

    /** Whether [child] designates nothing that [parent] does not: the same pattern, or one inside a wildcard. */
    private fun isWithin(
        child: String,
        parent: String,
    ): Boolean =
        child == parent || (parent.endsWith(WILDCARD) && child.startsWith(parent.dropLast(1)))

    /** Refuses a malformed pattern list (400): patterns are trimmed names, a wildcard only as `Integration__*`. */
    fun requireValidPatterns(patterns: List<String>) {
        patterns.forEach { pattern ->
            val integration = pattern.substringBefore(SEPARATOR, missingDelimiterValue = "")
            val tool = pattern.substringAfter(SEPARATOR, missingDelimiterValue = "")
            val valid =
                pattern == pattern.trim() &&
                    integration.isNotEmpty() &&
                    '*' !in integration &&
                    tool.isNotEmpty() &&
                    pattern.none { it.isWhitespace() } &&
                    (tool == "*" || '*' !in tool)
            if (!valid) {
                throw BadRequestException(
                    "Invalid tool pattern '$pattern': use an exact tool name (FILES__writeFile) or every tool of an integration (GITHUB__*)",
                )
            }
        }
    }

    /** Validates the setting of a namespace: any mode, well-formed patterns. */
    fun requireValidForNamespace(delegation: ConfirmationDelegation) {
        requireValidPatterns(delegation.allowedTools)
    }

    /**
     * Validates the setting of a case against the [ceiling] of its namespace (400 otherwise): a case only uses
     * `ALLOW` or `DISALLOW`, and its tools must be a subset of the namespace list, so that a case narrows and never
     * widens. An empty case list means "every tool", which is only a narrowing when the namespace list is empty too.
     */
    fun requireValidForCase(
        delegation: ConfirmationDelegation,
        ceiling: ConfirmationDelegation,
    ) {
        if (delegation.mode == ConfirmationDelegationMode.PER_CASE) {
            throw BadRequestException("A case cannot use PER_CASE: choose ALLOW or DISALLOW")
        }
        requireValidPatterns(delegation.allowedTools)
        if (delegation.mode == ConfirmationDelegationMode.ALLOW) {
            if (ceiling.mode == ConfirmationDelegationMode.DISALLOW) {
                throw BadRequestException("The namespace does not allow delegating confirmations: a case cannot allow it")
            }
            val widens =
                ceiling.allowedTools.isNotEmpty() &&
                    (delegation.allowedTools.isEmpty() || delegation.allowedTools.any { child -> ceiling.allowedTools.none { isWithin(child, it) } })
            if (widens) {
                throw BadRequestException(
                    "The tools of a case must be a subset of the tools the namespace allows: ${ceiling.allowedTools.joinToString()}",
                )
            }
        }
    }
}
