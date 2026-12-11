package io.whozoss.agentos.git

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Thresholds on the disk holding the worktrees, bound from `agentos.git.workspaces.disk`. Both are
 * used-space ratios of the file store, between 0 and 1.
 *
 * | Property | Env var | Default | Purpose |
 * | --- | --- | --- | --- |
 * | `lowWatermark` | `AGENTOS_GIT_WORKSPACES_DISK_LOW_WATERMARK` | `0.85` | Above it, safe families are released without waiting for their inactivity delay |
 * | `highWatermark` | `AGENTOS_GIT_WORKSPACES_DISK_HIGH_WATERMARK` | `0.95` | Above it, preparing or restoring a worktree is refused |
 */
@ConfigurationProperties(prefix = "agentos.git.workspaces.disk")
data class GitWorktreeDiskProperties(
    val lowWatermark: Double = 0.85,
    val highWatermark: Double = 0.95,
) {
    init {
        require(lowWatermark in 0.0..1.0 && highWatermark in 0.0..1.0 && lowWatermark <= highWatermark) {
            "agentos.git.workspaces.disk watermarks must be ratios in 0..1 with low-watermark <= high-watermark"
        }
    }
}
