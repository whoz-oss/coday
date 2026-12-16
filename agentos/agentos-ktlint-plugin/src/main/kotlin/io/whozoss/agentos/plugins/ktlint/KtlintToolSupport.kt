package io.whozoss.agentos.plugins.ktlint

import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.sdk.tool.ToolTimeout

/** Error type of a ktlint tool call that could not do its job. */
internal const val KTLINT_ERROR = "KTLINT_ERROR"

/**
 * Outcome of a ktlint tool call, decided where it is known and never guessed back from the text.
 *
 * - [Success]: ktlint ran and did its job. Violations are an answer, not a failure of the tool: [text] is the check
 *   report, or the formatting report listing the violations left to fix by hand.
 * - [Error]: the tool could not do its job (bad input, path refused, timeout, interruption): [text] says why.
 */
sealed interface KtlintToolResult {
    val text: String

    data class Success(
        override val text: String,
    ) : KtlintToolResult

    data class Error(
        override val text: String,
    ) : KtlintToolResult
}

/** `Success` -> success, `Error` -> `KTLINT_ERROR` (its text is prefixed with `ERROR: `). */
internal fun KtlintToolResult.toToolExecutionResult(): ToolExecutionResult =
    when (this) {
        is KtlintToolResult.Success -> ToolExecutionResult.success(output = text)
        is KtlintToolResult.Error -> ToolExecutionResult.error(output = "ERROR: $text", errorType = KTLINT_ERROR)
    }

/** The agent did not provide the mandatory `timeoutSeconds`: nothing is run, the answer names the parameter. */
internal fun missingTimeoutResult(): ToolExecutionResult =
    KtlintToolResult.Error(text = KtlintToolTexts.MISSING_TIMEOUT_MESSAGE).toToolExecutionResult()

/** Parameter descriptions shared by the two ktlint tools. */
internal object KtlintToolTexts {
    const val FILES_PARAM_DESCRIPTION =
        "Relative paths of .kt / .kts files, never directories, e.g. [\"engine/src/main/Foo.kt\", \"cli/src/Main.kt\"]. " +
            "Directories are refused."

    private const val ON_EXPIRY = "the ktlint run stops"

    /** Message returned when the agent did not provide `timeoutSeconds` at all. */
    val MISSING_TIMEOUT_MESSAGE: String = ToolTimeout.missingMessage(onExpiry = ON_EXPIRY)

    val TIMEOUT_PARAM_DESCRIPTION: String =
        ToolTimeout.paramDescription(onExpiry = ON_EXPIRY) +
            "Size it to the number of files: ktlint needs a few seconds per file, about 60 is enough for a handful."
}
