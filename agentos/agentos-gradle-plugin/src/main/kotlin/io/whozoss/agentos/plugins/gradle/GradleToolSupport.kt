package io.whozoss.agentos.plugins.gradle

import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.sdk.tool.ToolSchema
import io.whozoss.agentos.sdk.tool.ToolTimeout
import tools.jackson.databind.JsonNode

/**
 * Outcome of a Gradle tool call, decided where it is known and never guessed back from the text.
 *
 * - [Success]: Gradle ran and succeeded.
 * - [Failure]: Gradle ran and failed (build, compilation or tests): [text] is its report, the answer the agent needs.
 * - [Error]: the tool could not do its job (bad input, no `gradlew`, timeout, interruption): [text] says why.
 */
sealed interface GradleToolResult {
    val text: String

    data class Success(
        override val text: String,
    ) : GradleToolResult

    data class Failure(
        override val text: String,
    ) : GradleToolResult

    data class Error(
        override val text: String,
    ) : GradleToolResult

    companion object {
        /** [Success] when Gradle exited with 0, [Failure] otherwise. */
        fun ofExit(
            exitCode: Int,
            text: String,
        ): GradleToolResult = if (exitCode == 0) Success(text) else Failure(text)
    }
}

/** `Success` -> success, `Failure` -> `GRADLE_FAILURE`, `Error` -> `GRADLE_ERROR` (its text is prefixed with `ERROR: `). */
internal fun GradleToolResult.toToolExecutionResult(): ToolExecutionResult =
    when (this) {
        is GradleToolResult.Success -> ToolExecutionResult.success(text)
        is GradleToolResult.Failure -> ToolExecutionResult.error(text, errorType = "GRADLE_FAILURE")
        is GradleToolResult.Error -> ToolExecutionResult.error("ERROR: $text", errorType = "GRADLE_ERROR")
    }

/** What happens to a Gradle run whose time box expires, as told to the agent. */
private const val ON_EXPIRY = "the Gradle run is killed"

/** Start of the `timeoutSeconds` param description of the Gradle tools; each tool appends its own sizing advice. */
internal val TIMEOUT_PARAM_DESCRIPTION: String = ToolTimeout.paramDescription(onExpiry = ON_EXPIRY)

/** The agent did not provide the mandatory `timeoutSeconds`: nothing is run, the answer names the parameter. */
internal fun missingTimeoutResult(): ToolExecutionResult =
    GradleToolResult.Error(ToolTimeout.missingMessage(onExpiry = ON_EXPIRY)).toToolExecutionResult()

/** Name of the optional input property that selects a Git worktree, offered only when the integration enables it. */
internal const val WORKTREE_PARAM = "worktree"

/** Description of the `worktree` input property. */
private const val WORKTREE_PARAM_DESCRIPTION =
    "Optional name of a Git worktree of the project to build instead of the project itself: the name of one directory " +
        "of the configured worktrees directory (e.g. 'pagination'; a branch 'feature/x/issue-1' has its worktree directory " +
        "named 'feature-x-issue-1'), never a path. Relative file paths then resolve against that worktree. " +
        "Leave null to build the project itself."

/** The `worktree` property to add to a tool schema, or nothing when the integration does not enable worktrees. */
internal fun GradleRunner.worktreeSchemaProperty(): Map<String, JsonNode> =
    when {
        worktreesEnabled -> mapOf(WORKTREE_PARAM to ToolSchema.string(WORKTREE_PARAM_DESCRIPTION))
        else -> emptyMap()
    }

/** The sentence to append to a tool description, or an empty text when the integration does not enable worktrees. */
internal fun GradleRunner.worktreeDescription(): String =
    when {
        worktreesEnabled -> {
            "\nPass 'worktree' (the name of a Git worktree of the project, never a path) to build that worktree instead of " +
                "the project itself; every other parameter then applies to it."
        }

        else -> {
            ""
        }
    }

/**
 * The runner a tool call must use: this one when no [worktree] is asked for, else the one re-rooted on that worktree.
 * A refusal comes back as a [GradleToolResult.Error] with an actionable message, never as an exception.
 */
internal fun GradleRunner.selectFor(worktree: String?): Result<GradleRunner> =
    when (worktree) {
        null -> {
            Result.success(this)
        }

        else -> {
            try {
                Result.success(forWorktree(name = worktree))
            } catch (e: WorktreeResolutionException) {
                Result.failure(e)
            }
        }
    }
