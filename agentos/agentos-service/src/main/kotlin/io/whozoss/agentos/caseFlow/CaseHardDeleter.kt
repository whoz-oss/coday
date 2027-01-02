package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.namespace.NamespaceCaseListUpdateBroadcaster
import mu.KLogging
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * What [CaseHardDeleter.hardDelete] did. [cases] and [events] count what was physically removed, and are 0 unless the
 * outcome is [Outcome.ERASED].
 */
data class CaseErasure(
    val outcome: Outcome,
    val cases: Int = 0,
    val events: Int = 0,
) {
    enum class Outcome {
        /** The case and its sub-cases are gone, with everything stored for them. */
        ERASED,

        /** There was no such case: nothing to remove, which is what a second call finds. */
        ABSENT,

        /** An execution is still stopping, or a worktree could not be released yet: nothing was erased, try again later. */
        DEFERRED,
    }
}

/**
 * Hard-deletes a case: the one component that removes a case and everything stored for it, for good. Where the ordinary
 * deletion of a case hides it (`removed`), this one leaves nothing behind that can be read back.
 *
 * It removes the case and its whole family of sub-cases (whether or not they were already soft-deleted, and whatever
 * their depth): their events with the child nodes and relationships the events hold, the feedback given on them, the
 * notifications about them, their workspace bindings and Git worktree, their exchange directories, and the case nodes
 * with their relationships (roles of users, favourites, read marks). Users, namespaces and usage records stay: a usage
 * record holds tokens and costs, never content, and the cost reports rely on them.
 *
 * Order matters, because an interruption half-way is recovered by calling again. The runtimes are stopped and the cases
 * soft-deleted first (the release of a worktree starts from deleted cases). Nothing is erased while an execution is still
 * stopping, nor while a worktree cannot be released (it is refused, not forced, when it holds work): the call then
 * changes nothing more and answers [CaseErasure.Outcome.DEFERRED]. Then the files, the events, the feedback, the
 * notifications and the bindings go, and the case nodes last, since the family is found from them.
 *
 * Idempotent: a call for a case that is gone is a no-op. Called with a sub-case, it erases that sub-case and its
 * descendants and leaves the rest of the family, and its worktree, in place.
 *
 * It checks no permission: the caller decides who may erase what.
 */
@Service
class CaseHardDeleter(
    private val caseService: CaseService,
    private val caseRepository: CaseRepository,
    private val store: CaseErasureStore,
    private val exchangeStorageService: ExchangeStorageService,
    private val caseListUpdateBroadcaster: NamespaceCaseListUpdateBroadcaster,
    /** Null without Git workspaces: a family that still holds a worktree then cannot be erased. */
    private val workspaceRelease: CaseWorkspaceRelease? = null,
) {
    /**
     * Erases the case [caseId] and its descendants.
     *
     * @throws java.io.IOException when a file cannot be deleted; what was removed stays removed and a new call finishes
     */
    fun hardDelete(caseId: UUID): CaseErasure =
        when (val root = caseRepository.findByIds(listOf(caseId), withRemoved = true).firstOrNull()) {
            null -> CaseErasure(CaseErasure.Outcome.ABSENT)
            else -> eraseFamily(root)
        }

    private fun eraseFamily(root: Case): CaseErasure {
        val family = listOf(root.id) + store.descendantsOf(root.id)
        val members = caseRepository.findByIds(family, withRemoved = true)
        // CaseService.delete stops a live runtime and cascades to its sub-cases, so the order of the members does not matter.
        members.filterNot { it.metadata.removed }.forEach { caseService.delete(it.id) }
        return when {
            caseService.hasRunningExecutions(family) -> deferred(root, "an execution is still stopping")
            !releaseWorkspaces(family) -> deferred(root, "a worktree could not be released yet")
            else -> erase(root, family, members)
        }
    }

    private fun erase(
        root: Case,
        family: List<UUID>,
        members: List<Case>,
    ): CaseErasure {
        members.forEach { exchangeStorageService.deleteCaseDirectory(it.namespaceId, it.id, it.metadata.created) }
        val events = store.eraseEvents(family)
        store.eraseFeedback(family)
        store.eraseNotifications(family)
        store.eraseBindings(family)
        val cases = store.eraseCases(family)
        caseListUpdateBroadcaster.publishCaseUpdated(root.namespaceId)
        logger.info { "Case family ${root.id} erased: $cases case(s), $events event(s)" }
        return CaseErasure(CaseErasure.Outcome.ERASED, cases = cases, events = events)
    }

    private fun deferred(
        root: Case,
        reason: String,
    ): CaseErasure {
        logger.warn { "Case family ${root.id} kept for now: $reason" }
        return CaseErasure(CaseErasure.Outcome.DEFERRED)
    }

    /** True when no case of [family] owns a worktree any more. Every owner is tried, so one refusal blocks only itself. */
    private fun releaseWorkspaces(family: List<UUID>): Boolean =
        store
            .workspaceOwners(family)
            .map { owner -> workspaceRelease?.release(owner) ?: false }
            .all { it }

    private companion object : KLogging()
}
