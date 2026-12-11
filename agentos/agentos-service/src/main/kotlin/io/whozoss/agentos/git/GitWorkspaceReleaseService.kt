package io.whozoss.agentos.git

import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import mu.KLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant
import java.util.UUID

/**
 * Decides which active families lose their worktree to free disk space: the ones that have been quiet for
 * [GitWorkspaceReleaseProperties.inactiveAfter] (or any, under disk pressure) and whose work is entirely
 * on the remote. The removal itself, with its own safeguards, is [GitWorkspaceLifecycleService.release].
 *
 * The family is inactive when none of its cases (the root and every descendant) received a message, and its
 * worktree was not restored, in that time. A restore is activity: the user asked for the worktree, so a family
 * restored within the delay is kept even under disk pressure (the high watermark still refuses new preparations).
 * The work is safe when the worktree is detached at its frozen base, or on a branch that the remote
 * branch of the same name contains. Whatever else (unpushed commits, a branch the remote does not have, a
 * remote that cannot be reached) keeps the worktree, and the reason is recorded for the user. The pull
 * request state is deliberately not a signal: it is never sufficient on its own.
 *
 * The checks, which reach the network, run outside the family lock.
 */
@Service
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class GitWorkspaceReleaseService(
    private val bindings: CaseResourceBindingService,
    private val cases: CaseRepository,
    private val events: CaseEventService,
    private val workspaces: CaseWorkspaceResolver,
    private val status: GitWorkspaceStatusService,
    private val lifecycle: GitWorkspaceLifecycleService,
    private val properties: GitWorkspaceReleaseProperties,
    private val clock: Clock,
    private val disk: WorktreeDiskGuard? = null,
) {
    /**
     * Position of the release sweep. Only the worker's sweep reads and writes it, one pass at a time, so
     * passes on different pool threads always see the last position.
     */
    @Volatile
    private var cursor: CaseResourceBindingCursor? = null

    /**
     * Look at the next few ready (or half-released) workspaces and release the ones that qualify.
     *
     * @return the root cases whose held turns can be resumed: their workspace is released, or a release that
     *   was under way was given up and the workspace is ready again.
     */
    fun releaseInactiveFamilies(stopRequested: () -> Boolean): List<UUID> {
        if (!properties.enabled) return emptyList()
        val statuses = listOf(CaseResourceStatus.READY, CaseResourceStatus.RELEASING)
        val page = bindings.findByStatusIn(statuses, RELEASE_BATCH_SIZE, cursor)
        val batch = if (page.isEmpty() && cursor != null) bindings.findByStatusIn(statuses, RELEASE_BATCH_SIZE) else page
        // Advance even when a family cannot be released, so blocked ones cannot starve the later ones.
        cursor = batch.takeIf { it.size == RELEASE_BATCH_SIZE }?.last()?.let(CaseResourceBindingCursor::after)
        val released = mutableListOf<UUID>()
        for (binding in batch) {
            if (stopRequested()) break
            try {
                if (examine(binding)) released += binding.rootCaseId
            } catch (e: Exception) {
                logger.warn(e) { "Could not examine the worktree of case ${binding.rootCaseId} for release" }
            }
        }
        return released
    }

    /** Whether the family's held turns can be resumed once [binding] has been looked at. */
    private fun examine(binding: CaseResourceBinding): Boolean {
        val root = cases.findByIds(listOf(binding.rootCaseId), withRemoved = true).firstOrNull()
        if (root == null || root.metadata.removed || binding.settings == null) return false
        val worktreesRoot = workspaces.of(binding).worktreePath.parent
        // Also registers the gauges of this worktrees root.
        val pressure = disk?.underPressure(worktreesRoot) == true
        if (binding.status == CaseResourceStatus.READY && keepForNow(binding, root, pressure)) {
            if (binding.cleanupReason != null) lifecycle.noteKept(root.id, null)
            return false
        }
        val head = runCatching { status.localHead(binding) }.getOrNull()
        if (head == null) {
            return when (binding.status) {
                // Nothing left to read: the removal had already taken the worktree. Finish it, or record why not.
                CaseResourceStatus.RELEASING -> lifecycle.release(root.id, null).status == CaseResourceStatus.RELEASED
                else -> keep(binding, CANNOT_READ_HEAD)
            }
        }
        val refusal = unsafeReason(binding, head)
        return when {
            refusal == null -> lifecycle.release(root.id, GitWorkspaceLifecycleService.ReleaseCandidate(head.sha, head.branch))
                .status == CaseResourceStatus.RELEASED
            binding.status == CaseResourceStatus.RELEASING -> {
                // Removal never started: back to ready. Started: its commit is retained, finish it.
                val abandoned = lifecycle.abandonRelease(root.id, refusal)
                // Back to ready: a turn the gate held meanwhile must not wait for another message.
                abandoned.status == CaseResourceStatus.READY ||
                    (
                        abandoned.status == CaseResourceStatus.RELEASING &&
                            lifecycle.release(root.id, null).status == CaseResourceStatus.RELEASED
                    )
            }
            else -> keep(binding, refusal)
        }
    }

    private fun keep(binding: CaseResourceBinding, reason: String): Boolean {
        lifecycle.noteKept(binding.rootCaseId, reason)
        return false
    }

    /**
     * Whether a ready family is left alone this pass: restored within the delay (even under disk pressure), or,
     * without pressure, active within the delay.
     */
    private fun keepForNow(
        binding: CaseResourceBinding,
        root: Case,
        pressure: Boolean,
    ): Boolean {
        val cutoff = clock.instant().minus(properties.inactiveAfter)
        val restored = binding.restoredAt
        return when {
            restored != null && restored > cutoff -> true
            pressure -> false
            else -> lastActivity(root.id, root.metadata.created, restored) > cutoff
        }
    }

    /** The latest of the root's creation, its restore and the last message of any case of the family. */
    private fun lastActivity(
        rootId: UUID,
        rootCreated: Instant,
        restoredAt: Instant?,
    ): Instant {
        val family = listOf(rootId) + cases.findDescendants(rootId).map { it.id }
        return (events.findLastMessageTimestamps(family).values + listOfNotNull(rootCreated, restoredAt)).max()
    }

    /** Why the work of [head] may not be only here, null when it is safe on the remote. */
    private fun unsafeReason(binding: CaseResourceBinding, head: GitWorkspaceStatusService.LocalHead): String? {
        val branch = head.branch
        return when {
            branch == null -> DETACHED_UNSAFE.takeUnless { head.sha == binding.baseSha }
            else -> try {
                "The branch '$branch' has commits that are not on the remote, or is not on the remote."
                    .takeUnless { status.remoteContains(binding, branch, head.sha) }
            } catch (e: Exception) {
                logger.warn(e) { "Cannot confirm that the branch of case ${binding.rootCaseId} is on the remote" }
                CANNOT_CONFIRM_REMOTE
            }
        }
    }

    companion object : KLogging() {
        /** Bindings looked at per worker tick: each one may talk to the remote. */
        private const val RELEASE_BATCH_SIZE = 5

        internal const val CANNOT_READ_HEAD = "Cannot read the worktree's current commit."
        internal const val DETACHED_UNSAFE = "The worktree is on a detached commit that is not on the remote."
        internal const val CANNOT_CONFIRM_REMOTE = "Cannot confirm that the work is on the remote."
    }
}
