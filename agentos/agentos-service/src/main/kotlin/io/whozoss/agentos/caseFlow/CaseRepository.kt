package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.entity.EntityRepository
import java.util.UUID

/**
 * Repository for [Case] persistence.
 *
 * Parent type is UUID representing the namespaceId.
 */
interface CaseRepository : EntityRepository<Case, UUID> {
    /**
     * Find cases in a namespace that [userId] is allowed to see.
     *
     * Permission rule for Case (owner-private, FR15):
     * - User has a direct `[:ADMIN]` or `[:MEMBER]` relation on the case, or
     * - User has a direct `[:ADMIN]` relation on the parent namespace (transitive
     *   ADMIN). Namespace MEMBER does NOT grant transitive READ on cases.
     *
     * Super-admin callers must be handled upstream (controller short-circuits
     * and uses [findByParent] directly to avoid going through this filter).
     *
     * Implementations must exclude soft-deleted cases.
     */
    fun findAccessibleByUserInNamespace(
        userId: UUID,
        namespaceId: UUID,
    ): List<Case>

    /**
     * Find all cases concerning [userId] across every namespace.
     *
     * A case concerns a user when they have a direct ADMIN or MEMBER relation on it.
     * Namespace-level ADMIN is intentionally excluded so that a namespace admin only
     * sees their own threads, not every case in the namespace.
     * Implementations must exclude soft-deleted cases.
     */
    fun findConcerningUser(userId: UUID): List<Case>

    /**
     * Find all cases concerning [userId] scoped to a single [namespaceId].
     *
     * Same permission rule as [findConcerningUser] (direct ADMIN or MEMBER on the case),
     * but restricted to the given namespace.
     * Implementations must exclude soft-deleted cases.
     */
    fun findConcerningUserInNamespace(
        userId: UUID,
        namespaceId: UUID,
    ): List<Case>

    /**
     * Find all non-removed cases of the project [projectId], sub-cases included, whoever they concern.
     * The caller is responsible for checking that the user may read the project.
     */
    fun findByProject(projectId: UUID): List<Case>

    /**
     * Find the cases that use the work environment [environmentId], sub-cases included, by their
     * [Case.environmentId] only (no walk up the hierarchy). Removed cases are left out unless [withRemoved] is true,
     * and then they come with the others.
     */
    fun findByEnvironmentId(
        environmentId: UUID,
        withRemoved: Boolean = false,
    ): List<Case>

    /**
     * The non-removed cases **without** an [Case.environmentId] that descend from [caseId] through [Case.parentCaseId],
     * deleted ancestors followed too (a deleted parent does not cut its children off). Bounded in depth, so a cycle in
     * damaged data ends. Not the cases that use an environment: those are [findByEnvironmentId].
     *
     * It exists for the cleanup of a work environment, which must not remove a worktree that a case may still use
     * while that case was missed by the migration. Transitional like `WorkEnvironment.createdForCaseId` (#2242, step 3).
     */
    fun findUnstampedDescendants(caseId: UUID): List<Case>

    /**
     * The most recent modification of a non-removed case of each of [projectIds]. A project with no case is absent from
     * the result. One query for the whole set.
     */
    fun lastModifiedByProject(projectIds: Collection<UUID>): Map<UUID, java.time.Instant>

    /**
     * Find all active (non-removed), non-terminal sub-cases whose [Case.parentCaseId] matches [parentCaseId].
     *
     */
    fun findActiveByParentCaseId(parentCaseId: UUID): List<Case>

    /**
     * Count the number of ancestor hops from [caseId] up through the parentCaseId chain.
     *
     * Returns 0 when [caseId] has no parent, 1 when it has one parent, etc.
     * Used to enforce a maximum delegation depth before creating a new sub-case.
     */
    fun countAncestorDepth(caseId: UUID): Int

    /**
     * Find all active, non-terminal descendants of [caseId] via the [:PARENT_OF] chain,
     * up to 10 levels deep, ordered leaves-first.
     *
     * Used by [io.whozoss.agentos.caseFlow.CaseService.killCase] to collect the full
     * subtree in one query instead of recursing through [findActiveByParentCaseId].
     */
    fun findActiveDescendants(caseId: UUID): List<Case>

    /**
     * Find all non-removed descendants of [caseId] via the [:PARENT_OF] chain, whatever their status,
     * up to 10 levels deep, ordered leaves-first, each descendant returned once.
     *
     * Unlike [findActiveDescendants], terminal descendants (KILLED, ERROR) are included.
     * Used by [io.whozoss.agentos.caseFlow.CaseService.delete] to cascade a deletion to the whole subtree.
     */
    fun findDescendants(caseId: UUID): List<Case>

    /**
     * Create the [:PARENT_OF] graph relationship from [parentCaseId] to [childCaseId].
     *
     * Called after persisting a sub-case so the ancestor-depth query can traverse the chain.
     */
    fun linkParentToChild(
        parentCaseId: UUID,
        childCaseId: UUID,
    )
}
