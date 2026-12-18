package io.whozoss.agentos.git

import org.springframework.boot.context.properties.ConfigurationProperties
import java.time.Duration

/**
 * Release of the worktree of an inactive case family, bound from `agentos.git.workspaces.release`.
 *
 * | Property | Env var | Default | Purpose |
 * | --- | --- | --- | --- |
 * | `enabled` | `AGENTOS_GIT_WORKSPACES_RELEASE_ENABLED` | `true` | Release the worktrees of inactive families |
 * | `inactiveAfter` | `AGENTOS_GIT_WORKSPACES_RELEASE_INACTIVE_AFTER` | `7d` | Time without any message in the family before its worktree may be released |
 */
@ConfigurationProperties(prefix = "agentos.git.workspaces.release")
data class GitWorkspaceReleaseProperties(
    val enabled: Boolean = true,
    val inactiveAfter: Duration = Duration.ofDays(7),
) {
    init {
        require(!inactiveAfter.isNegative) { "agentos.git.workspaces.release.inactive-after must not be negative" }
    }
}
