package io.whozoss.factory.agentattempt.service

import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.DurableAgentAttemptJournalEntry
import io.whozoss.factory.agentattempt.domain.IdempotencyKeyCollisionException
import io.whozoss.factory.agentattempt.persistence.DurableAgentAttemptRepository
import io.whozoss.factory.agentattempt.persistence.ScopedDurableAgentAttempt
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.worktree.WorktreeExecutionOccupancyService
import io.whozoss.factory.worktree.domain.WorktreeExecutionOccupancyStaleRelease
import io.whozoss.factory.worktree.domain.WorktreeExecutionOccupancyStatus
import io.whozoss.factory.worktree.persistence.Neo4jWorktreeExecutionOccupancyRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Instant

/**
 * Transactional application service of the durable execution attempt lifecycle
 * (Lot C durable-execution).
 *
 * Exposes the atomic claim, the owner-guarded intermediate transitions and the
 * lease-fenced finalization on top of [DurableAgentAttemptRepository]. The
 * intended caller is the SSE/execution adapter (built in parallel, out of scope
 * here); this service is deliberately **not** wired into `SessionRunService`.
 */
@Service
class DurableAgentAttemptService(
    private val repository: DurableAgentAttemptRepository,
    private val occupations: Neo4jWorktreeExecutionOccupancyRepository? = null,
) {

    /**
     * Idempotently register a bridge-supplied attempt. A re-submission with the
     * same `attemptId` returns the existing record without altering its state.
     */
    @Transactional
    fun register(
        scope: TenantScope,
        attempt: DurableAgentAttempt,
        now: Instant = Instant.now(),
    ): DurableAgentAttempt = repository.register(scope, attempt, now)

    /**
     * The next attempt number of a workflow step (`MAX(attemptNumber) + 1`, or
     * 1 when the step has no attempt yet). A retry registers a brand-new
     * attempt with this number; a terminal attempt is never reactivated.
     */
    @Transactional(readOnly = true)
    fun nextAttemptNumber(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
    ): Int = repository.nextAttemptNumber(scope, namespaceId, workflowId, stepId)

    /**
     * Register the RETRY attempt of a step: a brand-new [DurableAgentAttempt]
     * whose [DurableAgentAttempt.attemptNumber] is exactly
     * [nextAttemptNumber] and whose [DurableAgentAttempt.attemptId] is
     * genuinely new (see
     * [io.whozoss.factory.capability.CapabilityExecutionService.retryAttemptId]).
     * The prior attempt — terminal or not — is left strictly untouched: a
     * terminal attempt is an immutable record of the earlier try and is never
     * reactivated.
     *
     * Defensive guards: a mismatched [DurableAgentAttempt.attemptNumber] is an
     * [IllegalArgumentException]; an [DurableAgentAttempt.attemptId] that
     * already exists is an [IdempotencyKeyCollisionException] — a retry must
     * never silently reuse (and thereby reactivate) a prior attempt.
     */
    @Transactional
    fun registerRetry(
        scope: TenantScope,
        attempt: DurableAgentAttempt,
        now: Instant = Instant.now(),
    ): DurableAgentAttempt {
        val next = repository.nextAttemptNumber(scope, attempt.namespaceId, attempt.workflowId, attempt.stepId)
        require(attempt.attemptNumber == next) {
            "Retry attempt number ${attempt.attemptNumber} is not the next attempt number $next " +
                "of step '${attempt.stepId}' (a retry must increment, never reuse, a prior attempt number)"
        }
        repository.find(scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId)?.let {
            throw IdempotencyKeyCollisionException(
                "Retry attempt '${attempt.attemptId}' already exists as '${it.status.dbValue}' — " +
                    "a retry must register a brand-new attempt id",
                details = mapOf(
                    "attemptId" to attempt.attemptId,
                    "workflowId" to attempt.workflowId,
                    "stepId" to attempt.stepId,
                    "existingStatus" to it.status.dbValue,
                ),
            )
        }
        return repository.register(scope, attempt, now)
    }

    /**
     * Registers an answer successor and, when N owns a worktree, transfers that exact active
     * handle to N+1 without a RELEASED intermediate state. The caller owns the surrounding answer
     * transaction, so interaction close, supersession, registration and transfer roll back together.
     */
    @Transactional
    fun supersedeAndRegisterSuccessor(
        scope: TenantScope,
        predecessor: DurableAgentAttempt,
        successor: DurableAgentAttempt,
        now: Instant = Instant.now(),
        afterTransferAndBind: (() -> Unit)? = null,
    ): DurableAgentAttempt {
        val handleParts = listOf(
            predecessor.occupancyResourceIdentity,
            predecessor.occupancyOwnerKind,
            predecessor.occupancyOwnerId,
            predecessor.occupancyGeneration,
        )
        val hasAnyHandle = handleParts.any { it != null }
        val hasFullHandle = handleParts.all { it != null }
        if (hasAnyHandle && !hasFullHandle) {
            throw WorktreeExecutionOccupancyStaleRelease("Attempt '${predecessor.attemptId}' has a partial worktree occupancy handle")
        }
        val parentRun = predecessor.environmentRef != null || predecessor.parentCaseId != null
        if (parentRun && !hasFullHandle) {
            throw WorktreeExecutionOccupancyStaleRelease(
                "Parent-run attempt '${predecessor.attemptId}' has no complete worktree occupancy handle",
            )
        }
        if (hasFullHandle) {
            val expectedPredecessorOwner = WorktreeExecutionOccupancyService.agentOwnerId(
                predecessor.namespaceId, predecessor.workflowId, predecessor.stepId, predecessor.attemptId,
            )
            if (predecessor.environmentRef == null || predecessor.occupancyOwnerKind != AGENT_OWNER_KIND ||
                predecessor.occupancyOwnerId != expectedPredecessorOwner
            ) {
                throw WorktreeExecutionOccupancyStaleRelease(
                    "Attempt '${predecessor.attemptId}' has an incoherent parent-run worktree occupancy handle",
                )
            }
        }
        requireSuccessorPreservesIdentity(predecessor, successor)
        repository.supersede(
            scope, predecessor.namespaceId, predecessor.workflowId, predecessor.stepId,
            predecessor.attemptId, predecessor.revision, now,
        )
        var registered = registerRetry(scope, successor, now)
        if (hasFullHandle) {
            registered = transferOccupancy(scope, predecessor, successor, registered, now, afterTransferAndBind)
        }
        return registered
    }

    /**
     * Registers the human RETRY successor of a FAILED (terminal) predecessor and, when the predecessor still holds
     * its physical worktree, hands that exact occupation over to the successor in the SAME transaction.
     *
     * The occupation is never released here: a release commits on its own and would survive a rollback of the
     * retry, leaving a failed step with a freed worktree and no successor. The transfer joins the caller's
     * transaction (it is `MANDATORY`), so registration, transfer and binding commit or roll back together.
     *
     * The predecessor is left untouched (it is not superseded, a failed attempt is already terminal). When it
     * carries no handle, or its occupation was already released (an accepted result released it) or is held by
     * someone else, there is nothing to transfer: the successor is only registered and acquires the worktree
     * itself when it runs, exactly like a first attempt.
     */
    @Transactional
    fun registerRetryTransferringOccupancy(
        scope: TenantScope,
        predecessor: DurableAgentAttempt,
        successor: DurableAgentAttempt,
        now: Instant = Instant.now(),
        afterTransferAndBind: (() -> Unit)? = null,
    ): DurableAgentAttempt = registerTransferring(scope, predecessor, successor, now, afterTransferAndBind, ::requireSuccessorPreservesIdentity)

    /**
     * Registers the successor in a new sub-case of the predecessor's root. As for the classic retry, the
     * occupation is transferred (never released) in the same transaction, leaving the predecessor untouched.
     */
    @Transactional
    fun registerSubCaseRetryTransferringOccupancy(
        scope: TenantScope,
        predecessor: DurableAgentAttempt,
        successor: DurableAgentAttempt,
        now: Instant = Instant.now(),
        afterTransferAndBind: (() -> Unit)? = null,
    ): DurableAgentAttempt = registerTransferring(scope, predecessor, successor, now, afterTransferAndBind, ::requireSuccessorJoinsRootAsSubCase)

    private fun registerTransferring(
        scope: TenantScope,
        predecessor: DurableAgentAttempt,
        successor: DurableAgentAttempt,
        now: Instant,
        afterTransferAndBind: (() -> Unit)?,
        guard: (DurableAgentAttempt, DurableAgentAttempt) -> Unit,
    ): DurableAgentAttempt {
        val handleParts = listOf(
            predecessor.occupancyResourceIdentity,
            predecessor.occupancyOwnerKind,
            predecessor.occupancyOwnerId,
            predecessor.occupancyGeneration,
        )
        if (handleParts.any { it != null } && !handleParts.all { it != null }) {
            throw WorktreeExecutionOccupancyStaleRelease("Attempt '${predecessor.attemptId}' has a partial worktree occupancy handle")
        }
        guard(predecessor, successor)
        val transfer = handleParts.all { it != null } && heldByPredecessor(scope, predecessor)
        if (transfer) {
            val expectedOwner = WorktreeExecutionOccupancyService.agentOwnerId(
                predecessor.namespaceId, predecessor.workflowId, predecessor.stepId, predecessor.attemptId,
            )
            if (predecessor.environmentRef == null || predecessor.occupancyOwnerKind != AGENT_OWNER_KIND ||
                predecessor.occupancyOwnerId != expectedOwner
            ) {
                throw WorktreeExecutionOccupancyStaleRelease(
                    "Attempt '${predecessor.attemptId}' has an incoherent worktree occupancy handle",
                )
            }
        }
        var registered = registerRetry(scope, successor, now)
        if (transfer) {
            registered = transferOccupancy(scope, predecessor, successor, registered, now, afterTransferAndBind)
        }
        return registered
    }

    /** True when the predecessor's exact handle is still the ACTIVE owner of its physical worktree. */
    private fun heldByPredecessor(scope: TenantScope, predecessor: DurableAgentAttempt): Boolean {
        val current = occupations?.find(predecessor.occupancyResourceIdentity!!) ?: return false
        return current.status == WorktreeExecutionOccupancyStatus.ACTIVE &&
            current.ownerScope == scope &&
            current.ownerKind == predecessor.occupancyOwnerKind &&
            current.ownerId == predecessor.occupancyOwnerId &&
            current.generation == predecessor.occupancyGeneration
    }

    private fun requireSuccessorJoinsRootAsSubCase(predecessor: DurableAgentAttempt, successor: DurableAgentAttempt) {
        val root = predecessor.rootCaseId
        if (successor.attemptId == predecessor.attemptId ||
            successor.namespaceId != predecessor.namespaceId || successor.workflowId != predecessor.workflowId ||
            successor.stepId != predecessor.stepId || successor.environmentRef != predecessor.environmentRef ||
            successor.expectedEnvironmentRevision != predecessor.expectedEnvironmentRevision ||
            root.isNullOrBlank() || successor.rootCaseId != root || successor.parentCaseId != root ||
            successor.caseId == predecessor.caseId || successor.caseId == root
        ) {
            throw WorktreeExecutionOccupancyStaleRelease("Sub-case successor does not join the predecessor's root case")
        }
    }

    private fun requireSuccessorPreservesIdentity(predecessor: DurableAgentAttempt, successor: DurableAgentAttempt) {
        if (successor.attemptId == predecessor.attemptId ||
            successor.namespaceId != predecessor.namespaceId || successor.workflowId != predecessor.workflowId ||
            successor.stepId != predecessor.stepId || successor.environmentRef != predecessor.environmentRef ||
            successor.expectedEnvironmentRevision != predecessor.expectedEnvironmentRevision ||
            successor.rootCaseId != predecessor.rootCaseId || successor.parentCaseId != predecessor.parentCaseId ||
            successor.caseId != predecessor.caseId
        ) {
            throw WorktreeExecutionOccupancyStaleRelease("Successor does not preserve predecessor execution identity")
        }
    }

    /** Fenced hand-off of the predecessor's exact handle to an already registered successor, then bind. */
    private fun transferOccupancy(
        scope: TenantScope,
        predecessor: DurableAgentAttempt,
        successor: DurableAgentAttempt,
        registered: DurableAgentAttempt,
        now: Instant,
        afterTransferAndBind: (() -> Unit)?,
    ): DurableAgentAttempt {
        val occupationRepository = occupations
            ?: throw WorktreeExecutionOccupancyStaleRelease("Worktree occupancy transfer repository is unavailable")
        val successorOwnerId = WorktreeExecutionOccupancyService.agentOwnerId(
            successor.namespaceId, successor.workflowId, successor.stepId, successor.attemptId,
        )
        val transferred = occupationRepository.transfer(
            scope = scope,
            resourceIdentity = predecessor.occupancyResourceIdentity!!,
            predecessorOwnerKind = predecessor.occupancyOwnerKind!!,
            predecessorOwnerId = predecessor.occupancyOwnerId!!,
            predecessorGeneration = predecessor.occupancyGeneration!!,
            successorOwnerKind = AGENT_OWNER_KIND,
            successorOwnerId = successorOwnerId,
        )
        val bound = repository.bindOccupancy(
            scope, registered, transferred.resourceIdentity, AGENT_OWNER_KIND,
            successorOwnerId, transferred.generation, now,
        )
        afterTransferAndBind?.invoke()
        return bound
    }

    /**
     * Atomically claim the attempt for [ownerToken]. Exactly one concurrent
     * claim wins; the losers are rejected with `ATTEMPT_CLAIM_CONFLICT`. A
     * repeated claim by the same owner is idempotent.
     */
    @Transactional
    fun claim(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        attemptId: String,
        ownerToken: String,
        leaseTtlMs: Long? = null,
        now: Instant = Instant.now(),
    ): DurableAgentAttempt = repository.claim(
        scope,
        namespaceId,
        workflowId,
        stepId,
        attemptId,
        ownerToken,
        leaseExpiresAt = leaseTtlMs?.let { now.plusMillis(it) },
        now = now,
    )

    /** Owner-guarded intermediate transition (`starting`, `running`, `waiting_human`). */
    @Transactional
    fun transition(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        attemptId: String,
        ownerToken: String,
        target: AgentAttemptStatus,
        lastObservedEventId: String? = null,
        now: Instant = Instant.now(),
    ): DurableAgentAttempt = repository.transition(
        scope,
        namespaceId,
        workflowId,
        stepId,
        attemptId,
        ownerToken,
        target,
        lastObservedEventId,
        now,
    )

    /**
     * Persists a freshly rotated server-side capability without changing the
     * attempt lifecycle. A concurrent lifecycle/token change wins and returns
     * null; terminal, cancelled or superseded attempts are never reactivated.
     */
    @Transactional
    fun bindOccupancy(
        scope: TenantScope,
        attempt: DurableAgentAttempt,
        resourceIdentity: String,
        ownerKind: String,
        ownerId: String,
        generation: Long,
        now: Instant = Instant.now(),
    ): DurableAgentAttempt = repository.bindOccupancy(
        scope, attempt, resourceIdentity, ownerKind, ownerId, generation, now,
    )

    fun replaceCapability(
        scope: TenantScope,
        attempt: DurableAgentAttempt,
        expectedCapabilityToken: String,
        capabilityToken: String,
        now: Instant = Instant.now(),
    ): DurableAgentAttempt? = repository.replaceCapability(
        scope, attempt, expectedCapabilityToken, capabilityToken, now,
    )

    /**
     * Finalize the attempt to a terminal [target], fenced on [ownerToken]: a
     * worker whose lease token diverged (expired, revoked or preempted) is
     * rejected with `ATTEMPT_LEASE_FENCED`. `succeeded` is reachable only from
     * `running` / `waiting_human` — a timeout, incomplete or unknown outcome
     * must be finalized as `indeterminate` (or `failed` / `interrupted`).
     */
    @Transactional
    fun finalize(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        attemptId: String,
        ownerToken: String,
        target: AgentAttemptStatus,
        failureCode: String? = null,
        resultEvidenceId: String? = null,
        lastObservedEventId: String? = null,
        now: Instant = Instant.now(),
    ): DurableAgentAttempt = repository.finalize(
        scope,
        namespaceId,
        workflowId,
        stepId,
        attemptId,
        ownerToken,
        target,
        failureCode,
        resultEvidenceId,
        lastObservedEventId,
        now,
    )

    @Transactional(readOnly = true)
    fun find(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        attemptId: String,
    ): DurableAgentAttempt? = repository.find(scope, namespaceId, workflowId, stepId, attemptId)

    /**
     * Locate an attempt by its bridge `attemptId` within a workflow (any step).
     * Used by the explicit cancellation route.
     */
    @Transactional(readOnly = true)
    fun findByAttemptId(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        attemptId: String,
    ): DurableAgentAttempt? = repository.findByAttemptId(scope, namespaceId, workflowId, attemptId)

    /**
     * Every attempt carrying [attemptId] in an organization, each with the scope it
     * is persisted under. The worker result route resolves its attempt this way:
     * a run is stored under the workstream mapped from its namespace, which is
     * not the workstream of the caller's own scope.
     */
    @Transactional(readOnly = true)
    fun findByOrganizationAndAttemptId(
        organizationId: String,
        attemptId: String,
    ): List<ScopedDurableAgentAttempt> = repository.findByOrganizationAndAttemptId(organizationId, attemptId)

    /**
     * Every attempt of a workflow, across all its steps. Used by the workflow
     * real-cost aggregation to resolve the case ids the workflow produced.
     */
    @Transactional(readOnly = true)
    fun findByWorkflow(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
    ): List<DurableAgentAttempt> = repository.findByWorkflow(scope, namespaceId, workflowId)

    /**
     * The authoritative execution attempt of a step. Question answers create a
     * successor attempt, so callers must not remain anchored to the deterministic
     * id of attempt #1.
     */
    @Transactional(readOnly = true)
    fun findLatestForStep(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
    ): DurableAgentAttempt? = repository.findByWorkflow(scope, namespaceId, workflowId)
        .asSequence()
        .filter { it.stepId == stepId }
        .maxByOrNull { it.attemptNumber }

    /**
     * The append-only transition journal of the attempt, oldest entry first.
     * Every landed state change (registration, claim, transition, finalization,
     * cancellation) is recorded with its monotone sequence; fenced/conflicted
     * mutations and idempotent replays leave no trace.
     */
    @Transactional(readOnly = true)
    fun journal(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        attemptId: String,
    ): List<DurableAgentAttemptJournalEntry> = repository.journal(scope, namespaceId, workflowId, stepId, attemptId)

    /**
     * Every non-terminal attempt of the whole graph, across all tenant scopes and
     * namespaces. The startup recovery worker sweeps this list to reconcile or
     * resume attempts orphaned by a crash.
     */
    @Transactional(readOnly = true)
    fun findNonTerminal(limit: Int = DEFAULT_RECOVERY_LIMIT): List<ScopedDurableAgentAttempt> =
        repository.findNonTerminal(limit)

    @Transactional(readOnly = true)
    fun findTerminalWithOccupancy(limit: Int = DEFAULT_RECOVERY_LIMIT): List<ScopedDurableAgentAttempt> =
        repository.findTerminalWithOccupancy(limit)

    @Transactional(readOnly = true)
    fun findTerminalWithOccupancyAfter(afterId: String?, limit: Int): List<ScopedDurableAgentAttempt> =
        repository.findTerminalWithOccupancyAfter(afterId, limit)

    /**
     * Resolve the unique live attempt controlled by one trusted AgentOS case.
     * The graph-wide repository sweep is narrowed immediately to the caller's
     * tenant scope, namespace and case; ambiguity is preserved for the HTTP
     * boundary to reject rather than choosing an arbitrary attempt.
     */
    @Transactional(readOnly = true)
    fun findActiveByCase(
        scope: TenantScope,
        namespaceId: String,
        caseId: String,
    ): List<DurableAgentAttempt> = repository.findNonTerminal(ACTIVE_CASE_LOOKUP_LIMIT)
        .asSequence()
        .filter { it.scope == scope }
        .map { it.attempt }
        .filter { it.namespaceId == namespaceId && it.caseId == caseId && !it.status.terminal }
        .toList()

    /**
     * Explicit business cancellation fenced on [expectedRevision]: the attempt is
     * moved to `interrupted` and its lease owner token rotated. Idempotent when
     * already interrupted; a divergent revision is a conflict; any other terminal
     * status is an invalid transition.
     */
    /**
     * Supersede a `waiting_human` attempt (Phase 4 ask-step-question), fenced on
     * [expectedRevision]: the attempt is moved to the terminal `superseded`
     * status and its lease owner token rotated. Idempotent when already
     * superseded; a divergent revision is a conflict; any other status is an
     * invalid transition. A superseded attempt is immutable — the step resumes
     * exclusively as a brand-new attempt registered through [registerRetry].
     */
    @Transactional
    fun supersede(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        attemptId: String,
        expectedRevision: Int? = null,
        now: Instant = Instant.now(),
    ): DurableAgentAttempt = repository.supersede(
        scope,
        namespaceId,
        workflowId,
        stepId,
        attemptId,
        expectedRevision,
        now,
    )

    @Transactional
    fun requestCancel(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        attemptId: String,
        expectedRevision: Int? = null,
        failureCode: String? = "USER_CANCELLED",
        now: Instant = Instant.now(),
    ): DurableAgentAttempt = repository.cancel(
        scope,
        namespaceId,
        workflowId,
        stepId,
        attemptId,
        expectedRevision,
        failureCode,
        now,
    )

    companion object {
        private const val AGENT_OWNER_KIND = "agent"
        /** Default bound of the startup recovery sweep. */
        const val DEFAULT_RECOVERY_LIMIT = 100
        const val ACTIVE_CASE_LOOKUP_LIMIT = 1_000
    }
}
