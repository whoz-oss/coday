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
     * Find the cases shared with [userId] by someone else, across every namespace: a direct ADMIN or MEMBER relation
     * on the case, and not its creator ([io.whozoss.agentos.sdk.entity.EntityMetadata.createdBy]). A legacy case
     * without a recorded creator counts only when [userId] holds no direct relation on its namespace.
     * Implementations must exclude soft-deleted cases.
     */
    fun findSharedWithUser(userId: UUID): List<Case>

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
