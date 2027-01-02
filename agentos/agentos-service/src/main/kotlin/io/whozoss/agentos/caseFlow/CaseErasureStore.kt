package io.whozoss.agentos.caseFlow

import java.time.Instant
import java.util.UUID

/**
 * Where a keyset page of [CaseErasureStore.rootsCreatedBefore] stopped: the creation time and the id of the last case
 * of the previous page.
 */
data class RootCursor(
    val created: Instant,
    val id: UUID,
)

/**
 * What [CaseHardDeleter] and the retention purge need from the store to erase a case for good.
 *
 * Every `erase*` operation physically removes what it names, is idempotent (a second call removes nothing) and takes
 * the ids of the cases concerned, so that a family of cases is erased in a handful of calls rather than one per case.
 * They are kept separate, and ordered by the caller, so that an erasure interrupted half-way can be finished by running
 * it again: the case nodes, from which a family is discovered, go last.
 */
interface CaseErasureStore {
    /** The ids of every descendant of [rootId], at any depth, soft-deleted ones included. [rootId] itself is not in it. */
    fun descendantsOf(rootId: UUID): List<UUID>

    /** The ids among [caseIds] that own a workspace binding still holding a worktree, whether or not Git workspaces are on. */
    fun workspaceOwners(caseIds: Collection<UUID>): Set<UUID>

    /** Removes the events of [caseIds], with the child nodes and relationships they hold. Returns how many events went. */
    fun eraseEvents(caseIds: Collection<UUID>): Int

    /** Removes the feedback given in [caseIds], comments included. Returns how many went. */
    fun eraseFeedback(caseIds: Collection<UUID>): Int

    /** Removes the notifications about [caseIds] and their deliveries. Returns how many notifications went. */
    fun eraseNotifications(caseIds: Collection<UUID>): Int

    /** Removes the workspace bindings owned by [caseIds]. Returns how many went. */
    fun eraseBindings(caseIds: Collection<UUID>): Int

    /**
     * Removes the case nodes [caseIds] and every relationship they hold: namespace, parent and child links, the roles of
     * users on them, their favourite and read marks. The users themselves stay. Returns how many cases went.
     */
    fun eraseCases(caseIds: Collection<UUID>): Int

    /** When the most recent event of [caseIds] happened, every type counted, or null when none of them has an event. */
    fun latestEventAt(caseIds: Collection<UUID>): Instant?

    /**
     * A page of top-level cases created before [cutoff], oldest first, strictly after [after] when given. A case created
     * after the cutoff cannot have had activity before it. Soft-deleted cases are included: their data may still be stored.
     */
    fun rootsCreatedBefore(
        cutoff: Instant,
        after: RootCursor?,
        limit: Int,
    ): List<Case>
}
