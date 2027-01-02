package io.whozoss.agentos.sdk.api.confirmation

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema

/**
 * Who, besides the user a run acts for, may approve or reject a tool confirmation of that run.
 *
 * Published as one shared OpenAPI schema, so the generated clients have a single enum.
 */
@Schema(enumAsRef = true)
enum class ConfirmationDelegationMode {
    /** Only the user the run acts for (the principal) answers its confirmations. */
    DISALLOW,

    /** Case administrators may also answer, for the tools [ConfirmationDelegation.allowedTools] covers. */
    ALLOW,

    /** Each case decides, starting at [DISALLOW]. Only valid on a namespace or on the platform default. */
    PER_CASE,
}

/**
 * The confirmation delegation setting of a namespace or of a case.
 *
 * @property mode see [ConfirmationDelegationMode]. A case may only use [ConfirmationDelegationMode.ALLOW] or
 *   [ConfirmationDelegationMode.DISALLOW].
 * @property allowedTools Patterns of the tools an administrator may answer for, written with the names agents see:
 *   an exact name (`FILES__writeFile`) or an integration prefix (`GITHUB__*`). Empty means every tool. Only read
 *   with [ConfirmationDelegationMode.ALLOW], and with [ConfirmationDelegationMode.PER_CASE] as the ceiling a case
 *   setting can only narrow. A tool whose integration uses the user's own auth setting is covered by an exact
 *   name only, never by a wildcard or an empty list.
 */
@Schema(name = "ConfirmationDelegation")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ConfirmationDelegation(
    val mode: ConfirmationDelegationMode,
    val allowedTools: List<String> = emptyList(),
)
