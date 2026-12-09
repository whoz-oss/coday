package io.whozoss.agentos.git

import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

/**
 * The Git association of a namespace, as the namespace settings screen sees it.
 *
 * A dedicated projection rather than the raw integration configuration: the screen needs the
 * preparation state of the checkout alongside the settings, and must never expose a secret — the
 * service account appears as a name (or a legacy id), never as a token.
 */
@Schema(name = "NamespaceGit")
data class NamespaceGitResource(
    /**
     * False when the namespace has no repository associated. Every other field is then empty: null,
     * or false for [autoWorktreeForRootCases].
     */
    val associated: Boolean,
    val repositoryUrl: String? = null,
    val mainBranch: String? = null,
    /** Name of the auth setting used for the Git operations, resolved like an integration's. Never the secret. */
    val serviceAuthSettingName: String? = null,
    /** Legacy reference: set only on an association saved by id, until it is saved again by name. */
    val serviceAuthSettingId: UUID? = null,
    /** Whether a new root case gets a detached worktree. */
    val autoWorktreeForRootCases: Boolean = false,
    val setupCommand: String? = null,
    @Schema(description = "Git root expression as saved, possibly starting with {{NAMESPACE_CONFIG_PATH}}")
    val gitRootPath: String? = null,
    @Schema(description = "Worktrees folder expression as saved. Null when the default is used")
    val worktreesPath: String? = null,
    @Schema(description = "Absolute Git root the expression resolves to now. Null when none is set or it cannot be resolved")
    val resolvedGitRootPath: String? = null,
    @Schema(
        description =
            "Absolute folder that holds the case worktrees (the default when worktreesPath is not set). " +
                "Null when it cannot be resolved",
    )
    val resolvedWorktreesPath: String? = null,
    @Schema(description = "Preparation state of the namespace repository. Null while no clone has been attempted")
    val checkoutStatus: RepositoryCheckoutStatus? = null,
    /** Operator-facing reason when the checkout failed. Never a secret. */
    val checkoutFailureReason: String? = null,
    val lastFetchedAt: Instant? = null,
)
