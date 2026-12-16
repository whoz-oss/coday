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
     * The latest non-removed case of [namespaceId] whose [Case.externalThreadId] equals [externalThreadId], that
     * [creatorId] created ([io.whozoss.agentos.sdk.entity.EntityMetadata.createdBy]) and on which that user still holds a
     * DIRECT `ADMIN` relation; null when there is none. The key is compared whole, never as a prefix. Another user's
     * case is never returned, even one shared with them as ADMIN.
     */
    fun findLatestByExternalThreadId(
        namespaceId: UUID,
        creatorId: UUID,
        externalThreadId: String,
    ): Case?

    /**
     * Same as [findLatestByExternalThreadId], on [Case.externalReplyThreadId]: the case whose BOT message has the key
     * [externalReplyThreadId]. Same isolation: namespace, creator, not removed, direct `ADMIN`, equality, latest first, one result.
     */
    fun findLatestByExternalReplyThreadId(
        namespaceId: UUID,
        creatorId: UUID,
        externalReplyThreadId: String,
    ): Case?

    /**
     * The cases that could still be the target of a reply under a bot message the service has not learned the id of: this user's, in
     * this namespace, created by them, with a direct `ADMIN`, not removed, whose [Case.externalThreadId] starts with
     * [keyPrefix], fully matches the regular expression [keyPattern] (the exact shape of a per-message key) and whose
     * [Case.externalReplyThreadId] is null; newest first, at most [limit]. The order only BOUNDS how many are
     * asked, it never says which one is the answer.
     */
    fun findReplyCandidates(
        namespaceId: UUID,
        creatorId: UUID,
        keyPrefix: String,
        keyPattern: String,
        limit: Int,
    ): List<Case>

    /**
     * Sets [Case.externalReplyThreadId] of [caseId], and nothing else: not a full save, which would race with a status change.
     */
    fun setExternalReplyThreadId(
        caseId: UUID,
        externalReplyThreadId: String,
    )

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
     * Create the [:PARENT_OF] graph relationship from [parentCaseId] to [childCaseId].
     *
     * Called after persisting a sub-case so the ancestor-depth query can traverse the chain.
     */
    fun linkParentToChild(
        parentCaseId: UUID,
        childCaseId: UUID,
    )
}
