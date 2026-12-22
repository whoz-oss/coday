package io.whozoss.factory.agentattempt.service

import io.whozoss.factory.workflow.domain.runOwner
import io.whozoss.factory.adapter.agentos.AgentOsAdapterProperties
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.AgentOsExecutionVerdict
import io.whozoss.factory.adapter.agentos.CaseEventView
import io.whozoss.factory.adapter.agentos.TrustedCaseBinding
import io.whozoss.factory.adapter.agentos.stepCaseTitle
import io.whozoss.factory.adapter.agentos.shortStepName
import io.whozoss.factory.adapter.agentos.entryAgentStepName
import io.whozoss.factory.adapter.agentos.rootCaseTitle
import io.whozoss.factory.adapter.agentos.TurnToken
import io.whozoss.factory.adapter.agentos.AgentOsObservationResult
import io.whozoss.factory.adapter.agentos.VerdictDeriver
import io.whozoss.factory.adapter.agentos.isThreadInterruption
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AttemptClaimConflictException
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.AgentStepResultObservedIdentity
import io.whozoss.factory.agentattempt.domain.ResultAttemptNotRefreshableException
import io.whozoss.factory.agentattempt.persistence.ScopedDurableAgentAttempt
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.environment.persistence.WorkEnvironmentRepository
import io.whozoss.factory.worktree.ParentRunWorkspacePreflight
import io.whozoss.factory.worktree.AgentOsWorkspaceIdentityValidator
import io.whozoss.factory.worktree.WorktreeExecutionOccupancyHandle
import io.whozoss.factory.worktree.WorktreeExecutionOccupancyService
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import java.util.UUID
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicReference
import org.springframework.web.client.RestClientException
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.ResponsibilityKind
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import io.whozoss.factory.workflow.domain.WorkflowStepResponsibility
import io.whozoss.factory.capability.CapabilityExecutionService
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.workflow.service.SessionRunSubmissionService
import io.whozoss.factory.agentattempt.domain.AgentStepResultStatus
import io.whozoss.factory.agentattempt.persistence.DurableAgentAttemptNode
import org.springframework.context.annotation.Lazy
import org.springframework.scheduling.annotation.Scheduled
import mu.KotlinLogging
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component

/** Summary of one startup recovery sweep. */
data class RecoveryReport(
    val scanned: Int,
    val finalized: Int,
    val resumed: Int,
    val redriven: Int,
    val skipped: Int,
    val conflicted: Int,
)

/**
 * Factory boot recovery worker (Lot H, step 8).
 *
 * On `ApplicationReadyEvent` it sweeps every non-terminal durable agent attempt
 * across all tenant scopes and namespaces and closes the crash window of the
 * durable bridge:
 *
 *  1. reconcile the AgentOS case over REST (`reconcile`);
 *  2. if AgentOS already derived a terminal verdict, finalize the attempt under
 *     a fresh, lease-fenced owner token (no second turn is ever started);
 *  3. if the case is non-quiescent and the turn HAD started, resume SSE
 *     observation (replay + `eventId` dedup through the persistent high-water
 *     mark) and finalize on the observed verdict;
 *  4. ONLY when it is provable that `startTurn` was never accepted (the attempt
 *     is still `pending`, i.e. it was never even claimed), and the durable brief
 *     is known, re-drive the turn once — idempotent by `attemptId`, the durable
 *     command payload guarantees the exact same turn.
 *
 * A live lease owned by another worker is never stolen: the attempt is reported
 * as `conflicted`/skipped (`ATTEMPT_LEASE_FENCED` semantics). Recovery never
 * fabricates a success — a `SUCCEEDED` finalization only happens when AgentOS
 * actually reports it.
 *
 * The bean exists by default (and is absent only when `factory.adapter.agentos.enabled=false`),
 * so the default build runs the SSE bridge recovery sweep.
 */
@Component
@ConditionalOnProperty(prefix = "factory.adapter.agentos", name = ["enabled"], havingValue = "true", matchIfMissing = true)
class BridgeRecoveryWorker(
    private val attempts: DurableAgentAttemptService,
    private val adapter: AgentOsExecutionAdapter,
    private val evidenceRepository: WorkflowEvidenceRepository? = null,
    private val sseHub: WorkflowSseHub? = null,
    private val resultService: AgentStepResultService? = null,
    private val observationTimeoutMs: Long? = null,
    private val leaseTtlMs: Long = DEFAULT_LEASE_TTL_MS,
    private val workEnvironmentRepository: WorkEnvironmentRepository? = null,
    private val workspaceIdentityValidator: AgentOsWorkspaceIdentityValidator? = null,
    private val worktreeOccupancyService: WorktreeExecutionOccupancyService? = null,
    @param:Lazy
    private val capabilityExecutionService: CapabilityExecutionService? = null,
    private val sessionRunSubmissionService: SessionRunSubmissionService? = null,
    private val agentOsProxyClient: AgentOsProxyClient? = null,
    private val adapterProperties: AgentOsAdapterProperties = AgentOsAdapterProperties(),
    /**
     * Reads the run owner recorded on the instance. A recovery runs after a restart, when the adapter has forgotten
     * the identity each case was created with: it acts as the run owner, never anonymously. Optional so the narrow
     * unit tests can omit it.
     */
    private val workflowRepository: WorkflowRepository? = null,
) {

    private val effectiveObservationTimeoutMs: Long
        get() = observationTimeoutMs ?: adapterProperties.observationTimeoutMs

    private val logger = KotlinLogging.logger {}
    private var terminalReleaseCursor: String? = null
    private val terminalReleaseLock = Any()

    private enum class Outcome { FINALIZED, WAITING, RESUMED, REDRIVEN, SKIPPED, CONFLICTED }

    /** The pause an observation is currently holding the attempt on: its opening event id and wait kind. */
    private data class PausedWait(val ref: String, val waitKind: String)

    @EventListener(ApplicationReadyEvent::class)
    fun onApplicationReady() {
        runCatching { recover() }
            .onFailure { logger.warn(it) { "Bridge startup recovery failed" } }
    }

    @Scheduled(
        fixedDelayString = "\${factory.recovery.terminal-release-sweep-interval-ms:60000}",
        initialDelayString = "\${factory.recovery.terminal-release-sweep-initial-delay-ms:60000}",
    )
    fun sweepTerminalOccupancies() {
        runCatching { releaseAcceptedTerminalOccupancies(DurableAgentAttemptService.DEFAULT_RECOVERY_LIMIT) }
            .onFailure { logger.warn(it) { "Periodic terminal occupancy release sweep failed" } }
    }

    /** Runs one recovery sweep; exposed for tests and diagnostics. */
    fun recover(limit: Int = DurableAgentAttemptService.DEFAULT_RECOVERY_LIMIT): RecoveryReport {
        releaseAcceptedTerminalOccupancies(limit)
        val scoped = runCatching { attempts.findNonTerminal(limit) }
            .onFailure { logger.warn(it) { "Bridge recovery could not list non-terminal attempts" } }
            .getOrElse { return RecoveryReport(0, 0, 0, 0, 0, 0) }

        var finalized = 0
        var resumed = 0
        var redriven = 0
        var skipped = 0
        var conflicted = 0
        for (candidate in scoped) {
            val outcome = runCatching { recoverAttempt(candidate) }
                .onFailure {
                    logger.warn(it) {
                        "Bridge recovery failed for attempt ${candidate.attempt.attemptId}"
                    }
                }
                .getOrElse { Outcome.SKIPPED }
            when (outcome) {
                Outcome.FINALIZED, Outcome.WAITING -> finalized++
                Outcome.RESUMED -> resumed++
                Outcome.REDRIVEN -> redriven++
                Outcome.SKIPPED -> skipped++
                Outcome.CONFLICTED -> conflicted++
            }
        }
        val report = RecoveryReport(scoped.size, finalized, resumed, redriven, skipped, conflicted)
        if (scoped.isNotEmpty()) logger.info { "Bridge startup recovery: $report" }
        return report
    }

    /**
     * Completes the post-commit release crash window without re-dispatching terminal attempts, and releases the
     * occupancy of a user-stopped attempt as soon as AgentOS proves its case `KILLED` (a Stop whose kill was not
     * proven at the time keeps the worktree occupied until then).
     */
    private fun releaseAcceptedTerminalOccupancies(limit: Int) = synchronized(terminalReleaseLock) {
        val service = worktreeOccupancyService ?: return@synchronized
        val results = resultService
        var remaining = limit
        var cursor = terminalReleaseCursor
        var scanned = 0
        var wrapped = false
        while (remaining > 0 && scanned < TERMINAL_RELEASE_SCAN_BUDGET) {
            val pageSize = minOf(TERMINAL_RELEASE_SCAN_PAGE, TERMINAL_RELEASE_SCAN_BUDGET - scanned)
            var page = attempts.findTerminalWithOccupancyAfter(cursor, pageSize)
            if (page.isEmpty() && cursor != null && !wrapped) {
                cursor = null
                wrapped = true
                page = attempts.findTerminalWithOccupancyAfter(null, pageSize)
            }
            if (page.isEmpty()) break
            for (candidate in page) {
                val attempt = candidate.attempt
                cursor = DurableAgentAttemptNode.compositeId(
                    candidate.scope.organizationId, candidate.scope.workstreamId,
                    attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId,
                )
                terminalReleaseCursor = cursor
                scanned++
                val releasable = runCatching {
                    (results?.acceptedResult(candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId) != null) ||
                        userStopKillProven(candidate)
                }.getOrDefault(false)
                if (!releasable) continue
                val identity = attempt.occupancyResourceIdentity ?: continue
                val kind = attempt.occupancyOwnerKind ?: continue
                val owner = attempt.occupancyOwnerId ?: continue
                val generation = attempt.occupancyGeneration ?: continue
                if (service.releaseOwned(
                    WorktreeExecutionOccupancyHandle(
                        attempt.environmentRef ?: "", identity, candidate.scope, kind, owner, generation,
                    ),
                )) remaining--
                if (remaining <= 0) break
            }
            if (remaining <= 0) break
            if (page.size < pageSize && !wrapped) {
                cursor = null
                terminalReleaseCursor = null
                wrapped = true
            } else if (page.size < pageSize) {
                break
            }
        }
    }

    /**
     * True when the attempt was stopped by a user and AgentOS now reports its case `KILLED`, read as the run owner
     * persisted on the workflow instance. Without a persisted owner nothing can be asked on anyone's behalf, so the
     * occupancy stays retained.
     */
    private fun userStopKillProven(candidate: ScopedDurableAgentAttempt): Boolean {
        val attempt = candidate.attempt
        if (attempt.status != AgentAttemptStatus.INTERRUPTED || attempt.failureCode != CapabilityExecutionService.USER_CANCELLED) {
            return false
        }
        val instance = workflowRepository?.findInstance(candidate.scope, attempt.namespaceId, attempt.workflowId) ?: return false
        val owner = resolveExternalUserId(candidate.scope, instance, attempt.environmentRef) ?: return false
        return adapter.caseStatus(attempt.caseId, owner) == BridgeCancellationService.CASE_KILLED
    }

    private fun recoverAttempt(candidate: ScopedDurableAgentAttempt): Outcome {
        val attempt = candidate.attempt
        // Guard: caseIds created by legacy versions of the service (e.g. Node.js)
        // may not be valid UUIDs (e.g. "case:wf-179"). AgentOS endpoints use
        // @PathVariable caseId: UUID and will reject non-UUID values with a
        // MethodArgumentTypeMismatchException. Skip these attempts gracefully
        // instead of crashing the whole recovery sweep.
        if (!isValidUuid(attempt.caseId)) {
            logger.warn {
                "Skipping recovery of attempt '${attempt.attemptId}': " +
                    "caseId '${attempt.caseId}' is not a valid UUID (legacy record)"
            }
            return Outcome.SKIPPED
        }
        val snapshot = runCatching { adapter.reconcileResult(TurnToken.unbaselined(attempt.caseId, attempt.attemptId, candidate.scope)) }.getOrNull() ?: return Outcome.SKIPPED
        // A durable business result remains authoritative even if runtime reconciliation
        // reports failure or a stale human wait instead of an indeterminate observation.
        val authoritative = resolveAuthoritativeObservation(candidate, snapshot)
        // A timed-out pause is a wait, never a failure.
        val verdict = VerdictDeriver.parkedPause(authoritative.verdict) ?: authoritative.verdict
        return when (verdict) {
            is AgentOsExecutionVerdict.Succeeded,
            is AgentOsExecutionVerdict.Failed,
            is AgentOsExecutionVerdict.Interrupted,
            -> finalizeWithFreshLease(candidate, authoritative)

            is AgentOsExecutionVerdict.WaitingHuman -> reconcileWaitingHuman(candidate, verdict)

            is AgentOsExecutionVerdict.Indeterminate -> when {
                // Never claimed ⇒ `startTurn` could not have been accepted: the
                // only safe case in which a turn may be re-driven.
                attempt.status == AgentAttemptStatus.PENDING -> redrive(candidate)
                attempt.status in STARTED_STATUSES -> observeAndFinalize(candidate)
                else -> Outcome.SKIPPED
            }
        }
    }

    /** Claim a fresh, lease-fenced owner token, or null when a live lease wins. */
    private fun claimFresh(attempt: DurableAgentAttempt, scope: TenantScope): String? {
        val ownerToken = "recovery:${UUID.randomUUID()}"
        return try {
            attempts.claim(
                scope,
                attempt.namespaceId,
                attempt.workflowId,
                attempt.stepId,
                attempt.attemptId,
                ownerToken,
                leaseTtlMs = leaseTtlMs,
            )
            ownerToken
        } catch (_: AttemptClaimConflictException) {
            null
        }
    }

    private fun finalizeWithFreshLease(candidate: ScopedDurableAgentAttempt, observation: AgentOsObservationResult): Outcome {
        val verdict = observation.verdict
        val attempt = candidate.attempt
        val owner = claimFresh(attempt, candidate.scope) ?: return Outcome.CONFLICTED
        val target = when (verdict) {
            is AgentOsExecutionVerdict.Succeeded -> if (needsResearch(verdict) || inProgress(verdict)) AgentAttemptStatus.INDETERMINATE else AgentAttemptStatus.SUCCEEDED
            is AgentOsExecutionVerdict.Interrupted -> AgentAttemptStatus.INTERRUPTED
            else -> AgentAttemptStatus.FAILED
        }
        // A recovered success must walk the state machine: claiming -> starting ->
        // running -> succeeded (never a shortcut straight to success).
        if (target == AgentAttemptStatus.SUCCEEDED) {
            attempts.transition(candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId, owner, AgentAttemptStatus.STARTING)
            attempts.transition(candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId, owner, AgentAttemptStatus.RUNNING)
        }
        if (capabilityExecutionService?.finalizeRecoveredAttempt(candidate.scope, attempt, owner, observation) == true) {
            enqueueContinuationBestEffort(candidate)
            releaseOccupancyIfResultAccepted(candidate)
            return Outcome.FINALIZED
        }
        val evidenceId = persistEvidence(candidate, verdict, observation.runtimeProof)
        attempts.finalize(
            candidate.scope,
            attempt.namespaceId,
            attempt.workflowId,
            attempt.stepId,
            attempt.attemptId,
            owner,
            target,
            failureCode = failureCodeFor(verdict),
            resultEvidenceId = evidenceId,
        )
        enqueueContinuationBestEffort(candidate)
        releaseOccupancyIfResultAccepted(candidate)
        return Outcome.FINALIZED
    }

    private fun reconcileWaitingHuman(
        candidate: ScopedDurableAgentAttempt,
        verdict: AgentOsExecutionVerdict.WaitingHuman,
    ): Outcome {
        val attempt = candidate.attempt
        if (verdict.waitKind != VerdictDeriver.WAIT_KIND_QUESTION) return ensureWaiting(candidate)
        val questionId = (verdict.evidence["questionId"] as? String) ?: verdict.questionRef
        val events = runCatching { adapter.persistedEvents(attempt.caseId, ownerOf(candidate)) }
            .getOrElse { error ->
                logger.warn(error) { waitingDiagnostic(attempt, questionId, "CASE_HISTORY_UNAVAILABLE") }
                return Outcome.SKIPPED
            }
        val question = questionId.let { id ->
            events.lastOrNull { it.type == CaseEventView.QUESTION_EVENT && it.eventId == id }
        }
        val answer = question?.let { persistedQuestion ->
            events.lastOrNull {
                it.type == CaseEventView.ANSWER_EVENT && it.answeredQuestionId == persistedQuestion.eventId
            }
        }
        if (answer == null) {
            logger.warn { waitingDiagnostic(attempt, questionId, if (question == null) "QUESTION_EVENT_NOT_FOUND" else "ANSWER_EVENT_NOT_FOUND") }
            return ensureWaiting(candidate)
        }

        if (attempt.status != AgentAttemptStatus.WAITING_HUMAN) return ensureWaiting(candidate)
        // Recovery may only mutate an orphaned attempt after its previous lease
        // expires. claimFresh deliberately preserves that fencing invariant.
        val owner = claimFresh(attempt, candidate.scope) ?: return Outcome.CONFLICTED
        // Claiming rotates the lease and deliberately resets the aggregate to
        // CLAIMING. Re-enter the normal lifecycle before resuming; skipping
        // STARTING would violate the attempt state machine.
        attempts.transition(
            candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId,
            owner, AgentAttemptStatus.STARTING,
        )
        val running = attempts.transition(
            candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId,
            owner, AgentAttemptStatus.RUNNING, lastObservedEventId = answer.eventId,
        )
        refreshCapabilityAfterHumanWait(candidate.scope, running, question.eventId)
        sseHub?.publish(
            candidate.scope,
            attempt.namespaceId,
            mapOf("workflowId" to attempt.workflowId, "namespaceId" to attempt.namespaceId),
        )
        return Outcome.RESUMED
    }

    private fun refreshCapabilityAfterHumanWait(
        scope: TenantScope,
        attempt: DurableAgentAttempt,
        questionId: String,
    ) {
        val service = resultService ?: return
        val oldToken = attempt.capabilityToken?.takeIf { it.isNotBlank() } ?: return
        val refreshKey = "agentos-query-user:${attempt.attemptId}:$questionId"
        if (service.resolveCapability(scope, oldToken)?.refreshKey == refreshKey) return
        val issued = try {
            service.refresh(
                scope,
                AgentStepResultObservedIdentity(
                    attempt.attemptId, attempt.caseId, attempt.agentName, attempt.namespaceId,
                ),
                AGENTOS_RUNTIME_ID,
                refreshKey,
            )
        } catch (_: ResultAttemptNotRefreshableException) {
            return
        }
        attempts.replaceCapability(scope, attempt, oldToken, issued.token)
    }

    private fun ensureWaiting(candidate: ScopedDurableAgentAttempt): Outcome {
        val attempt = candidate.attempt
        if (attempt.status == AgentAttemptStatus.WAITING_HUMAN) return Outcome.WAITING
        val owner = claimFresh(attempt, candidate.scope) ?: return Outcome.CONFLICTED
        val row = { target: AgentAttemptStatus ->
            attempts.transition(candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId, owner, target)
        }
        row(AgentAttemptStatus.STARTING)
        row(AgentAttemptStatus.RUNNING)
        row(AgentAttemptStatus.WAITING_HUMAN)
        return Outcome.WAITING
    }

    private fun waitingDiagnostic(attempt: DurableAgentAttempt, questionId: String?, reason: String): String =
        "FACTORY_WAITING_HUMAN_RECONCILIATION_FAILED reason=$reason attemptId=${attempt.attemptId} " +
            "caseId=${attempt.caseId} questionId=${questionId ?: "<missing>"}"

    /** The run owner recorded on the attempt's workflow instance, or `null` (legacy run / no repository). */
    private fun ownerOf(candidate: ScopedDurableAgentAttempt): String? =
        workflowRepository
            ?.findInstance(candidate.scope, candidate.attempt.namespaceId, candidate.attempt.workflowId)
            ?.runOwner()

    private fun observeAndFinalize(candidate: ScopedDurableAgentAttempt): Outcome {
        val attempt = candidate.attempt
        val owner = claimFresh(attempt, candidate.scope) ?: return Outcome.CONFLICTED
        attempts.transition(candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId, owner, AgentAttemptStatus.STARTING)
        val turn = TurnToken.unbaselined(attempt.caseId, attempt.attemptId, candidate.scope)
        val resumed = if (attempt.status == AgentAttemptStatus.WAITING_HUMAN) lastResumedPauseOf(turn) else null
        val running = attempts.transition(
            candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId, owner,
            AgentAttemptStatus.RUNNING, lastObservedEventId = resumed?.resumeEvent?.eventId,
        )
        if (resumed != null) {
            refreshCapabilityAfterHumanWait(
                candidate.scope, running, VerdictDeriver.pauseGeneration(resumed.ref, resumed.waitKind, resumed.resumeEvent),
            )
        }
        val activeWait = AtomicReference<PausedWait?>(null)
        val observation = runCatching {
            adapter.observeTurnResult(
                turn = turn,
                timeoutMs = effectiveObservationTimeoutMs,
                // A question keeps the historical recovery behaviour: only a pause is tracked here.
                onIntermediateVerdict = { waiting ->
                    if (waiting.waitKind in VerdictDeriver.PAUSE_WAIT_KINDS && activeWait.get()?.ref != waiting.questionRef) {
                        attempts.transition(
                            candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId,
                            owner, AgentAttemptStatus.WAITING_HUMAN,
                        )
                        activeWait.set(PausedWait(waiting.questionRef, waiting.waitKind))
                    }
                },
                onPauseResumed = { resumeEvent ->
                    val wait = activeWait.get()
                    if (wait != null) {
                        val resumedAttempt = attempts.transition(
                            candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId,
                            owner, AgentAttemptStatus.RUNNING, lastObservedEventId = resumeEvent.eventId,
                        )
                        refreshCapabilityAfterHumanWait(
                            candidate.scope, resumedAttempt,
                            VerdictDeriver.pauseGeneration(wait.ref, wait.waitKind, resumeEvent),
                        )
                        // Reset so that an AMBIGUOUS confirmation pausing again on the same ref is a new wait.
                        activeWait.set(null)
                    }
                },
            )
        }.getOrElse {
            if (isThreadInterruption(it)) {
                Thread.currentThread().interrupt()
                throw it
            }
            AgentOsObservationResult(
                AgentOsExecutionVerdict.Indeterminate(
                    reason = "AGENT_OBSERVATION_ERROR: ${it.message ?: it.toString()}",
                    evidence = mapOf("caseId" to attempt.caseId, "attemptId" to attempt.attemptId),
                ),
            )
        }
        applyResumedVerdict(candidate, owner, resolveAuthoritativeObservation(candidate, observation))
        return Outcome.RESUMED
    }

    /**
     * The latest resumed pause of the attempt's own turn, or null when none, when no baseline scopes the turn, or
     * when AgentOS cannot be read (only a transport failure is tolerated; an interruption propagates).
     */
    private fun lastResumedPauseOf(turn: TurnToken): VerdictDeriver.ResumedPause? {
        val events = try {
            adapter.persistedTurnEvents(turn)
        } catch (error: RestClientException) {
            if (isThreadInterruption(error)) {
                Thread.currentThread().interrupt()
                throw error
            }
            logger.warn { "AgentOS history unavailable while checking the pause of attempt '${turn.attemptId}'" }
            null
        } ?: return null
        return VerdictDeriver.lastResumedPause(events)
    }

    private fun redrive(candidate: ScopedDurableAgentAttempt): Outcome {
        val attempt = candidate.attempt
        val brief = attempt.brief ?: return Outcome.SKIPPED
        // The binding carries the full trusted identity of the attempt —
        // including the Lot B case-family parent — so a re-driven turn lands in
        // the exact same case family it was originally dispatched into.
        val workflows = workflowRepository
        val instance = workflows?.findInstance(candidate.scope, attempt.namespaceId, attempt.workflowId)
        if (workflows == null || instance == null) {
            // Recovery cannot prove that an unknown workflow is autonomous; never create or redrive.
            return Outcome.SKIPPED
        }
        val externalUserId = resolveExternalUserId(candidate.scope, instance, attempt.environmentRef)
        val parentRun = (instance.instance["runId"] as? String)
            ?: ((instance.instance["relations"] as? Map<*, *>)?.get("runId") as? String)
        val adopted = workEnvironmentRepository?.findLatestByWorkflowId(candidate.scope, instance.workflowId)?.envType ==
            io.whozoss.factory.workspace.StandaloneWorkspaceProvisioningService.ENV_TYPE
        if ((!parentRun.isNullOrBlank() || adopted) && externalUserId.isNullOrBlank()) {
            logger.warn { "Recovery refused before claim: authenticated workspace actor missing for ${attempt.attemptId}" }
            return Outcome.SKIPPED
        }
        val owner = claimFresh(attempt, candidate.scope) ?: return Outcome.CONFLICTED
        acquireRecoveryOccupancy(candidate)
        val boundAttempt = attempts.find(candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId)
            ?: error("Recovery attempt disappeared after occupancy binding")
        val projectionStep = (instance.projection["steps"] as? List<*>)?.filterIsInstance<Map<*, *>>()
            ?.firstOrNull { it["id"] == attempt.stepId }
        // Same kind of case as the service chooses: the root case is the entry agent step run without a parent.
        // Without projected steps nothing can be checked: keep the previous rule (no parent means root).
        val projectedSteps = (instance.projection["steps"] as? List<*>)?.filterIsInstance<Map<*, *>>()
            ?.mapNotNull(WorkflowStepDefinition::fromProjection).orEmpty()
        val entryStepName = entryAgentStepName(projectedSteps)
        val isRootCase = attempt.parentCaseId == null && (
            projectedSteps.isEmpty() || projectedSteps.singleOrNull {
                it.responsibility.kind == ResponsibilityKind.AGENT && it.dependsOn.isEmpty()
            }?.id == attempt.stepId
            )
        val stepLabel = (projectionStep?.get("name") as? String)?.takeIf { it.isNotBlank() } ?: attempt.stepId
        val stepResponsibility = WorkflowStepResponsibility.fromJson(projectionStep?.get("responsibility") as? Map<*, *>)
        val binding = TrustedCaseBinding(
            caseId = attempt.caseId,
            attemptId = attempt.attemptId,
            namespaceId = attempt.namespaceId,
            parentCaseId = attempt.parentCaseId,
            title = if (isRootCase) {
                rootCaseTitle(instance.instance, entryStepName)
            } else {
                stepCaseTitle(stepLabel = stepLabel, attemptNumber = attempt.attemptNumber)
            },
            stepTitleBase = if (isRootCase) null else shortStepName(stepLabel),
            capabilityToken = attempt.capabilityToken,
            agentName = attempt.agentName,
            environmentRef = attempt.environmentRef,
            environmentRevision = attempt.expectedEnvironmentRevision,
            externalUserId = instance.runOwner() ?: externalUserId,
            scope = candidate.scope,
            // The model and the delegation opt-in are read from the projection step so a redriven creation keeps the
            // declared settings.
            modelName = stepResponsibility?.model,
            delegation = stepResponsibility?.delegation ?: false,
        )
        ParentRunWorkspacePreflight(workEnvironmentRepository, workspaceIdentityValidator).validate(
            scope = candidate.scope, namespaceId = attempt.namespaceId, instance = instance,
            attempt = boundAttempt, binding = binding.copy(caseId = instance.rootCaseId ?: binding.caseId),
        )
        val handle = adapter.createOrRecoverExecution(binding, attempt.workflowId, attempt.stepId)
        val executionBinding = binding.copy(caseId = handle.caseId)
        ParentRunWorkspacePreflight(workEnvironmentRepository, workspaceIdentityValidator).validate(
            scope = candidate.scope,
            namespaceId = attempt.namespaceId,
            instance = instance,
            attempt = boundAttempt,
            binding = executionBinding,
        )
        attempts.transition(candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId, owner, AgentAttemptStatus.STARTING)
        runCatching {
            adapter.startTurn(executionBinding, attempt.agentName, brief)
        }
        attempts.transition(candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId, owner, AgentAttemptStatus.RUNNING)
        val observation = runCatching {
            adapter.observeTurnResult(TurnToken.unbaselined(attempt.caseId, attempt.attemptId, candidate.scope), effectiveObservationTimeoutMs)
        }.getOrElse {
            AgentOsObservationResult(
                AgentOsExecutionVerdict.Indeterminate(
                    reason = "AGENT_OBSERVATION_ERROR: ${it.message ?: it.toString()}",
                    evidence = mapOf("caseId" to attempt.caseId, "attemptId" to attempt.attemptId),
                ),
            )
        }
        applyResumedVerdict(candidate, owner, resolveAuthoritativeObservation(candidate, observation))
        return Outcome.REDRIVEN
    }

    private fun acquireRecoveryOccupancy(candidate: ScopedDurableAgentAttempt) {
        val original = candidate.attempt
        val attempt = attempts.find(candidate.scope, original.namespaceId, original.workflowId, original.stepId, original.attemptId)
            ?: error("Claimed recovery attempt disappeared before occupancy binding")
        val instance = workflowRepository?.findInstance(candidate.scope, attempt.namespaceId, attempt.workflowId) ?: return
        val parentRun = (instance.instance["runId"] as? String)
            ?: ((instance.instance["relations"] as? Map<*, *>)?.get("runId") as? String)
        val standalone = workEnvironmentRepository?.findLatestByWorkflowId(candidate.scope, instance.workflowId)?.envType ==
            io.whozoss.factory.workspace.StandaloneWorkspaceProvisioningService.ENV_TYPE
        if (parentRun.isNullOrBlank() && !standalone) return
        val service = worktreeOccupancyService
            ?: error("Worktree execution occupancy service is required for parent Run recovery")
        val environment = attempt.environmentRef
            ?: error("Parent Run recovery attempt has no captured environmentRef")
        val revision = attempt.expectedEnvironmentRevision
            ?: error("Parent Run recovery attempt has no captured environment revision")
        service.acquireAndBindForAttemptEnvironment(
            candidate.scope, environment, revision, attempt,
        ) { handle ->
            attempts.bindOccupancy(
                candidate.scope, attempt, handle.resourceIdentity, handle.ownerKind, handle.ownerId, handle.generation,
            )
        }
    }

    /** Applies the verdict observed while already owning a fenced lease. */
    private fun applyResumedVerdict(candidate: ScopedDurableAgentAttempt, owner: String, observation: AgentOsObservationResult) {
        val verdict = VerdictDeriver.parkedPause(observation.verdict) ?: observation.verdict
        val attempt = candidate.attempt
        when (verdict) {
            is AgentOsExecutionVerdict.WaitingHuman -> attempts.transition(
                candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId, owner,
                AgentAttemptStatus.WAITING_HUMAN,
            )
            else -> {
                val target = when (verdict) {
                    is AgentOsExecutionVerdict.Succeeded -> if (needsResearch(verdict) || inProgress(verdict)) AgentAttemptStatus.INDETERMINATE else AgentAttemptStatus.SUCCEEDED
                    is AgentOsExecutionVerdict.Interrupted -> AgentAttemptStatus.INTERRUPTED
                    is AgentOsExecutionVerdict.Failed -> AgentAttemptStatus.FAILED
                    is AgentOsExecutionVerdict.Indeterminate -> AgentAttemptStatus.INDETERMINATE
                    is AgentOsExecutionVerdict.WaitingHuman -> error("handled above")
                }
                if (capabilityExecutionService?.finalizeRecoveredAttempt(candidate.scope, attempt, owner, observation) == true) {
                    enqueueContinuationBestEffort(candidate)
                    releaseOccupancyIfResultAccepted(candidate)
                    return
                }
                val evidenceId = persistEvidence(candidate, verdict, observation.runtimeProof)
                attempts.finalize(
                    candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId, owner,
                    target, failureCode = failureCodeFor(verdict), resultEvidenceId = evidenceId,
                )
                enqueueContinuationBestEffort(candidate)
                releaseOccupancyIfResultAccepted(candidate)
            }
        }
    }

    /** Records an `agent-result` evidence fact (best-effort: recovery still finalizes without it). */
    private fun persistEvidence(candidate: ScopedDurableAgentAttempt, verdict: AgentOsExecutionVerdict, runtimeProof: VerdictDeriver.RuntimeCaseTerminationProof? = null): String? {
        val repository = evidenceRepository ?: return null
        val attempt = candidate.attempt
        val (outcome, facts) = when (verdict) {
            is AgentOsExecutionVerdict.Succeeded ->
                (if (needsResearch(verdict)) "needs_research" else if (inProgress(verdict)) "in_progress" else "pass") to mapOf(
                    "status" to if (needsResearch(verdict)) "NEEDS_RESEARCH" else if (inProgress(verdict)) "IN_PROGRESS" else "PASS",
                    "outputs" to verdict.outputs, "evidence" to verdict.evidence,
                )
            is AgentOsExecutionVerdict.Interrupted ->
                "fail" to mapOf("status" to "INTERRUPTED", "reason" to verdict.reason, "evidence" to verdict.evidence)
            is AgentOsExecutionVerdict.Failed ->
                "fail" to mapOf("status" to "FAILED", "code" to verdict.code, "message" to verdict.message, "evidence" to verdict.evidence)
            is AgentOsExecutionVerdict.Indeterminate ->
                "fail" to mapOf("status" to "INDETERMINATE", "reason" to verdict.reason, "evidence" to verdict.evidence)
            is AgentOsExecutionVerdict.WaitingHuman -> return null
        }
        val evidenceId = UUID.randomUUID().toString()
        return runCatching {
            repository.append(
                candidate.scope,
                attempt.namespaceId,
                attempt.workflowId,
                WorkflowEvidenceItem(
                    evidenceId = evidenceId,
                    namespaceId = attempt.namespaceId,
                    workflowId = attempt.workflowId,
                    stepId = attempt.stepId,
                    kind = AGENT_RESULT_EVIDENCE_KIND,
                    outcome = outcome,
                    source = mapOf("kind" to "agentos-adapter", "attemptId" to attempt.attemptId, "recovered" to true),
                    facts = facts + mapOf("attemptId" to attempt.attemptId, "stepId" to attempt.stepId) + runtimeProof?.let { mapOf("runtimeCaseTerminationProof" to mapOf("caseId" to it.caseId, "attemptId" to it.attemptId, "eventId" to it.eventId, "status" to it.status)) }.orEmpty(),
                    idempotencyKey = null,
                    createdAt = null,
                ),
            )
            evidenceId
        }.getOrNull()
    }

    private fun needsResearch(verdict: AgentOsExecutionVerdict.Succeeded) = verdict.evidence["status"] == "NEEDS_RESEARCH"

    private fun inProgress(verdict: AgentOsExecutionVerdict.Succeeded) = verdict.evidence["status"] == "IN_PROGRESS"

    private fun resolveAuthoritativeObservation(
        candidate: ScopedDurableAgentAttempt,
        raw: AgentOsObservationResult,
    ): AgentOsObservationResult {
        val attempt = candidate.attempt
        val accepted = resultService?.acceptedResult(
            candidate.scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId,
        ) ?: return raw
        val evidence = mapOf("resultId" to accepted.resultId, "source" to "factory-step-result")
        val verdict = when (accepted.status) {
            AgentStepResultStatus.FAIL -> AgentOsExecutionVerdict.Failed(
                code = "FACTORY_STEP_RESULT_FAILED", message = accepted.summary, evidence = evidence,
            )
            AgentStepResultStatus.PASS,
            AgentStepResultStatus.NEEDS_RESEARCH,
            AgentStepResultStatus.IN_PROGRESS,
            -> AgentOsExecutionVerdict.Succeeded(
                outputs = mapOf(
                    "summary" to accepted.summary, "claims" to accepted.claims,
                    "findings" to accepted.findings, "artifacts" to accepted.artifacts,
                ).let { outputs -> accepted.selectedRoutes?.let { outputs + ("selectedRoutes" to it) } ?: outputs }
                    .let { outputs -> accepted.retryAfterSeconds?.let { outputs + ("retryAfterSeconds" to it) } ?: outputs },
                evidence = evidence + when (accepted.status) {
                    AgentStepResultStatus.NEEDS_RESEARCH -> mapOf("status" to "NEEDS_RESEARCH")
                    AgentStepResultStatus.IN_PROGRESS -> mapOf("status" to "IN_PROGRESS")
                    else -> emptyMap()
                },
            )
        }
        return AgentOsObservationResult(verdict, raw.runtimeProof)
    }

    /** Continuation is post-commit and must never prevent durable attempt finalization. */
    private fun enqueueContinuationBestEffort(candidate: ScopedDurableAgentAttempt) {
        val submitter = sessionRunSubmissionService ?: return
        val attempt = candidate.attempt
        runCatching {
            val instance = workflowRepository?.findInstance(candidate.scope, attempt.namespaceId, attempt.workflowId)
            val actor = resolveExternalUserId(candidate.scope, instance, attempt.environmentRef)
            val root = agentOsProxyClient?.let { client ->
                runCatching { client.resolveRepoRoot(attempt.namespaceId, actor) }.getOrNull()
            }?.takeIf { it.isNotBlank() } ?: Path.of(".").toAbsolutePath().normalize().toString()
            submitter.submit(candidate.scope, attempt.namespaceId, attempt.workflowId, root, "attempt-recovered:${attempt.attemptId}", null)
        }.onFailure { error ->
            logger.warn(error) {
                "Best-effort continuation enqueue after recovery of attempt '${attempt.attemptId}' failed; leaving to normal outbox/resume path"
            }
        }
    }

    private fun releaseOccupancyIfResultAccepted(candidate: ScopedDurableAgentAttempt) {
        val service = worktreeOccupancyService ?: return
        runCatching {
            val original = candidate.attempt
            if (resultService?.acceptedResult(candidate.scope, original.namespaceId, original.workflowId, original.stepId, original.attemptId) == null) return
            val attempt = attempts.find(candidate.scope, original.namespaceId, original.workflowId, original.stepId, original.attemptId) ?: return
            service.releaseOwned(
                WorktreeExecutionOccupancyHandle(
                    attempt.environmentRef ?: "", attempt.occupancyResourceIdentity ?: return, candidate.scope,
                    attempt.occupancyOwnerKind ?: return, attempt.occupancyOwnerId ?: return,
                    attempt.occupancyGeneration ?: return,
                ),
            )
        }.onFailure { logger.warn(it) { "Recovered attempt occupancy retained: release failed" } }
    }

    private fun failureCodeFor(verdict: AgentOsExecutionVerdict): String? = when (verdict) {
        is AgentOsExecutionVerdict.Succeeded -> if (needsResearch(verdict)) "AGENT_NEEDS_RESEARCH" else if (inProgress(verdict)) "AGENT_IN_PROGRESS" else null
        is AgentOsExecutionVerdict.WaitingHuman -> null
        is AgentOsExecutionVerdict.Failed -> verdict.code
        is AgentOsExecutionVerdict.Interrupted -> "AGENT_INTERRUPTED"
        is AgentOsExecutionVerdict.Indeterminate -> "AGENT_INDETERMINATE"
    }

    private fun resolveExternalUserId(
        scope: TenantScope,
        instance: WorkflowInstanceRecord?,
        environmentRef: String?,
    ): String? {
        if (instance != null) {
            val controllerRequest = instance.instance["controllerRequest"] as? Map<*, *>
            (controllerRequest?.get("actorId") as? String)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    companion object {
        val STARTED_STATUSES = setOf(
            AgentAttemptStatus.STARTING,
            AgentAttemptStatus.RUNNING,
            AgentAttemptStatus.WAITING_HUMAN,
        )

        const val AGENT_RESULT_EVIDENCE_KIND = "agent-result"
        const val DEFAULT_OBSERVATION_TIMEOUT_MS = AgentOsAdapterProperties.DEFAULT_OBSERVATION_TIMEOUT_MS
        const val DEFAULT_LEASE_TTL_MS = 3_600_000L
        private const val AGENTOS_RUNTIME_ID = "agentos-primary"
        private const val TERMINAL_RELEASE_SCAN_PAGE = 256
        private const val TERMINAL_RELEASE_SCAN_BUDGET = 4_096

        /**
         * Returns true when [value] is a syntactically valid UUID. Used to
         * guard against legacy caseIds (e.g. "case:wf-179") that cannot be
         * sent to AgentOS endpoints which expect `@PathVariable id: UUID`.
         */
        fun isValidUuid(value: String): Boolean = try {
            UUID.fromString(value)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
