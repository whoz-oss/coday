package io.whozoss.factory.capability

import io.whozoss.factory.workflow.domain.runOwner
import io.whozoss.factory.adapter.agentos.AgentOsAdapterProperties
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.AgentOsExecutionVerdict
import io.whozoss.factory.adapter.agentos.ObservationEscalationPolicy
import io.whozoss.factory.adapter.agentos.TrustedCaseBinding
import io.whozoss.factory.casegit.CaseGitOperations
import io.whozoss.factory.adapter.agentos.stepCaseTitle
import io.whozoss.factory.adapter.agentos.rootCaseTitle
import io.whozoss.factory.adapter.agentos.shortStepName
import io.whozoss.factory.adapter.agentos.TurnToken
import io.whozoss.factory.adapter.agentos.AgentOsObservationResult
import io.whozoss.factory.adapter.agentos.VerdictDeriver
import io.whozoss.factory.agentattempt.domain.AgentStepResultStatus
import io.whozoss.factory.agentattempt.domain.AgentStepResultClaim
import io.whozoss.factory.workflow.domain.WorkflowStepContract
import io.whozoss.factory.workflow.domain.WorkflowDecision
import io.whozoss.factory.workflow.domain.WorkflowTicket
import io.whozoss.factory.sdk.spi.WorkspaceCaptureStatus
import io.whozoss.factory.sdk.spi.NewFinding
import io.whozoss.factory.sdk.spi.FindingSeverity
import io.whozoss.factory.worktree.WorktreeExecutionOccupancyHandle
import io.whozoss.factory.adapter.agentos.CaseEventView
import io.whozoss.factory.adapter.agentos.isThreadInterruption
import io.whozoss.factory.workflow.service.codeVerificationFacts
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AgentStepAttemptRecord
import io.whozoss.factory.agentattempt.domain.AgentStepResultCapabilityIdentity
import io.whozoss.factory.agentattempt.domain.AttemptClaimConflictException
import io.whozoss.factory.agentattempt.domain.AttemptContextEnvelope
import io.whozoss.factory.agentattempt.domain.toCheckedJsonObject
import io.whozoss.factory.agentattempt.domain.CanonicalJsonHash
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.IdempotencyKeyCollisionException
import io.whozoss.factory.agentattempt.domain.AgentStepResultObservedIdentity
import io.whozoss.factory.agentattempt.domain.ResultAttemptNotRefreshableException
import io.whozoss.factory.agentattempt.persistence.AgentStepAttemptRepository
import io.whozoss.factory.agentattempt.service.AgentStepResultService
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.environment.persistence.WorkEnvironmentRepository
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.run.service.RunService
import io.whozoss.factory.sdk.spi.BriefContext
import io.whozoss.factory.sdk.spi.BriefContribution
import io.whozoss.factory.sdk.spi.FactoryBriefContributor
import io.whozoss.factory.sdk.spi.FactoryStepResultValidator
import io.whozoss.factory.sdk.spi.RunUpdate
import io.whozoss.factory.sdk.spi.RunView
import io.whozoss.factory.sdk.spi.StepValidationContext
import io.whozoss.factory.sdk.spi.StepValidationVerdict
import io.whozoss.factory.sdk.spi.ToolEventView
import io.whozoss.factory.sdk.spi.WorkspaceDelta
import io.whozoss.factory.workflow.domain.LegacyStepContract
import io.whozoss.factory.workflow.domain.HumanInteractionEventRecord
import io.whozoss.factory.workflow.domain.HumanInteractionRecord
import io.whozoss.factory.workflow.domain.ResponsibilityKind
import io.whozoss.factory.workflow.domain.WorkflowCodeTransitionRecord
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import io.whozoss.factory.workflow.domain.WorkflowStepResponsibility
import io.whozoss.factory.workflow.domain.resolveCheckpoint
import io.whozoss.factory.workflow.persistence.EvidenceAppendResult
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workspace.WorkspaceDeltaCollector
import io.whozoss.factory.worktree.AgentOsWorkspaceIdentityValidator
import io.whozoss.factory.worktree.ParentRunWorkspacePreflight
import io.whozoss.factory.worktree.WorktreeExecutionOccupancyService
import io.whozoss.factory.worktree.domain.WorktreeExecutionOccupancyConflict
import io.whozoss.factory.verification.manifest.VERIFICATION_MANIFEST_INVALID
import io.whozoss.factory.verification.manifest.VERIFICATION_MANIFEST_MISSING
import io.whozoss.factory.verification.manifest.VERIFICATION_NOT_DECLARED
import org.pf4j.PluginManager
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.annotation.Lazy
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import mu.KotlinLogging
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.client.RestClientException

/**
 * A resolved capability plus the ids of the facts it recorded (if any).
 *
 *  - `code`  -> a `workflow_code_transitions` row and a `workflow_evidence` fact;
 *  - `human` -> a `human_interactions` checkpoint and its opening event;
 *  - `agent` -> an `agent_step_attempts` attempt and a `workflow_evidence` fact.
 */
data class CapabilityExecution(
    val outcome: CapabilityOutcome,
    val codeTransitionId: String? = null,
    val evidenceId: String? = null,
    val interactionId: String? = null,
    val attemptId: String? = null,
)

/** Bounded intermediate state emitted synchronously by an AgentOS observation. */
data class AgentObservationUpdate(
    val status: String,
    val questionRef: String? = null,
    val text: String? = null,
    val type: String? = null,
    val options: List<String> = emptyList(),
    val waitKind: String? = null,
    val agentName: String? = null,
    val maxIterationsReached: Int? = null,
    val toolName: String? = null,
)

/**
 * Persistence boundary of capability resolution (W8.2 / W8.3).
 *
 * Delegates routing to [CapabilityResolver] and records the resulting facts:
 * the code verdict as a code transition + an evidence item, the human request as
 * an open `human_interactions` checkpoint, and the agent turn as an
 * `agent_step_attempts` lifecycle plus an evidence item. Code, human and agent
 * rows carry composite foreign keys to the workflow instance, so the caller must
 * have materialized the instance first (the DAG sequencer of W8.3 drives that).
 *
 * ## Transaction boundaries
 * [resolveAndRecord] is deliberately NOT transactional: the external execution it
 * drives (AgentOS HTTP proxy calls, local verification processes) must never run
 * inside a Neo4j transaction, otherwise a slow turn outlives the transaction
 * timeout and every subsequent write fails with
 * "Cannot run more queries in this transaction". Each persistence phase instead
 * runs in its own short `REQUIRES_NEW` transaction (see [newTransaction]):
 *  - Phase 1 claims the step (attempt reservation + capability issuance);
 *  - Phase 2 executes the capability with no active transaction;
 *  - Phase 3 terminalizes the attempt and records the evidence.
 * When no [transactionManager] is supplied (pure unit tests), the phases execute
 * inline and rely on the individual repository operations for durability.
 */
@Service
class CapabilityExecutionService(
    private val resolver: CapabilityResolver,
    private val workflowRepository: WorkflowRepository,
    private val evidenceRepository: WorkflowEvidenceRepository,
    private val interactionRepository: HumanInteractionRepository,
    private val attemptRepository: AgentStepAttemptRepository,
    /**
     * Durable-attempt service (Lot C) — **mandatory primary dependency** since
     * the final cutover. Together with [agentOsExecutionAdapter] it drives `agent`
     * steps through the durable AgentOS bridge: a short claim transaction, the
     * untransacted remote turn and a short finalize transaction.
     */
    private val durableAgentAttemptService: DurableAgentAttemptService,
    /**
     * Explicit Factory -> AgentOS execution boundary (SSE/reconcile) —
     * **mandatory primary dependency** since the final cutover. It is the primary
     * observation mechanism for `agent` steps.
     */
    private val agentOsExecutionAdapter: AgentOsExecutionAdapter,
    /**
     * Optional issuer of the single-use result-submission capability. It is
     * injected in production; pure unit tests that only exercise the DAG
     * persistence boundary may leave it `null` (capability issuance is then
     * skipped and the turn runs without a delegate token).
     */
    private val agentStepResultService: AgentStepResultService? = null,
    /**
     * Optional transaction manager used to isolate each persistence phase in its
     * own short `REQUIRES_NEW` transaction. Injected in production; pure unit
     * tests may omit it and the phases then run inline.
     */
    private val transactionManager: PlatformTransactionManager? = null,
    /** Wall-clock / activity observation budget handed to the adapter turn observer (optional override over [agentOsAdapterProperties]). */
    private val agentObservationTimeoutMs: Long? = null,
    /** Lease TTL of the durable attempt claim (a live lease fences a competing worker). */
    private val agentLeaseTtlMs: Long? = 3_600_000L,
    /**
     * Escalation chain applied to an indeterminate observation (REST snapshot ->
     * bounded SSE reconnect -> kill -> post-kill reconcile). Defaults to the
     * frozen Lot H policy; injectable so tests can pin the kill decision.
     */
    private val observationEscalation: ObservationEscalationPolicy = ObservationEscalationPolicy(),
    /**
     * Driver selection for `agent` steps. The durable SSE bridge is the primary,
     * non-optional path: [agentOsExecutionAdapter] is always required and used
     * whenever this flag is `true` (the default, bound from
     * `factory.adapter.agentos.enabled`). Setting it to `false` explicitly demotes
     * execution to the legacy polling turn driver ([resolveAgentViaPolling]) — a
     * troubleshooting fallback only.
     */
    private val agentOsAdapterProperties: AgentOsAdapterProperties = AgentOsAdapterProperties(),
    /**
     * Optional work-environment read port used to bind a freshly reserved
     * attempt to the environment it runs against (`environmentRef` +
     * `expectedEnvironmentRevision` captured at reservation). Injected in
     * production; pure unit tests may leave it `null` and attempts then carry
     * no environment link (same nullable-dependency pattern as
     * [agentStepResultService]).
     */
    private val workEnvironmentRepository: WorkEnvironmentRepository? = null,
    /** Factory-authoritative PR file scope used by scoped review agents. */
    private val pullRequestReviewScopeResolver: PullRequestReviewScopeResolver? = null,
    /**
     * Factory-owned Git steps (`create-case-branch`, `open-pull-request`) done in code in the run's root case
     * through AgentOS app tool calls. `null` (pure unit tests) refuses those steps.
     */
    private val caseGit: CaseGitOperations? = null,
    @param:Autowired(required = false)
    private val workspaceDeltaCollector: WorkspaceDeltaCollector? = null,
    @param:Autowired(required = false)
    private val pluginManager: PluginManager? = null,
    @param:Lazy
    @param:Autowired(required = false)
    private val runService: RunService? = null,
    @param:Autowired(required = false)
    private val registeredBriefContributors: List<FactoryBriefContributor> = emptyList(),
    @param:Autowired(required = false)
    private val registeredStepResultValidators: List<FactoryStepResultValidator> = emptyList(),
    @param:Autowired(required = false)
    private val agentOsWorkspaceIdentityValidator: AgentOsWorkspaceIdentityValidator? = null,
    @param:Autowired(required = false)
    private val worktreeExecutionOccupancyService: WorktreeExecutionOccupancyService? = null,
    @param:Autowired(required = false)
    private val standaloneWorkspaceProvisioning: io.whozoss.factory.workspace.StandaloneWorkspaceProvisioningService? = null,
) {

    private val logger = KotlinLogging.logger {}

    /** Guards the one-shot WARN logged when no capability issuer is wired. */
    private val issuerAbsenceLogged = AtomicBoolean(false)

    private val shortTransaction: TransactionTemplate? = transactionManager?.let { manager ->
        TransactionTemplate(manager).apply { propagationBehavior = TransactionDefinition.PROPAGATION_REQUIRES_NEW }
    }

    /** Runs [block] in a fresh short transaction, or inline when none is configured. */
    private fun <T : Any> newTransaction(block: () -> T): T {
        val template = shortTransaction ?: return block()
        return template.execute { block() }!!
    }

    /** The durable ids produced by the agent claim phase (Phase 1). */
    private data class AgentClaim(val attemptId: String, val capabilityToken: String?)

    /** Pre-claim preparation. Never dispatches an agent and never touches an existing attempt. */
    fun prepareAgentWorkspace(scope: TenantScope, namespaceId: String, workflowId: String, step: WorkflowStepDefinition) {
        val provisioning = standaloneWorkspaceProvisioning?.takeIf { it.enabled } ?: return
        if (!agentOsAdapterProperties.enabled &&
            projectedSteps(scope, namespaceId, workflowId).any { it.responsibility.kind == ResponsibilityKind.CODE }) {
            throw io.whozoss.factory.workspace.TerminalWorkspaceAdoptionException(
                "AGENT_POLLING_WORKSPACE_UNSUPPORTED: code workflows require the durable AgentOS bridge")
        }
        val instance = workflowRepository.findInstance(scope, namespaceId, workflowId)
        if (parentRunIdOf(instance) != null ||
            !projectedSteps(scope, namespaceId, workflowId).any { it.responsibility.kind == ResponsibilityKind.CODE } ||
            durableAgentAttemptService.findLatestForStep(scope, namespaceId, workflowId, step.id) != null) return
        val entryStep = requireSingleEntryAgentStep(scope, namespaceId, workflowId)
        val entry = entryStep?.id
        val family = resolveCaseFamily(scope, namespaceId, workflowId, step, entry)
        // Same rule as the run title and the binding title (R7); the generic fallbacks only apply without any title.
        val rootTitle = instance?.instance?.let { rootCaseTitle(it, entryStep?.name) }
            ?: instance?.instance?.get("title") as? String ?: workflowId
        provisioning.ensureReady(scope, namespaceId, workflowId, requireNotNull(family.rootCaseId),
            rootTitle, resolveExternalUserId(scope, instance),
            modelName = step.responsibility.model.takeIf { step.id == entry },
            delegation = step.responsibility.delegation && step.id == entry)
    }

    fun resolveAndRecord(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        repoRoot: Path,
        ticket: String? = null,
        onAgentObservation: (AgentObservationUpdate) -> Unit = {},
    ): CapabilityExecution {
        return when (step.responsibility.kind) {
            ResponsibilityKind.AGENT -> resolveAgent(scope, namespaceId, workflowId, step, repoRoot, ticket, onAgentObservation)

            ResponsibilityKind.HUMAN -> resolveHuman(scope, namespaceId, workflowId, step, repoRoot)
            ResponsibilityKind.CODE -> resolveCode(scope, namespaceId, workflowId, step, repoRoot)
        }
    }

    /**
     * True when the latest attempt of [stepId] has an accepted PASS or FAIL result
     * (e.g. submitted after an out-of-band resumption of a NEEDS_RESEARCH step).
     * NEEDS_RESEARCH and IN_PROGRESS are not final: the former is blocked on research, the latter is a poll
     * the sequencer parks in `waiting_external`.
     */
    fun hasAcceptedFinalResult(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
    ): Boolean {
        val latest = durableAgentAttemptService.findLatestForStep(scope, namespaceId, workflowId, stepId) ?: return false
        val accepted = agentStepResultService?.acceptedResult(scope, namespaceId, workflowId, stepId, latest.attemptId) ?: return false
        return accepted.status == AgentStepResultStatus.PASS || accepted.status == AgentStepResultStatus.FAIL
    }

    /** A finalized durable attempt may be replayed without dispatching a second turn. */
    fun hasFinalizedAttempt(scope: TenantScope, namespaceId: String, workflowId: String, stepId: String): Boolean {
        val attempt = durableAgentAttemptService.findLatestForStep(scope, namespaceId, workflowId, stepId) ?: return false
        return attempt.status.terminal
    }

    /** Every durable attempt of the workflow, read once so a caller can check several steps without rereading. */
    fun attemptsOf(scope: TenantScope, namespaceId: String, workflowId: String): List<DurableAgentAttempt> =
        durableAgentAttemptService.findByWorkflow(scope, namespaceId, workflowId)

    /**
     * Id of the attempt a user cancelled (Stop) that the step must now be sealed `cancelled` for, or
     * `null` when there is none.
     *
     * The recognition is bound to the attempt being sealed, never to "some old attempt of the step":
     * the latest attempt of the step must be `interrupted` with failure code [USER_CANCELLED] and,
     * when the step state carries an `execution` (outcome-managed run), that attempt must be pinned
     * to the step's current execution (`contextEnvelope.inputs.stepExecutionId`). A legitimate re-arm
     * (retry, research or answer resumption) registers a new attempt or starts a new execution, so it
     * is never re-sealed by the cancellation of a previous one. The caller additionally restricts the
     * check to a step whose status a live attempt holds (`running` or `waiting_human`).
     *
     * [attempts] are the attempts of the workflow when the caller already loaded them (the sequencer prelude
     * loads them once for all steps); otherwise they are read here. The attempt status and failure code are
     * checked BEFORE the context envelope is read, and an unreadable envelope means "not bound" (logged at
     * WARN), never an exception: a step that is not cancelled must never fail because of an old envelope.
     */
    fun userCancelledAttemptId(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        attempts: List<DurableAgentAttempt>? = null,
    ): String? {
        val latest = (attempts ?: durableAgentAttemptService.findByWorkflow(scope, namespaceId, workflowId))
            .filter { it.stepId == stepId }
            .maxByOrNull { it.attemptNumber }
            ?: return null
        if (latest.status != AgentAttemptStatus.INTERRUPTED || latest.failureCode != USER_CANCELLED) return null
        val currentExecutionId = currentExecution(scope, namespaceId, workflowId, stepId)?.get("executionId")
        val boundToCurrentExecution = currentExecutionId == null ||
            pinnedExecutionId(latest) == currentExecutionId
        return latest.attemptId.takeIf { boundToCurrentExecution }
    }

    /** The execution an attempt is pinned to, or `null` when it has none or its context envelope cannot be read. */
    private fun pinnedExecutionId(attempt: DurableAgentAttempt): Any? {
        val envelope = attempt.contextEnvelope ?: return null
        return try {
            AttemptContextEnvelope.fromJson(envelope).inputs["stepExecutionId"]
        } catch (error: Exception) {
            logger.warn { "Context envelope of attempt '${attempt.attemptId}' is unreadable (${error.javaClass.simpleName}); treated as not bound to the current execution" }
            null
        }
    }

    /**
     * A waiting step may resume a completed turn, a standard queryUser turn returned to
     * RUNNING, or the fresh pending N+1 registered by a legacy question answer.
     * A pending first attempt or an unanswered WAITING_HUMAN attempt is not resumable.
     *
     * A `WAITING_HUMAN` attempt with an accepted result is resumable only when its step is held on an agent
     * **pause** (iteration limit or tool confirmation): the agent was resumed outside Factory and submitted its
     * result. A question wait keeps its historical rule.
     */
    fun canResumeWaitingAgentStep(scope: TenantScope, namespaceId: String, workflowId: String, stepId: String): Boolean {
        val attempt = durableAgentAttemptService.findLatestForStep(scope, namespaceId, workflowId, stepId) ?: return false
        return attempt.status.terminal || attempt.status == AgentAttemptStatus.RUNNING ||
            (attempt.status == AgentAttemptStatus.WAITING_HUMAN && hasAcceptedResultOfPausedStep(scope, namespaceId, workflowId, attempt)) ||
            (attempt.attemptNumber > 1 && attempt.status == AgentAttemptStatus.PENDING)
    }

    /** True when the step of [attempt] is projected as paused and the attempt already has an accepted result. */
    private fun hasAcceptedResultOfPausedStep(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        attempt: DurableAgentAttempt,
    ): Boolean {
        val waitKind = (
            workflowRepository.findStepStates(scope, namespaceId, workflowId)
                .firstOrNull { it.stepId == attempt.stepId }
                ?.payload?.get("waitingQuestion") as? Map<*, *>
            )?.get("waitKind") as? String
        if (waitKind == null || waitKind !in VerdictDeriver.PAUSE_WAIT_KINDS) return false
        return agentStepResultService?.acceptedResult(scope, namespaceId, workflowId, attempt.stepId, attempt.attemptId) != null
    }

    /** Recovery uses the same validators for every workflow, never a raw PASS shortcut. */
    fun finalizeRecoveredAttempt(
        scope: TenantScope, attempt: DurableAgentAttempt, ownerToken: String, observation: AgentOsObservationResult,
    ): Boolean {
        val steps = projectedSteps(scope, attempt.namespaceId, attempt.workflowId)
        val step = steps.find { it.id == attempt.stepId } ?: return false
        newTransaction<Unit> {
            finalizeAgentAttempt(
                scope, attempt.namespaceId, attempt.workflowId, step,
                AgentReservation(attempt.attemptId, attempt.caseId, ownerToken, attempt.capabilityToken, attempt.parentCaseId, turnStarted = true),
                observation.verdict, runtimeProof = observation.runtimeProof,
            )
        }
        return true
    }

    /** Exact structured result of the capability execution; never derive decisions from output prose. */
    fun acceptedStepResult(scope: TenantScope, namespaceId: String, workflowId: String, stepId: String, attemptId: String) =
        agentStepResultService?.acceptedResult(scope, namespaceId, workflowId, stepId, attemptId)

    /**
     * Code capability: external process execution (Phase 2) then a short
     * transaction recording the code transition + evidence (Phase 3).
     */
    private fun resolveCode(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        repoRoot: Path,
    ): CapabilityExecution {
        if (step.responsibility.name in CaseGitOperations.OPERATIONS) {
            return when (val outcome = resolveCaseGit(scope, namespaceId, workflowId, step)) {
                is CapabilityOutcome.CodeExecuted -> newTransaction { recordCode(scope, namespaceId, workflowId, step, outcome) }
                else -> CapabilityExecution(outcome)
            }
        }
        val instance = workflowRepository.findInstance(scope, namespaceId, workflowId)
        val effectiveStep = resolveDynamicCodeVerificationStep(scope, namespaceId, workflowId, step)
        val parentRunId = parentRunIdOf(instance)
        // The CI check only reads `.git` files and calls GitHub: it never writes the worktree, so it must not take
        // the exclusive occupancy (a writer holding it would otherwise fail every poll).
        val readOnlyCiCheck = effectiveStep.responsibility.name == GITHUB_PR_CHECKS
        val occupancyService = if (!readOnlyCiCheck && (parentRunId != null || hasAdoptedStandaloneWorkspace(scope, instance))) {
            worktreeExecutionOccupancyService
                ?: error("Worktree execution occupancy service is required for parent Run code fragments")
        } else null
        val ownerId = "code:${UUID.randomUUID()}"
        val occupancy = try {
            occupancyService?.acquireForWorkflow(scope, parentRunId ?: workflowId, "code", ownerId, repoRoot)
        } catch (_: WorktreeExecutionOccupancyConflict) {
            // Second safeguard: a read-only CI poll never fails because of a writer, it just polls again.
            if (readOnlyCiCheck) {
                return CapabilityExecution(
                    CapabilityOutcome.ExternalPending(
                        stepId = step.id, source = "ci-checks", reason = "CI_WORKTREE_OCCUPIED",
                        summary = "The run worktree is occupied by another writer; the CI check will be retried.",
                    ),
                )
            }
            return CapabilityExecution(
                CapabilityOutcome.CodeRefused(
                    stepId = step.id,
                    verificationName = step.responsibility.name,
                    code = "WORKTREE_OCCUPIED",
                    message = "The parent Run worktree is occupied by another writer.",
                ),
            )
        }

        if (occupancy != null) {
            val evidenceKey = "worktree-occupancy:$ownerId"
            try {
                newTransaction {
                    val result = evidenceRepository.append(scope, namespaceId, workflowId, WorkflowEvidenceItem(
                        evidenceId = UUID.randomUUID().toString(), namespaceId = namespaceId, workflowId = workflowId,
                        stepId = step.id, kind = WORKTREE_OCCUPANCY_EVIDENCE_KIND, outcome = "acquired",
                        source = mapOf("kind" to "factory-code-occupancy"),
                        facts = mapOf(
                            "stepId" to step.id,
                            "executionId" to currentExecution(scope, namespaceId, workflowId, step.id)?.get("executionId"),
                            "environmentId" to occupancy.environmentId,
                            "resourceIdentity" to occupancy.resourceIdentity,
                            "ownerKind" to occupancy.ownerKind,
                            "ownerId" to occupancy.ownerId,
                            "generation" to occupancy.generation,
                        ).filterValues { it != null },
                        idempotencyKey = evidenceKey, createdAt = null,
                    ))
                    check(result !is EvidenceAppendResult.Collision) { "TRUSTED_EVIDENCE_KEY_COLLISION: $evidenceKey" }
                }
            } catch (error: Exception) {
                runCatching { occupancyService!!.release(occupancy) }.onFailure(error::addSuppressed)
                throw error
            }
        }

        val modifiedFiles = acceptedFrontendModifiedFiles(scope, namespaceId, workflowId, step)
        val outcome = resolver.resolve(
            step = effectiveStep,
            repoRoot = repoRoot,
            namespaceId = namespaceId,
            workflowId = workflowId,
            modifiedFiles = modifiedFiles,
            trustedTicket = trustedWorkflowTicket(scope, namespaceId, workflowId),
            tenantScope = scope,
            ciContext = if (readOnlyCiCheck) io.whozoss.factory.ci.PullRequestChecksContext(namespaceId, instance?.rootCaseId, resolveExternalUserId(scope, instance), scope.organizationId, scope.workstreamId) else null,
        )
        val execution = when (outcome) {
            is CapabilityOutcome.CodeExecuted -> newTransaction { recordCode(scope, namespaceId, workflowId, step, outcome) }
            is CapabilityOutcome.BranchPrepared -> newTransaction { recordBranchPreparation(scope, namespaceId, workflowId, step, outcome) }
            is CapabilityOutcome.CiChecksCompleted -> newTransaction { recordCiChecks(scope, namespaceId, workflowId, step, outcome) }
            is CapabilityOutcome.ExternalPending -> newTransaction { recordCiChecks(scope, namespaceId, workflowId, step, outcome) }
            else -> CapabilityExecution(outcome)
        }
        // Release only on outcomes whose contract proves that no process was spawned, or that
        // the synchronous direct process returned. Front-verification refusals are deliberately
        // excluded: EMPTY_SUCCESS is produced after a real command ran. Branch-provider outcomes
        // are also excluded because the provider SPI does not attest descendant quiescence.
        val safelyFinished = when (outcome) {
            is CapabilityOutcome.CodeExecuted -> !outcome.timedOut
            is CapabilityOutcome.CodeRefused -> outcome.code in PRE_SPAWN_CODE_REFUSALS
            // The CI check only reads the worktree and calls GitHub: no process was spawned.
            is CapabilityOutcome.CiChecksCompleted, is CapabilityOutcome.ExternalPending -> true
            else -> false
        }
        if (occupancy != null && safelyFinished) {
            occupancyService!!.release(occupancy)
        }
        // Timeout, resolver/provider exceptions, central frontend refusals and every branch
        // preparation outcome retain the occupation for explicit reconciliation. This is
        // intentionally fail-closed; there is no finally-release.
        return execution
    }

    /**
     * Allows a fragment's `code` step to resolve its target verification name
     * from `fragmentInputs.verifications[step.id]` or `fragmentInputs.verification`
     * when the step's static `responsibility.name` is blank or `"from-inputs"`.
     * The resolved verification name is still strictly validated against the
     * target repository's `factory/verification.json` whitelist by [CapabilityResolver].
     */
    /** The verification name actually dispatched after fragment input overrides. */
    fun effectiveCodeVerificationName(scope: TenantScope, namespaceId: String, workflowId: String, step: WorkflowStepDefinition): String? =
        resolveDynamicCodeVerificationStep(scope, namespaceId, workflowId, step).responsibility.name

    private fun resolveDynamicCodeVerificationStep(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
    ): WorkflowStepDefinition {
        val staticName = step.responsibility.name
        val instance = workflowRepository.findInstance(scope, namespaceId, workflowId) ?: return step
        val fragmentInputs = instance.instance["fragmentInputs"] as? Map<*, *> ?: return step
        val perStepMap = fragmentInputs["verifications"] as? Map<*, *>
        val overrideName = (perStepMap?.get(step.id) as? String)?.takeIf { it.isNotBlank() }
            ?: if (staticName.isNullOrBlank() || staticName == "from-inputs") {
                (fragmentInputs["verification"] as? String)?.takeIf { it.isNotBlank() }
            } else {
                null
            }
        return if (overrideName != null) {
            step.copy(responsibility = step.responsibility.copy(name = overrideName))
        } else {
            step
        }
    }

    /**
     * `create-case-branch` / `open-pull-request`: Git in the run's root case, in code. The branch is the one
     * Factory already selects for Gitay ([expectedFactoryBranch]); the commit message, PR title and body come
     * from the persisted ticket, run title and the summaries of the passing agent steps. The call log is
     * the step's stdout (code-verification evidence), the opened PR's URL included.
     */
    private fun resolveCaseGit(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
    ): CapabilityOutcome {
        val operation = step.responsibility.name ?: ""
        val operations = caseGit
            ?: return CapabilityOutcome.CodeRefused(step.id, operation, CASE_GIT_UNAVAILABLE, "Case Git operations are not wired.")
        val instance = workflowRepository.findInstance(scope, namespaceId, workflowId)
        val rootCaseId = instance?.rootCaseId
            ?: return CapabilityOutcome.CodeRefused(
                step.id, operation, CASE_GIT_UNAVAILABLE,
                "The run has no root case yet: '$operation' must come after the entry agent step.",
            )
        val ticket = trustedWorkflowTicket(scope, namespaceId, workflowId)
        val branch = expectedFactoryBranch(scope, namespaceId, ticket, workflowId)
        val title = (instance.instance["title"] as? String)?.takeIf { it.isNotBlank() } ?: workflowId
        val started = System.currentTimeMillis()
        val run = when (operation) {
            CaseGitOperations.CREATE_CASE_BRANCH -> operations.ensureBranch(namespaceId, rootCaseId, branch)
            else -> operations.openPullRequest(
                namespaceId, rootCaseId, branch,
                commitMessage = listOfNotNull(ticket, title).distinct().joinToString(": ").take(MAX_COMMIT_SUBJECT),
                title = if (ticket != null && !title.contains(ticket)) "[$ticket] $title" else title,
                body = pullRequestBody(scope, namespaceId, workflowId, ticket, (instance.projection["workflowType"] ?: instance.instance["workflowType"]) as? String),
                ticket = ticket,
                summary = pullRequestSummary(scope, namespaceId, workflowId),
            )
        }
        return CapabilityOutcome.CodeExecuted(
            stepId = step.id,
            verificationName = operation,
            command = "agentos-app:GIT ($operation) in case $rootCaseId on $branch",
            timeoutMs = 0,
            exitCode = if (run.passed) 0 else 1,
            timedOut = false,
            durationMs = System.currentTimeMillis() - started,
            stdout = run.log,
            stderr = run.failure.orEmpty(),
            cwd = "agentos-case:$rootCaseId",
        )
    }

    /** What coday-durable is told about the PR: the conclusions of the passing agent steps, in order (root cause first), cut to what its tool takes. */
    private fun pullRequestSummary(scope: TenantScope, namespaceId: String, workflowId: String): String? =
        evidenceRepository.list(scope, namespaceId, workflowId)
            .filter { it.kind == AGENT_RESULT_EVIDENCE_KIND && it.outcome == "pass" }
            .mapNotNull { ((it.facts["outputs"] as? Map<*, *>)?.get("summary") as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .joinToString(" ")
            .takeIf { it.isNotEmpty() }
            ?.take(CaseGitOperations.MAX_PR_SUMMARY)

    /** The draft PR description: what each passing agent step concluded, then where it comes from. */
    private fun pullRequestBody(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        ticket: String?,
        workflowType: String?,
    ): String {
        val names = projectedSteps(scope, namespaceId, workflowId).associate { it.id to it.name }
        val summaries = evidenceRepository.list(scope, namespaceId, workflowId)
            .filter { it.kind == AGENT_RESULT_EVIDENCE_KIND && it.outcome == "pass" }
            .mapNotNull { evidence ->
                val summary = ((evidence.facts["outputs"] as? Map<*, *>)?.get("summary") as? String)?.trim()
                summary?.takeIf { it.isNotEmpty() }?.let { evidence.stepId to it }
            }
            .associate { it }
        return buildString {
            ticket?.let { appendLine("Ticket: $it").appendLine() }
            summaries.forEach { (stepId, summary) ->
                appendLine("### ${names[stepId] ?: stepId}")
                appendLine(summary.take(MAX_SUMMARY_CHARS))
                appendLine()
            }
            append("Opened as a draft by Factory workflow `$workflowId`${workflowType?.let { " ($it)" } ?: ""}. ")
            append("A human reviews and merges it.")
        }
    }

    /**
     * Reads changed-file claims only from accepted, passing durable agent-result evidence.
     * Code-to-code dependencies (tests after build) walk ancestors to the frontend agent.
     */
    private fun acceptedFrontendModifiedFiles(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
    ): List<String> {
        val steps = projectedSteps(scope, namespaceId, workflowId).associateBy { it.id }
        val eligibleIds = LinkedHashSet<String>()
        val queue = ArrayDeque(step.dependsOn)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if (!eligibleIds.add(id)) continue
            steps[id]?.dependsOn?.forEach(queue::addLast)
        }
        return applicableEvidence(scope, namespaceId, workflowId)
            .asReversed()
            .firstNotNullOfOrNull { evidence ->
                if (evidence.stepId !in eligibleIds || evidence.kind != AGENT_RESULT_EVIDENCE_KIND || evidence.outcome != "pass") {
                    return@firstNotNullOfOrNull null
                }
                val outputs = evidence.facts["outputs"] as? Map<*, *> ?: return@firstNotNullOfOrNull null
                when (val claims = outputs["claims"]) {
                    is AgentStepResultClaim -> claims.modifiedFiles
                    is Map<*, *> -> (claims["modifiedFiles"] as? List<*>)?.filterIsInstance<String>()
                    else -> null
                }
            }.orEmpty()
    }

    /** Ticket comes only from Factory-persisted workflow relations/instance, never caller/model input. */
    private fun trustedWorkflowTicket(scope: TenantScope, namespaceId: String, workflowId: String): String? {
        val instance = workflowRepository.findInstance(scope, namespaceId, workflowId) ?: return null
        val relations = instance.instance["relations"] as? Map<*, *>
        return (relations?.get("ticket") as? String)
            ?: (instance.instance["ticket"] as? String)
    }

    /** Human checkpoint: no external execution; the checkpoint is recorded in a short transaction. */
    private fun resolveHuman(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        repoRoot: Path,
    ): CapabilityExecution {
        val outcome = resolver.resolve(step, repoRoot, namespaceId, workflowId)
        return when (outcome) {
            is CapabilityOutcome.HumanCheckpointRequired ->
                newTransaction { recordHuman(scope, namespaceId, workflowId, step, outcome) }
            else -> CapabilityExecution(outcome)
        }
    }

    /** The optional ticket reaches the agent persona through the turn brief. */
    private fun briefFromTicket(ticket: String?): String? =
        ticket?.takeIf { it.isNotBlank() }?.let { "Execute this Factory session step for ticket $it." }

    /** Branch identity is derived exclusively from Factory-persisted trusted data. */
    private fun expectedFactoryBranch(
        scope: TenantScope,
        namespaceId: String,
        ticket: String?,
        workflowId: String,
    ): String = WorkflowTicket.branchName(
        trustedTicket = trustedWorkflowTicket(scope, namespaceId, workflowId),
        fallbackTicket = ticket,
        workflowId = workflowId,
    )

    /**
     * Builds the brief handed to the agent persona. It is assembled by Factory
     * code from the DURABLE outputs of the dependencies (the `agent-result`
     * evidence facts persisted when a step succeeded) — never from the last free
     * message of an upstream agent. An optional ticket prefixes the brief.
     */
    /**
     * Computes the set of ancestor step ids reachable from [startIds] by
     * following `dependsOn` edges in [stepIndex]. The result excludes [startIds]
     * themselves and is used to propagate run-brief handoffs transitively.
     */
    private fun transitiveAncestors(
        startIds: List<String>,
        stepIndex: Map<String, WorkflowStepDefinition>,
    ): Set<String> {
        val visited = LinkedHashSet<String>()
        val queue = ArrayDeque(startIds)
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val step = stepIndex[id] ?: continue
            for (dep in step.dependsOn) {
                if (visited.add(dep)) queue.add(dep)
            }
        }
        return visited
    }

    /** The structured pieces assembled for one attempt's turn brief. */
    private data class BriefAssembly(
        val ticketInstruction: String?,
        val entryStep: Boolean,
        val inputs: Map<String, Any?>,
        val runBrief: Map<String, Any?>?,
        val controllerRequest: String?,
        val a11yReviewScope: PullRequestReviewScope? = null,
        val a11yScopeFailure: String? = null,
        val pluginSections: List<String> = emptyList(),
        val watchedPaths: List<String> = emptyList(),
    )

    private fun assembleBrief(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        ticket: String?,
    ): BriefAssembly {
        val ticketInstruction = briefFromTicket(ticket)
        val entryStep = step.dependsOn.isEmpty()
        val evidence = applicableEvidence(scope, namespaceId, workflowId)
        val inputs = LinkedHashMap<String, Any?>()
        currentExecution(scope, namespaceId, workflowId, step.id)?.get("executionId")?.let { inputs["stepExecutionId"] = it }
        workflowRepository.findInstance(scope, namespaceId, workflowId)?.projection?.get("correctionContext")?.let {
            inputs["correctionContext"] = it
        }
        if (step.dependsOn.isNotEmpty()) {
            for (dependency in step.dependsOn) {
                val item = evidence.lastOrNull {
                    it.stepId == dependency && it.kind == AGENT_RESULT_EVIDENCE_KIND && it.outcome == "pass"
                } ?: continue
                inputs[dependency] = item.facts["outputs"] ?: item.facts
            }
        }
        // Search for a run-brief first in the direct dependency outputs, then
        // transitively in the evidence of every ancestor reachable via dependsOn.
        // This ensures a run-brief produced by an entry step (e.g. A) is still
        // visible to a downstream step (e.g. C) even when the intermediate step
        // (B) succeeded without re-emitting the artifact.
        // Only ancestors reachable from this step's own dependsOn chain are
        // considered: run-briefs from independent parallel branches are never
        // injected.
        // Fetch the instance once: used both for the transitive run-brief search
        // and for the controller-request text.
        val workflowInstance = workflowRepository.findInstance(scope, namespaceId, workflowId)

        val runBrief: Map<String, Any?>? = inputs.values.firstNotNullOfOrNull(::findRunBrief)
            ?: run {
                if (entryStep) return@run null
                // Resolve the workflow definition to compute transitive ancestors.
                val projSteps = (workflowInstance?.projection?.get("steps") as? List<*>)
                    ?.filterIsInstance<Map<*, *>>()
                val definitionSteps: Map<String, WorkflowStepDefinition>? = projSteps
                    ?.mapNotNull(WorkflowStepDefinition::fromProjection)?.associateBy { it.id }
                if (definitionSteps == null) return@run null
                val ancestors = transitiveAncestors(step.dependsOn, definitionSteps)
                // Search ancestor evidence in reverse-insertion order so the most
                // recent entry step's run-brief wins when multiple exist.
                evidence.lastOrNull {
                    it.stepId != null &&
                        it.stepId in ancestors &&
                        it.kind == AGENT_RESULT_EVIDENCE_KIND &&
                        it.outcome == "pass" &&
                        findRunBrief(it.facts["outputs"] ?: it.facts) != null
                }?.let { item -> findRunBrief(item.facts["outputs"] ?: item.facts) }
            }
        val controllerRequest = workflowInstance
            ?.instance
            ?.get("controllerRequest")
            .let { it as? Map<*, *> }
            ?.get("text")
            .let { it as? String }
            ?.takeIf { it.isNotBlank() }
        val fragmentInputs = (workflowInstance?.instance?.get("fragmentInputs") as? Map<*, *>)
            ?.entries
            ?.associate { it.key.toString() to it.value }
            .orEmpty()
        if (fragmentInputs.isNotEmpty()) {
            inputs["fragmentInputs"] = fragmentInputs
        }
        // Declared launch inputs other than `ticket`, validated at launch. Absent for runs launched without any, so
        // the brief (and the frozen envelope) of every other run is unchanged.
        val launchInputs = (workflowInstance?.instance?.get("launchInputs") as? Map<*, *>)
            ?.entries
            ?.associate { it.key.toString() to it.value }
            .orEmpty()
        if (launchInputs.isNotEmpty()) {
            inputs["launchInputs"] = launchInputs
        }

        val (a11yReviewScope, a11yScopeFailure) = if (step.responsibility.name == A11Y_REVIEWER_AGENT) {
            when (val resolved = pullRequestReviewScopeResolver?.resolve(scope, workflowId)) {
                is PullRequestReviewScopeResult.Resolved -> resolved.scope to null
                is PullRequestReviewScopeResult.Unavailable -> null to resolved.reason
                null -> null to "The Factory PR scope resolver is unavailable."
            }
        } else {
            null to null
        }

        val (pluginSections, watchedPaths) = resolveBriefContributions(
            scope = scope,
            namespaceId = namespaceId,
            workflowInstance = workflowInstance,
            step = step,
            fragmentInputs = fragmentInputs,
        )

        return BriefAssembly(
            ticketInstruction,
            entryStep,
            inputs,
            runBrief,
            controllerRequest,
            a11yReviewScope,
            a11yScopeFailure,
            pluginSections,
            watchedPaths,
        )
    }

    private fun resolveBriefContributions(
        scope: TenantScope,
        namespaceId: String,
        workflowInstance: WorkflowInstanceRecord?,
        step: WorkflowStepDefinition,
        fragmentInputs: Map<String, Any?>,
    ): Pair<List<String>, List<String>> {
        val contributors = allBriefContributors()
        if (contributors.isEmpty()) return emptyList<String>() to emptyList()
        val flowType = (workflowInstance?.instance?.get("workflowType") as? String) ?: ""
        val agentName = step.responsibility.name ?: step.responsibility.kind.wire
        val runView = resolveRunView(scope, namespaceId, workflowInstance)
        val context = BriefContext(
            run = runView,
            flowType = flowType,
            stepId = step.id,
            agentName = agentName,
            fragmentInputs = fragmentInputs,
        )
        val sections = mutableListOf<String>()
        val watched = LinkedHashSet<String>()
        for (contributor in contributors) {
            val contributed: BriefContribution = runCatching {
                if (contributor.supports(flowType, step.id, agentName)) {
                    contributor.contribute(context)
                } else {
                    BriefContribution()
                }
            }.getOrDefault(BriefContribution())
            sections.addAll(contributed.sections.filter { it.isNotBlank() })
            watched.addAll(contributed.watchedPaths.map { it.trim() }.filter { it.isNotEmpty() })
        }
        return sections to watched.toList()
    }

    private fun allBriefContributors(): List<FactoryBriefContributor> {
        val fromPlugins = pluginManager?.let {
            runCatching { it.getExtensions(FactoryBriefContributor::class.java) }.getOrDefault(emptyList())
        }.orEmpty()
        return registeredBriefContributors + fromPlugins
    }

    private fun allStepResultValidators(): List<FactoryStepResultValidator> {
        val fromPlugins = pluginManager?.let {
            runCatching { it.getExtensions(FactoryStepResultValidator::class.java) }.getOrDefault(emptyList())
        }.orEmpty()
        return registeredStepResultValidators + fromPlugins
    }

    private fun resolveRunView(
        scope: TenantScope,
        namespaceId: String,
        workflowInstance: WorkflowInstanceRecord?,
    ): RunView {
        val runId = parentRunIdOf(workflowInstance)
        val runRecord = if (runId != null) runService?.getRun(scope, namespaceId, runId) else null
        return runRecord?.toView() ?: RunView(
            runId = runId ?: (workflowInstance?.workflowId ?: ""),
            runType = (workflowInstance?.instance?.get("workflowType") as? String) ?: "",
            ticket = (workflowInstance?.instance?.get("ticket") as? String),
        )
    }

    /**
     * Evaluates registered and PF4J [FactoryStepResultValidator] extensions for
     * the completed agent step (Lot 2, §5.3 & §6.1).
     *
     * If `watchedPaths` were requested or a matching validator exists and the
     * workspace delta capture status is not `COMPLETE`, fails closed with
     * `WORKSPACE_EVIDENCE_UNAVAILABLE` rather than falsely accusing the agent of
     * a phantom artifact.
     */
    private fun evaluateStepResultValidators(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        agentName: String,
        outputs: Map<String, Any?>,
        workspaceDelta: WorkspaceDelta,
        toolEvents: List<ToolEventView>,
        watchedPaths: List<String>,
        attemptId: String,
    ): StepValidationVerdict {
        val validators = allStepResultValidators()
        val workflowInstance = workflowRepository.findInstance(scope, namespaceId, workflowId)
        val flowType = (workflowInstance?.instance?.get("workflowType") as? String) ?: ""
        val matching = validators.filter {
            runCatching { it.supports(flowType, step.id, agentName) }.getOrDefault(false)
        }
        if (matching.isEmpty()) return StepValidationVerdict.Accepted()

        // §6.1 step 3: strict distinction between unavailable workspace evidence
        // and business/artifact rejection.
        if (workspaceDelta.captureStatus != WorkspaceCaptureStatus.COMPLETE) {
            val reason = workspaceDelta.degradedReason ?: "Workspace evidence is ${workspaceDelta.captureStatus}"
            return StepValidationVerdict.Rejected(
                reasonCode = "WORKSPACE_EVIDENCE_UNAVAILABLE",
                findings = listOf(
                    NewFinding(
                        code = "WORKSPACE_EVIDENCE_UNAVAILABLE",
                        severity = FindingSeverity.MAJOR,
                        message = "Workspace delta could not be captured ($reason); cannot validate step '${step.id}'.",
                        stepId = step.id,
                    ),
                ),
            )
        }

        val fragmentInputs = (workflowInstance?.instance?.get("fragmentInputs") as? Map<*, *>)
            ?.entries
            ?.associate { it.key.toString() to it.value }
            .orEmpty()
        var currentRunView = resolveRunView(scope, namespaceId, workflowInstance)
        val parentRunId = parentRunIdOf(workflowInstance)

        for (validator in matching) {
            val context = StepValidationContext(
                run = currentRunView,
                flowType = flowType,
                stepId = step.id,
                agentName = agentName,
                fragmentInputs = fragmentInputs,
                report = outputs,
                workspaceDelta = workspaceDelta,
                toolEvents = toolEvents,
            )
            val verdict = try {
                validator.validate(context)
            } catch (error: Exception) {
                logger.warn(error) { "FactoryStepResultValidator '${validator.javaClass.name}' threw an exception for step '${step.id}'" }
                StepValidationVerdict.Rejected(
                    reasonCode = "STEP_VALIDATOR_EXCEPTION",
                    findings = listOf(
                        NewFinding(
                            code = "STEP_VALIDATOR_EXCEPTION",
                            severity = FindingSeverity.MAJOR,
                            message = error.message ?: error.javaClass.simpleName,
                            stepId = step.id,
                        ),
                    ),
                )
            }
            when (verdict) {
                is StepValidationVerdict.Rejected -> return verdict
                is StepValidationVerdict.Accepted -> {
                    if (parentRunId != null && (verdict.newDomainState != null || verdict.addedFindings.isNotEmpty() || verdict.findingResolutions.isNotEmpty())) {
                        val updatedRun = runService?.applyStepValidationUpdate(
                            scope = scope,
                            namespaceId = namespaceId,
                            runId = parentRunId,
                            sourceFragmentId = workflowId,
                            update = RunUpdate(
                                newDomainState = verdict.newDomainState,
                                expectedDomainRevision = verdict.expectedDomainRevision ?: currentRunView.domainRevision,
                                addedFindings = verdict.addedFindings,
                                findingResolutions = verdict.findingResolutions,
                            ),
                            idempotencyKey = "validator:$attemptId:${validator.javaClass.name}",
                            joinCallerTransaction = true,
                        )
                        if (updatedRun != null) {
                            currentRunView = updatedRun.toView()
                        }
                    }
                }
            }
        }
        return StepValidationVerdict.Accepted()
    }

    private fun renderBrief(step: WorkflowStepDefinition, assembly: BriefAssembly): String {
        if (step.contract != null) return renderExplicitBrief(step, assembly)
        val ticketInstruction = assembly.ticketInstruction
        val entryStep = assembly.entryStep
        val inputs = assembly.inputs
        val runBrief = assembly.runBrief
        val controllerRequest = assembly.controllerRequest
        return buildString {
            controllerRequest?.let {
                appendLine("## User request")
                appendLine(it)
                appendLine()
            }
            appendLine("## Current step")
            appendLine("Id: ${step.id}")
            appendLine("Name: ${step.name}")
            appendLine("Role: ${step.responsibility.name ?: step.responsibility.kind.wire}")
            appendLine("Scope: Work only on this step.")
            ticketInstruction?.let { appendLine("Ticket context: $it") }
            if (inputs.isNotEmpty()) appendLine("Inputs: ${renderValue(inputs)}")
            if (!entryStep && runBrief != null) appendLine("Run brief handoff: ${renderValue(runBrief)}")
            appendLine()
            appendLine("## Execution contract")
            val legacyContract = LegacyStepContract.obligations(step)
            append(legacyContract.renderHandoff())
            if (step.responsibility.name == A11Y_REVIEWER_AGENT) {
                appendLine()
                appendLine("## Accessibility review scope")
                val reviewScope = assembly.a11yReviewScope
                if (reviewScope != null && (reviewScope.createdFiles.isNotEmpty() || reviewScope.modifiedFiles.isNotEmpty())) {
                    appendLine("Factory-authoritative current PR scope (frozen workflow base to current worktree):")
                    appendLine("Created files — review each entire file:")
                    reviewScope.createdFiles.forEach { appendLine("- $it") }
                    appendLine("Modified or renamed files — review only changed ranges and directly affected behavior:")
                    reviewScope.modifiedFiles.forEach { file ->
                        val ranges = reviewScope.changedLines.getValue(file).joinToString { "${it.first}-${it.last}" }
                        appendLine("- $file (changed lines: $ranges)")
                    }
                    appendLine("- Review only the files and modified ranges listed above; do not trust file claims from frontend output.")
                    appendLine("- This is not an app-wide or repository-wide audit. Pre-existing issues outside changed ranges are not blocking findings.")
                    appendLine("- Read limited surrounding context only when strictly necessary; do not audit it.")
                } else if (reviewScope != null) {
                    appendLine("Factory found no created or modified files in the current PR scope.")
                    appendLine("- Submit PASS with 'No UI file in the review scope'; do not broaden the audit.")
                } else {
                    appendLine("Scope unavailable: ${assembly.a11yScopeFailure ?: "No authoritative current-PR scope is available."}")
                    appendLine("- Fail closed: do not run an app-wide or repository-wide audit and do not trust frontend file claims.")
                    appendLine("- Submit FAIL with A11Y_SCOPE_UNAVAILABLE.")
                }
            }
            if (assembly.pluginSections.isNotEmpty()) {
                appendLine()
                assembly.pluginSections.forEach { section ->
                    appendLine(section)
                }
            }
            append(legacyContract.renderDeliverables())
            append(routingInstruction(step))
            append(resultProtocol())
        }
    }

    /** Explicit contracts replace legacy business defaults, never the Factory result protocol. */
    private fun renderExplicitBrief(step: WorkflowStepDefinition, assembly: BriefAssembly): String = buildString {
        val contract = requireNotNull(step.contract)
        assembly.controllerRequest?.let {
            appendLine("## User request")
            appendLine(it)
            appendLine()
        }
        appendLine("## Current step")
        appendLine("Id: ${step.id}")
        appendLine("Name: ${step.name}")
        appendLine("Role: ${step.responsibility.name ?: step.responsibility.kind.wire}")
        appendLine("Scope: Work only on this step.")
        assembly.ticketInstruction?.let { appendLine("Ticket context: $it") }
        if (assembly.inputs.isNotEmpty()) appendLine("Inputs: ${renderValue(assembly.inputs)}")
        assembly.runBrief?.let { appendLine("Run brief handoff: ${renderValue(it)}") }
        appendLine()
        appendLine("## Entry / Preparation")
        contract.entry.forEach { appendLine("- $it") }
        appendLine()
        appendLine("## Mission")
        appendLine(contract.mission)
        appendLine()
        appendLine("## Exit / Deliverables")
        contract.exit.forEach { appendLine("- $it") }
        if (assembly.pluginSections.isNotEmpty()) {
            appendLine()
            appendLine("## Context contributions")
            assembly.pluginSections.forEach { appendLine(it) }
        }
        appendLine()
        appendLine("## Factory execution protocol")
        appendLine("- Entry and exit prose are agent obligations, not machine-verified predicates. Factory still validates the structured result and configured validators.")
        appendLine("- If clarification is required, call queryUser, wait for the answer, then continue the same step. If unavailable, report the blocker; do not guess.")
        append(routingInstruction(step))
        append(resultProtocol())
    }

    private fun routingInstruction(step: WorkflowStepDefinition): String = step.decision?.let { decision ->
        "\n## Route decision\nSubmit selectedRoutes on PASS: ${decision.routes.joinToString { it.name }}. " +
            "Mode: ${decision.mode}; select ${if (decision.mode == "single") "exactly one" else "one or more"} named routes. " +
            "Return route names, never step IDs. Do not include selectedRoutes on FAIL or NEEDS_RESEARCH.\n"
    }.orEmpty()

    private fun resultProtocol(): String = buildString {
        appendLine(resultSubmissionInstruction())
        appendLine("- Submit NEEDS_RESEARCH only when missing research blocks a reliable PASS/FAIL decision; identify the missing business information and useful references in the summary/findings.")
        appendLine("- Submit IN_PROGRESS only when this step's instructions ask you to wait for an external condition that is still pending; Factory will call you again later (optional retryAfterSeconds 30-300).")
        appendLine("- Otherwise use PASS or FAIL according to this step's criteria. Do not invent criteria.")
        appendLine("- Call the tool with its structured arguments. Do not return free-form JSON as the result.")
        appendLine("- If Factory rejects the result schema, correct the tool payload and retry; that rejection is not a step verdict.")
        append("- Once Factory accepts the result, stop working on this step.")
    }

    private fun buildBrief(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        ticket: String?,
    ): String {
        val assembly = assembleBrief(scope, namespaceId, workflowId, step, ticket)
        return if (step.contract == null && step.responsibility.name == GITAY_AGENT) {
            renderGitayBrief(step, assembly, expectedFactoryBranch(scope, namespaceId, ticket, workflowId))
        } else {
            renderBrief(step, assembly)
        }
    }

    private fun renderGitayBrief(
        step: WorkflowStepDefinition,
        assembly: BriefAssembly,
        expectedBranch: String,
    ): String = buildString {
        assembly.controllerRequest?.let {
            appendLine("## User request")
            appendLine(it)
            appendLine()
        }
        appendLine("## Current step")
        appendLine("Id: ${step.id}")
        appendLine("Name: ${step.name}")
        appendLine("Role: Gitay")
        appendLine("Scope: Prepare only the required branch in the existing AgentOS case-family workspace.")
        appendLine()
        appendLine("## Git contract")
        appendLine("Expected branch (authoritative, selected by Factory): $expectedBranch")
        appendLine("- Use only the configured AgentOS GIT integration tools GIT__git_status and GIT__git_create_branch, plus the configured Factory result submission tool.")
        appendLine("- Inspect GIT__git_status first and retain the initial HEAD.")
        appendLine("- An initially detached HEAD is normal for an AgentOS workspace when its commit is readable; create the expected branch from that commit.")
        appendLine("- If already on $expectedBranch at that HEAD, make no mutation and submit structured PASS.")
        appendLine("- Otherwise call GIT__git_create_branch with exactly '$expectedBranch', then call GIT__git_status again.")
        appendLine("- Submit PASS only if final branch is exactly $expectedBranch, final HEAD equals initial HEAD, and final HEAD is attached to that branch.")
        appendLine("- A final detached HEAD, existing/divergent branch, another unexpected state, changed or unreadable HEAD, tool refusal, or unverifiable state requires structured FAIL.")
        appendLine("- Do not infer success from prose. Factory accepts success only through its configured structured result tool.")
        appendLine("- Forbidden: file edits, add, commit, push, fetch, stash, reset, merge, branch deletion, and worktree creation/removal.")
        append(routingInstruction(step))
        appendLine("- Once Factory accepts the structured result, stop.")
    }

    private fun renderSubmissionIdentifiers(brief: String, attemptId: String): String = brief
        .replace("{{FACTORY_ATTEMPT_ID}}", attemptId)
        .replace("{{FACTORY_SUBMISSION_ID}}", "factory:$attemptId:result")

    /**
     * The worker submits its result through the standard `FACTORY_WORKER` HTTP_API
     * integration, identified by the Factory attempt id and an Idempotency-Key.
     */
    private fun resultSubmissionInstruction(): String =
        "- Call FACTORY_WORKER__submitStepResult only when the work is complete. " +
            "Use Factory attemptId '{{FACTORY_ATTEMPT_ID}}' and Idempotency-Key '{{FACTORY_SUBMISSION_ID}}'. " +
            "Provide status, a concise business summary, claims.modifiedFiles, and only the relevant findings/artifacts; " +
            "the tool schema is authoritative for field constraints."

    /**
     * Builds the frozen context envelope (Lot D) of an attempt together with
     * the turn brief it pins. The envelope is the structured, JSON-serializable
     * form of the context ([AttemptContextEnvelope]) and is persisted verbatim
     * on the attempt so a replay never re-derives it from upstream evidence.
     */
    private fun buildContextEnvelope(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        ticket: String?,
        attemptNumber: Int,
        agentName: String,
        expectedAmendmentSeq: Long? = null,
    ): Pair<String, AttemptContextEnvelope> {
        val assembly = assembleBrief(scope, namespaceId, workflowId, step, ticket)
        val brief = if (step.contract == null && step.responsibility.name == GITAY_AGENT) {
            renderGitayBrief(step, assembly, expectedFactoryBranch(scope, namespaceId, ticket, workflowId))
        } else {
            renderBrief(step, assembly)
        }
        val envelope = AttemptContextEnvelope(
            organizationId = scope.organizationId,
            workstreamId = scope.workstreamId,
            namespaceId = namespaceId,
            workflowId = workflowId,
            stepId = step.id,
            attemptNumber = attemptNumber,
            agentName = agentName,
            ticket = ticket,
            briefHash = CanonicalJsonHash.sha256(brief),
            inputs = assembly.inputs,
            runBrief = assembly.runBrief,
            controllerRequest = assembly.controllerRequest,
            expectedAmendmentSeq = expectedAmendmentSeq,
        )
        return brief to envelope
    }

    /** Allocate a fresh, context-pinned attempt once per correction execution, before any dispatch. */
    private fun prepareCorrectionAttempt(scope: TenantScope, namespace: String, workflow: String,
                                         step: WorkflowStepDefinition, ticket: String?) {
        val execution = currentExecution(scope, namespace, workflow, step.id) ?: return
        if (((execution["executionNumber"] as? Number)?.toInt() ?: 1) <= 1) return
        check(agentOsAdapterProperties.enabled) { "OUTCOME_REPLAY_REQUIRES_DURABLE_BRIDGE" }
        val executionId = execution["executionId"] as String
        withReservationLock("${scope.organizationId}|${scope.workstreamId}|$namespace|$workflow|${step.id}") {
            newTransaction<Unit> {
                val predecessor = durableAgentAttemptService.findLatestForStep(scope, namespace, workflow, step.id)
                if (predecessor?.resumptionContext == "outcome-execution:$executionId") return@newTransaction
                // Questions/research may have created successors within the same execution.
                if (predecessor?.contextEnvelope?.let { AttemptContextEnvelope.fromJson(it).inputs["stepExecutionId"] } == executionId) return@newTransaction
                check(predecessor == null || predecessor.status.terminal) { "CORRECTION_PREDECESSOR_ACTIVE" }
                val number = durableAgentAttemptService.nextAttemptNumber(scope, namespace, workflow, step.id)
                val attemptId = retryAttemptId(workflow, step.id, number)
                val instance = requireNotNull(workflowRepository.findInstance(scope, namespace, workflow))
                val (template, envelope) = buildContextEnvelope(scope, namespace, workflow, step, ticket, number,
                    step.responsibility.name ?: "agent", instance.amendmentSeq)
                val brief = renderSubmissionIdentifiers(template, attemptId)
                val family = resolveCaseFamily(scope, namespace, workflow, step, requireSingleEntryAgentStep(scope, namespace, workflow)?.id)
                val environment = workEnvironmentRepository?.findLatestByWorkflowId(scope, parentRunIdOf(instance) ?: workflow)
                val token = issueDurableCapability(scope, namespace, workflow, step, attemptId, family.caseId,
                    step.responsibility.name ?: "agent", brief)
                durableAgentAttemptService.registerRetry(scope, DurableAgentAttempt(
                    attemptId, family.caseId, namespace, workflow, step.id, number, step.responsibility.name ?: "agent",
                    capabilityToken = token, brief = brief,
                    contextEnvelope = envelope.copy(briefHash = CanonicalJsonHash.sha256(brief)).toJson(),
                    resumptionContext = "{\"reason\":\"outcome-correction\",\"executionId\":\"$executionId\"}", expectedAmendmentSeq = instance.amendmentSeq,
                    environmentRef = environment?.environmentId ?: predecessor?.environmentRef,
                    expectedEnvironmentRevision = environment?.revision ?: predecessor?.expectedEnvironmentRevision,
                    rootCaseId = family.rootCaseId, parentCaseId = family.parentCaseId,
                ))
            }
        }
    }

    /**
     * Re-arms an `IN_PROGRESS` agent step for its next poll: registers attempt N+1 on the SAME case family as the
     * predecessor, with a fresh capability and a successor brief carrying an `External poll continuation` section.
     *
     * It only acts when the sequencer actually parked the step on the latest attempt (the step payload `poll` entry
     * names that very attempt), so a crash-replay of a finalized attempt replays its outcome instead of dispatching
     * a poll early. Nothing is dispatched here: the attempt is only registered.
     */
    private fun preparePollAttempt(scope: TenantScope, namespace: String, workflow: String, step: WorkflowStepDefinition) {
        val poll = workflowRepository.findStepStates(scope, namespace, workflow).firstOrNull { it.stepId == step.id }
            ?.payload?.get("poll") as? Map<*, *> ?: return
        val parkedAttemptId = poll["attemptId"] as? String ?: return
        withReservationLock("${scope.organizationId}|${scope.workstreamId}|$namespace|$workflow|${step.id}") {
            newTransaction<Unit> {
                val predecessor = durableAgentAttemptService.findLatestForStep(scope, namespace, workflow, step.id)
                    ?: return@newTransaction
                if (predecessor.attemptId != parkedAttemptId || !predecessor.status.terminal ||
                    predecessor.failureCode != AGENT_IN_PROGRESS_CODE
                ) return@newTransaction
                val number = durableAgentAttemptService.nextAttemptNumber(scope, namespace, workflow, step.id)
                val attemptId = retryAttemptId(workflow, step.id, number)
                val pollNumber = ((poll["pollCount"] as? Number)?.toInt() ?: 1) + 1
                val supplement = buildString {
                    appendLine("## External poll continuation")
                    appendLine("This is poll #$pollNumber of an external condition this step waits for. The previous attempt reported IN_PROGRESS:")
                    appendLine("<<<")
                    appendLine((poll["reason"] as? String).orEmpty().take(POLL_SUMMARY_IN_BRIEF))
                    appendLine(">>>")
                    append("Re-check the external condition. Submit IN_PROGRESS again only if it is still pending; ")
                    append("submit PASS or FAIL once it has settled. Use the identifiers above and never reuse those of a previous attempt.")
                }
                val brief = SuccessorAttempts.brief(predecessor, attemptId, supplement)
                durableAgentAttemptService.registerRetry(scope, DurableAgentAttempt(
                    attemptId = attemptId,
                    caseId = predecessor.caseId,
                    namespaceId = namespace,
                    workflowId = workflow,
                    stepId = step.id,
                    attemptNumber = number,
                    agentName = predecessor.agentName,
                    capabilityToken = SuccessorAttempts.issueCapability(
                        agentStepResultService, attemptRepository, scope, predecessor, attemptId, brief, namespace, workflow, step.id,
                    ),
                    brief = brief,
                    contextEnvelope = SuccessorAttempts.envelope(predecessor, brief, number),
                    resumptionContext = "{\"reason\":\"external-poll\",\"pollNumber\":$pollNumber}",
                    expectedAmendmentSeq = predecessor.expectedAmendmentSeq,
                    environmentRef = predecessor.environmentRef,
                    expectedEnvironmentRevision = predecessor.expectedEnvironmentRevision,
                    rootCaseId = predecessor.rootCaseId,
                    parentCaseId = predecessor.parentCaseId,
                ))
            }
        }
    }

    private fun applicableEvidence(scope: TenantScope, namespace: String, workflow: String): List<WorkflowEvidenceItem> {
        val states = workflowRepository.findStepStates(scope, namespace, workflow).associateBy { it.stepId }
        return evidenceRepository.list(scope, namespace, workflow).filter { item ->
            val execution = states[item.stepId]?.payload?.get("execution") as? Map<*, *>
            execution == null || item.facts["executionId"] == execution["executionId"]
        }
    }

    private fun currentExecution(scope: TenantScope, namespace: String, workflow: String, step: String): Map<*, *>? =
        workflowRepository.findStepStates(scope, namespace, workflow).firstOrNull { it.stepId == step }?.payload?.get("execution") as? Map<*, *>

    /** The frozen brief + serialized envelope of an attempt, reused verbatim on replay. */
    private data class FrozenContext(val brief: String, val envelopeJson: String)

    /** The frozen context of an existing attempt, or `null` for legacy records without one. */
    private fun frozenContextOf(attempt: DurableAgentAttempt?): FrozenContext? {
        val envelopeJson = attempt?.contextEnvelope ?: return null
        val frozenBrief = attempt.brief ?: return null
        return FrozenContext(frozenBrief, envelopeJson)
    }

    /** Finds the first standard run-brief artifact in a structured result value. */
    private fun findRunBrief(value: Any?): Map<String, Any?>? = when (value) {
        is Map<*, *> -> {
            val normalized = value.entries.associate { it.key.toString() to it.value }
            if (normalized["kind"] == RUN_BRIEF_KIND && normalized["encoding"] == "markdown") {
                normalized
            } else {
                normalized.values.firstNotNullOfOrNull(::findRunBrief)
            }
        }
        is Iterable<*> -> value.firstNotNullOfOrNull(::findRunBrief)
        is Array<*> -> value.firstNotNullOfOrNull(::findRunBrief)
        else -> null
    }

    /** Renders a nested fact value as compact JSON so a brief stays readable. */
    private fun renderValue(value: Any?): String = when (value) {
        null -> "null"
        is String -> "\"$value\""
        is Map<*, *> -> value.entries.joinToString(prefix = "{", postfix = "}") { (key, nested) ->
            "\"$key\":${renderValue(nested)}"
        }
        is Iterable<*> -> value.joinToString(prefix = "[", postfix = "]") { renderValue(it) }
        is Boolean, is Number -> value.toString()
        else -> "\"$value\""
    }

    private fun recordBranchPreparation(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        outcome: CapabilityOutcome.BranchPrepared,
    ): CapabilityExecution {
        val evidenceId = UUID.randomUUID().toString()
        evidenceRepository.append(
            scope, namespaceId, workflowId,
            WorkflowEvidenceItem(
                evidenceId = evidenceId,
                namespaceId = namespaceId,
                workflowId = workflowId,
                stepId = step.id,
                kind = "branch-preparation",
                outcome = "pass",
                source = mapOf("kind" to "factory-control-plane"),
                facts = mapOf(
                    "branch" to outcome.branch,
                    "startingHead" to outcome.startingHead,
                    "environmentRoot" to outcome.environmentRoot,
                    "rootIdentity" to outcome.rootIdentity,
                    "baselineHash" to outcome.baselineHash,
                    "baselinePathCount" to outcome.baselinePathCount,
                    "baselinePaths" to outcome.baselinePaths,
                    "inheritedDirty" to outcome.inheritedDirty,
                    "previousBranch" to outcome.previousBranch,
                    "mutationApplied" to outcome.mutationApplied,
                    "failureStage" to "branch_created_or_switched",
                    "provider" to outcome.providerId,
                    "environmentId" to outcome.environmentId,
                    "environmentRevision" to outcome.environmentRevision,
                    "reusedWorktree" to true,
                ),
                idempotencyKey = "branch-preparation:$workflowId:${outcome.branch}:${outcome.startingHead}",
                createdAt = null,
            ),
        )
        return CapabilityExecution(outcome, evidenceId = evidenceId)
    }

    private fun recordCode(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        outcome: CapabilityOutcome.CodeExecuted,
    ): CapabilityExecution {
        val outcomeLabel = if (outcome.verdict) "pass" else "fail"
        val codeTransitionId = UUID.randomUUID().toString()
        workflowRepository.appendCodeTransition(
            scope,
            namespaceId,
            workflowId,
            WorkflowCodeTransitionRecord(
                codeTransitionId = codeTransitionId,
                stepId = step.id,
                outcome = outcomeLabel,
                exitCode = outcome.exitCode,
                payload = mapOf(
                    "verification" to outcome.verificationName,
                    "command" to outcome.command,
                    "verdict" to outcome.verdict,
                    "timedOut" to outcome.timedOut,
                    "durationMs" to outcome.durationMs,
                ),
                createdAt = null,
            ),
        )

        val evidenceId = UUID.randomUUID().toString()
        evidenceRepository.append(
            scope,
            namespaceId,
            workflowId,
            WorkflowEvidenceItem(
                evidenceId = evidenceId,
                namespaceId = namespaceId,
                workflowId = workflowId,
                stepId = step.id,
                kind = "code-verification",
                outcome = outcomeLabel,
                source = mapOf("kind" to "factory-verification", "name" to outcome.verificationName),
                // Reuse the same bounded/redacted representation as the terminal
                // session evidence. This improves new runs while the cockpit still
                // correlates legacy rich session evidence through evidenceId.
                facts = mapOf("stepId" to step.id, "verdict" to outcome.verdict,
                    "executionId" to currentExecution(scope, namespaceId, workflowId, step.id)?.get("executionId")) +
                    codeVerificationFacts(outcome),
                idempotencyKey = null,
                createdAt = null,
            ),
        )
        return CapabilityExecution(outcome, codeTransitionId = codeTransitionId, evidenceId = evidenceId)
    }

    /**
     * Records the verdict of the deterministic CI check as a `ci-checks` evidence bound to the current step
     * execution. A pending poll is recorded too (outcome `pending`) so the cockpit can show the last observation,
     * but only a `failed` verdict of the current execution can ever trigger a correction return.
     */
    private fun recordCiChecks(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        outcome: CapabilityOutcome,
    ): CapabilityExecution {
        val executionId = currentExecution(scope, namespaceId, workflowId, step.id)?.get("executionId")
        val (label, facts) = when (outcome) {
            is CapabilityOutcome.CiChecksCompleted -> (if (outcome.passed) "pass" else "fail") to (mapOf<String, Any?>(
                "verdict" to if (outcome.passed) "passed" else "failed",
                "prNumber" to outcome.prNumber,
                "prUrl" to outcome.prUrl,
                "headSha" to outcome.headSha,
                "branch" to outcome.branch,
                "checks" to outcome.checks.take(MAX_CI_CHECKS),
                "failedChecks" to outcome.failedChecks.take(MAX_CI_CHECKS),
            ) + ciFailureFacts(outcome) + outcome.pullRequestState)
            is CapabilityOutcome.ExternalPending -> "pending" to (
                mapOf<String, Any?>("verdict" to "pending", "reason" to outcome.reason, "summary" to outcome.summary) +
                    outcome.facts + (outcome.category?.let { mapOf("category" to it) } ?: emptyMap())
                )
            else -> error("Not a CI checks outcome: ${outcome.javaClass.simpleName}")
        }
        val evidenceId = UUID.randomUUID().toString()
        evidenceRepository.append(
            scope,
            namespaceId,
            workflowId,
            WorkflowEvidenceItem(
                evidenceId = evidenceId,
                namespaceId = namespaceId,
                workflowId = workflowId,
                stepId = step.id,
                kind = CI_CHECKS_EVIDENCE_KIND,
                outcome = label,
                source = mapOf("kind" to "factory-ci-checks"),
                facts = mapOf("stepId" to step.id, "executionId" to executionId).filterValues { it != null } + facts,
                idempotencyKey = null,
                createdAt = null,
            ),
        )
        return CapabilityExecution(outcome, evidenceId = evidenceId)
    }

    /** `failureReasons` (`merge_conflict`, `ci_failed`) and the `conflict` references of a failed verdict; empty when passed. */
    private fun ciFailureFacts(outcome: CapabilityOutcome.CiChecksCompleted): Map<String, Any?> {
        if (outcome.passed) return emptyMap()
        val reasons = listOfNotNull(
            "merge_conflict".takeIf { outcome.conflict != null },
            "ci_failed".takeIf { outcome.failedChecks.isNotEmpty() },
        )
        return mapOf("failureReasons" to reasons) + (outcome.conflict?.let { mapOf("conflict" to it) } ?: emptyMap())
    }

    private fun recordHuman(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        outcome: CapabilityOutcome.HumanCheckpointRequired,
    ): CapabilityExecution {
        val interactionId = UUID.randomUUID().toString()
        val submission = checkpointSubmission(scope, namespaceId, workflowId, step)
        interactionRepository.insert(
            scope,
            HumanInteractionRecord(
                interactionId = interactionId,
                namespaceId = namespaceId,
                workflowId = workflowId,
                stepId = step.id,
                interactionType = "checkpoint",
                status = "waiting",
                revision = 1,
                payload = linkedMapOf<String, Any?>(
                    "stepId" to step.id,
                    "executionId" to currentExecution(scope, namespaceId, workflowId, step.id)?.get("executionId"),
                    "role" to outcome.role,
                    // The rules are copied here so a running gate keeps the rules it opened with.
                    "actions" to resolveCheckpoint(step.checkpoint).map { it.toJson() },
                ).apply { if (submission.isNotEmpty()) put("submission", submission) },
            ),
        )
        interactionRepository.appendEvent(
            scope,
            namespaceId,
            workflowId,
            HumanInteractionEventRecord(
                eventId = UUID.randomUUID().toString(),
                interactionId = interactionId,
                eventType = "interaction_opened",
                actorId = "factory-capability-resolver",
                payload = mapOf("revision" to 1),
            ),
        )
        return CapabilityExecution(outcome, interactionId = interactionId)
    }

    /**
     * What the reviewer is asked to judge: the accepted summary and markdown artifacts of each direct predecessor,
     * plus the gate's own mission as reviewer instructions. Only what the workflow declares is used (step ids and
     * the mission), so the result does not depend on any agent name or Git host. Bounded to [MAX_SUBMISSION_BYTES].
     */
    private fun checkpointSubmission(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
    ): Map<String, Any?> {
        var budget = MAX_SUBMISSION_BYTES
        fun bounded(text: String): String {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val kept = if (bytes.size <= budget) text else String(bytes, 0, budget, Charsets.UTF_8).trimEnd('\uFFFD')
            budget -= kept.toByteArray(Charsets.UTF_8).size
            return kept
        }
        val evidence = applicableEvidence(scope, namespaceId, workflowId)
        val items = step.dependsOn.mapNotNull { dependency ->
            val facts = evidence.lastOrNull {
                it.stepId == dependency && it.kind == AGENT_RESULT_EVIDENCE_KIND && it.outcome == "pass"
            }?.facts ?: return@mapNotNull null
            val attemptId = (facts["attemptId"] as? String)?.takeIf { it.isNotBlank() }
            val caseId = attemptId?.let {
                durableAgentAttemptService.find(scope, namespaceId, workflowId, dependency, it)?.caseId
            }
            val outputs = facts["outputs"] as? Map<*, *> ?: facts
            val summary = (outputs["summary"] as? String ?: facts["summary"] as? String)?.takeIf { it.isNotBlank() }
            val artifacts = (outputs["artifacts"] as? List<*>).orEmpty().mapNotNull { raw ->
                val artifact = raw as? Map<*, *> ?: return@mapNotNull null
                val content = (artifact["content"] as? String)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                if (artifact["encoding"] != "markdown") return@mapNotNull null
                linkedMapOf<String, Any?>("kind" to artifact["kind"], "content" to bounded(content))
            }
            if (summary == null && artifacts.isEmpty()) return@mapNotNull null
            linkedMapOf<String, Any?>("stepId" to dependency, "summary" to summary?.let(::bounded), "artifacts" to artifacts)
                .apply {
                    // Lets the reviewer open the agent conversation that produced this work.
                    attemptId?.let { put("attemptId", it) }
                    caseId?.let { put("caseId", it) }
                }
        }
        val instructions = step.contract?.mission?.takeIf { it.isNotBlank() }
        return buildMap {
            if (items.isNotEmpty()) put("items", items)
            instructions?.let { put("instructions", it) }
        }
    }

    /**
     * Agent capability dispatcher. The durable SSE bridge (see
     * [resolveAgentViaAdapter]) is the primary, non-optional path: it always runs
     * unless the operator explicitly disabled it (`factory.adapter.agentos.enabled=false`),
     * in which case the legacy polling turn driver ([resolveAgentViaPolling]) is
     * the explicit fallback.
     */
    private fun resolveAgent(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        repoRoot: Path,
        ticket: String?,
        onAgentObservation: (AgentObservationUpdate) -> Unit,
    ): CapabilityExecution {
        return if (agentOsAdapterProperties.enabled) {
            resolveAgentViaAdapter(scope, namespaceId, workflowId, step, ticket, durableAgentAttemptService, agentOsExecutionAdapter, onAgentObservation)
        } else {
            val instance = workflowRepository.findInstance(scope, namespaceId, workflowId)
            if (parentRunIdOf(instance) == null && standaloneWorkspaceProvisioning?.enabled == true &&
                projectedSteps(scope, namespaceId, workflowId).any { it.responsibility.kind == ResponsibilityKind.CODE }) {
                return CapabilityExecution(CapabilityOutcome.AgentFailed(step.id, step.responsibility.name,
                    "AGENT_POLLING_WORKSPACE_UNSUPPORTED", "Standalone agent/code workflows require the durable AgentOS bridge."))
            }
            if (parentRunIdOf(instance) != null) {
                CapabilityExecution(
                    CapabilityOutcome.AgentDeferred(
                        stepId = step.id,
                        persona = step.responsibility.name,
                        code = "AGENT_POLLING_PARENT_RUN_UNSUPPORTED",
                        message = "Legacy polling is disabled for parent Run agent fragments because it cannot provide durable worktree fencing.",
                    ),
                )
            } else {
                resolveAgentViaPolling(scope, namespaceId, workflowId, step, repoRoot, ticket)
            }
        }
    }

    /** The wait an AgentOS observation is currently holding the attempt on. */
    private data class ActiveWait(
        /** Id of the event that opened the wait (question, pending confirmation or iteration-limit finish). */
        val ref: String,
        /** One of the [VerdictDeriver] wait kinds. */
        val waitKind: String,
    )

    /** The durable attempt ids produced by the claim phase of the bridge. */
    private data class AgentReservation(
        val attemptId: String,
        val caseId: String,
        val ownerToken: String,
        val capabilityToken: String?,
        /** Case-family parent (Lot B): `null` for the root entry step, the root case id for child sub-cases. */
        val parentCaseId: String? = null,
        /** Whether a `startTurn` already happened for this attempt (recovered mid-flight). */
        val turnStarted: Boolean,
        /** Set when the attempt is already terminal: the outcome is replayed, not re-driven. */
        val terminalStatus: AgentAttemptStatus? = null,
        /** Set when a live competing lease owns the attempt: the turn must not start. */
        val conflicted: Boolean = false,
        /** Exact physical-worktree claim, persisted in the durable attempt before remote effects. */
        val occupancy: WorktreeExecutionOccupancyHandle? = null,
    )

    /**
     * Durable AgentOS bridge of an `agent` step (Lot C / Etapes 3, 6, 7).
     *
     *  - Phase 1 (short `REQUIRES_NEW` transaction): register/claim (or adopt a
     *    recovered) durable attempt, fenced by an `ownerToken` lease.
     *  - Phase 2 (NO transaction): create-or-recover the AgentOS case, start the
     *    turn at most once (idempotent by `attemptId`) and observe it. A long
     *    turn therefore never holds a Neo4j transaction.
     *  - Phase 3 (short transaction): persist the verdict outputs as `agent-result`
     *    evidence and finalize the attempt.
     */
    private fun resolveAgentViaAdapter(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        ticket: String?,
        attempts: DurableAgentAttemptService,
        adapter: AgentOsExecutionAdapter,
        onAgentObservation: (AgentObservationUpdate) -> Unit,
    ): CapabilityExecution {
        val agentId = step.responsibility.name ?: "agent"
        // Lot B durable case family: the run's root case (worktree) is anchored
        // on its single entry agent step. An ambiguous DAG (zero or several entry
        // agent steps) cannot define a unique worktree and is refused explicitly
        // BEFORE any remote call.
        val entryAgentStepId = requireSingleEntryAgentStep(scope, namespaceId, workflowId)?.id
        // Attempt #1 has a stable id, but a human answer supersedes it and
        // registers N+1. The DAG must follow that authoritative successor;
        // otherwise only the recovery scanner can drive N+1 while this path
        // remains anchored to the terminal predecessor.
        prepareCorrectionAttempt(scope, namespaceId, workflowId, step, ticket)
        preparePollAttempt(scope, namespaceId, workflowId, step)
        val latestAttempt = attempts.findLatestForStep(scope, namespaceId, workflowId, step.id)
        val attemptId = latestAttempt?.attemptId ?: stableAttemptId(workflowId, step.id)
        val ownerToken = UUID.randomUUID().toString()
        // Lot D - replay integrity: an existing attempt replays its FROZEN context
        // verbatim; only a brand-new attempt assembles a fresh envelope from the
        // current durable inputs and persists it at registration.
        val contextTemplate = frozenContextOf(latestAttempt) ?: run {
            // Freeze the authoritative workflow amendment counter only for a
            // brand-new attempt. A legacy replay without frozen context must
            // remain legacy/null rather than being retroactively pinned to the
            // workflow's current sequence.
            val expectedAmendmentSeq = if (latestAttempt == null) {
                workflowRepository.findInstance(scope, namespaceId, workflowId)?.amendmentSeq
            } else {
                latestAttempt.expectedAmendmentSeq
            }
            val (brief, envelope) = buildContextEnvelope(
                scope, namespaceId, workflowId, step, ticket,
                attemptNumber = latestAttempt?.attemptNumber ?: 1,
                agentName = agentId,
                expectedAmendmentSeq = expectedAmendmentSeq,
            )
            FrozenContext(brief, envelope.toJson())
        }
        val context = if (latestAttempt == null || latestAttempt.contextEnvelope == null) {
            val renderedBrief = renderSubmissionIdentifiers(contextTemplate.brief, attemptId)
            val renderedEnvelope = AttemptContextEnvelope.fromJson(contextTemplate.envelopeJson)
                .copy(briefHash = CanonicalJsonHash.sha256(renderedBrief))
                .toJson()
            FrozenContext(renderedBrief, renderedEnvelope)
        } else {
            contextTemplate
        }
        val brief = context.brief

        // Phase 1 - short transactions: reserve the attempt (register + atomic,
        // lease-fenced claim). Each durable-attempt operation owns its own short
        // transaction: the claim is itself a `REQUIRES_NEW` compare-and-set, so it
        // must not be nested in an outer transaction that holds the uncommitted
        // registration.
        val reservation = withReservationLock("$workflowId#${step.id}") {
            reserveAgentAttempt(
                attempts, scope, namespaceId, workflowId, step, attemptId, ownerToken, agentId, brief,
                context.envelopeJson, entryAgentStepId,
                expectedAmendmentSeq = if (latestAttempt == null) {
                    AttemptContextEnvelope.fromJson(context.envelopeJson).expectedAmendmentSeq
                } else {
                    latestAttempt.expectedAmendmentSeq
                },
            )
        }
        reservation.terminalStatus?.let {
            // Replay of an already terminal attempt: if the crash happened between the durable
            // finalization and the release, the accepted result lets us finish the release now.
            releaseAgentWorktreeIfResultAccepted(scope, namespaceId, workflowId, step, attemptId, attempts)
            return terminalAgentExecution(scope, namespaceId, workflowId, step, reservation)
        }
        if (reservation.conflicted) {
            // A live competing lease owns the attempt: never start a duplicate turn.
            return CapabilityExecution(
                CapabilityOutcome.AgentDeferred(
                    stepId = step.id,
                    persona = step.responsibility.name,
                    code = AGENT_ATTEMPT_CONFLICT,
                    message = "Another execution holds a live lease on attempt '$attemptId'.",
                ),
                attemptId = attemptId,
            )
        }
        // D7: reserve the physical worktree BEFORE any AgentOS call. `createOrRecoverExecution`
        // (POST /api/cases) may already provision the workspace, so acquiring only before
        // `startTurn` would be too late. A conflict defers the step with no remote side effect.
        val occupancy = acquireAgentWorktree(scope, namespaceId, workflowId, step, attemptId, attempts)
        occupancy.deferred?.let { return it }
        val occupiedReservation = reservation.copy(occupancy = occupancy.handle)

        // Phase 2 - no transaction: capture workspace before -> create/recover + start (once) + observe -> capture workspace after.
        val workflowInstance = workflowRepository.findInstance(scope, namespaceId, workflowId)
        val fragmentInputs = (workflowInstance?.instance?.get("fragmentInputs") as? Map<*, *>)
            ?.entries
            ?.associate { it.key.toString() to it.value }
            .orEmpty()
        val (_, watchedPaths) = resolveBriefContributions(scope, namespaceId, workflowInstance, step, fragmentInputs)
        val externalUserId = resolveExternalUserId(scope, workflowInstance)
        val workspaceCaseId = reservation.parentCaseId ?: reservation.caseId
        val beforeSnapshot = workspaceDeltaCollector?.captureSnapshot(
            caseId = workspaceCaseId,
            watchedPaths = watchedPaths,
            externalUserId = externalUserId,
        )
        val observation = executeRemoteTurn(
            adapter, attempts, scope, namespaceId, workflowId, step, occupiedReservation, agentId, brief, externalUserId, onAgentObservation,
        )
        val afterSnapshot = workspaceDeltaCollector?.captureSnapshot(
            caseId = workspaceCaseId,
            watchedPaths = watchedPaths,
            externalUserId = externalUserId,
        )
        val workspaceDelta = if (workspaceDeltaCollector != null && beforeSnapshot != null && afterSnapshot != null) {
            workspaceDeltaCollector.computeDelta(beforeSnapshot, afterSnapshot, watchedPaths)
        } else {
            WorkspaceDelta()
        }
        val toolEvents = runCatching {
            adapter.persistedEvents(reservation.caseId)
                .filter { it.type in setOf("ToolRequestEvent", "ToolResponseEvent") }
                .map { ev ->
                    ToolEventView(
                        toolName = ev.raw["toolName"]?.toString() ?: ev.raw["name"]?.toString() ?: "tool",
                        eventType = ev.type,
                        summary = ev.messageText().takeIf { it.isNotBlank() },
                        payload = ev.raw,
                    )
                }
        }.getOrDefault(emptyList())

        // Phase 3 - one short transaction for validator Run updates, evidence and attempt finalization.
        val parentRunId = parentRunIdOf(workflowInstance)
        val finalize = {
            newTransaction {
                finalizeAgentAttempt(
                scope = scope,
                namespaceId = namespaceId,
                workflowId = workflowId,
                step = step,
                reservation = occupiedReservation,
                verdict = observation.verdict,
                runtimeProof = observation.runtimeProof,
                workspaceDelta = workspaceDelta,
                toolEvents = toolEvents,
                    watchedPaths = watchedPaths,
                )
            }
        }
        val execution = if (parentRunId != null && runService != null) {
            runService.withRunWriteLock(scope, namespaceId, parentRunId, finalize)
        } else {
            finalize()
        }
        // Reached only once the finalization transaction has COMMITTED: a rollback or any exception
        // above propagates before this line and therefore never releases the worktree.
        releaseAgentWorktreeIfResultAccepted(scope, namespaceId, workflowId, step, attemptId, attempts)
        return execution
    }

    /**
     * Acquires the physical-worktree occupation of a parent-Run agent attempt.
     * Every attempt is a distinct fenced owner; a successor never adopts its predecessor implicitly.
     * Missing service, missing/stale/non-READY environment or unresolvable identity fail closed
     * before any remote call.
     */
    private data class AgentWorktreeAcquisition(
        val handle: WorktreeExecutionOccupancyHandle? = null,
        val deferred: CapabilityExecution? = null,
    )

    private fun acquireAgentWorktree(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        attemptId: String,
        attempts: DurableAgentAttemptService,
    ): AgentWorktreeAcquisition {
        val instance = workflowRepository.findInstance(scope, namespaceId, workflowId)
        if (parentRunIdOf(instance) == null && !hasAdoptedStandaloneWorkspace(scope, instance)) return AgentWorktreeAcquisition()
        val service = worktreeExecutionOccupancyService
            ?: error("Worktree execution occupancy service is required for parent Run agent fragments")
        val attempt = attempts.find(scope, namespaceId, workflowId, step.id, attemptId)
            ?: error("Durable attempt '$attemptId' vanished before worktree occupation")
        val environmentRef = attempt.environmentRef
            ?: error("Parent Run attempt has no captured environmentRef; refusing before any AgentOS call")
        val environmentRevision = attempt.expectedEnvironmentRevision
            ?: error("Parent Run attempt has no captured environment revision; refusing before any AgentOS call")
        return try {
            val handle = service.acquireAndBindForAttemptEnvironment(
                scope = scope,
                environmentId = environmentRef,
                expectedRevision = environmentRevision,
                attempt = attempt,
            ) { acquired ->
                attempts.bindOccupancy(
                    scope, attempt, acquired.resourceIdentity, acquired.ownerKind, acquired.ownerId, acquired.generation,
                )
            }
            AgentWorktreeAcquisition(handle = handle)
        } catch (_: WorktreeExecutionOccupancyConflict) {
            AgentWorktreeAcquisition(deferred = CapabilityExecution(
                CapabilityOutcome.AgentDeferred(
                    stepId = step.id,
                    persona = step.responsibility.name,
                    code = AGENT_WORKTREE_OCCUPIED,
                    message = "The parent Run worktree is occupied by another writer; no AgentOS call was made.",
                ),
                attemptId = attemptId,
            ))
        }
    }

    /**
     * Contractual end of an agent's work (approved by the user): a structured result accepted by
     * Factory AND durably recorded releases the occupation, even when the observation timed out
     * and without any runtime-termination proof. This is a business completion convention, NOT a
     * proof that descendants stopped. The accepted result is re-read from the durable store, never
     * inferred from the runtime verdict. No accepted result (timeout, error, indeterminate, human
     * wait) keeps the occupation. The release is idempotent and owner-fenced; a failure to release
     * is logged and leaves the occupation retained (fail-closed), never failing the committed step.
     */
    private fun releaseAgentWorktreeIfResultAccepted(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        attemptId: String,
        attempts: DurableAgentAttemptService,
    ) {
        val service = worktreeExecutionOccupancyService ?: return
        val instance = workflowRepository.findInstance(scope, namespaceId, workflowId)
        if (parentRunIdOf(instance) == null && !hasAdoptedStandaloneWorkspace(scope, instance)) return
        val resultService = agentStepResultService ?: return
        try {
            if (resultService.acceptedResult(scope, namespaceId, workflowId, step.id, attemptId) == null) return
            val attempt = attempts.find(scope, namespaceId, workflowId, step.id, attemptId) ?: return
            val resourceIdentity = attempt.occupancyResourceIdentity ?: return
            val ownerKind = attempt.occupancyOwnerKind ?: return
            val ownerId = attempt.occupancyOwnerId ?: return
            val generation = attempt.occupancyGeneration ?: return
            service.releaseOwned(
                WorktreeExecutionOccupancyHandle(
                    environmentId = attempt.environmentRef ?: "",
                    resourceIdentity = resourceIdentity,
                    ownerScope = scope,
                    ownerKind = ownerKind,
                    ownerId = ownerId,
                    generation = generation,
                ),
            )
        } catch (error: Exception) {
            logger.warn(error) { "Worktree occupation of step '${step.id}' (attempt '$attemptId') retained: release failed" }
        }
    }

    /**
     * Serialises the register+claim of one attempt in this process: the embedded
     * engine is single-writer and the composite attempt id has no graph-level
     * uniqueness constraint, so two concurrent `MERGE`s could otherwise create
     * duplicate nodes before the atomic claim fences the loser out. Mirrors the
     * process-local claim lock of
     * [io.whozoss.factory.agentattempt.persistence.Neo4jDurableAgentAttemptRepository].
     */
    private inline fun <T> withReservationLock(key: String, block: () -> T): T {
        val lock = reservationLocks.computeIfAbsent(key) { ReentrantLock() }
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    /**
     * Durable case family (Lot B) of a NEW attempt: the resolved case the turn
     * runs in plus its `rootCaseId` / `parentCaseId` links.
     */
    private data class CaseFamily(
        val caseId: String,
        val rootCaseId: String?,
        val parentCaseId: String?,
    )

    /**
     * Identifies the workflow's single entry agent step (Lot B), or returns `null`
     * when the workflow is a fragment of a parent Run that already holds a
     * reserved `rootCaseId` (Lot 1, §4.1: `requireSingleEntryAgentStep` relaxes
     * when the root case belongs to the parent Run).
     */
    private fun requireSingleEntryAgentStep(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
    ): WorkflowStepDefinition? {
        val instance = workflowRepository.findInstance(scope, namespaceId, workflowId)
        val parentRunId = parentRunIdOf(instance)
        if (parentRunId != null && !instance?.rootCaseId.isNullOrBlank()) {
            return null
        }
        val entries = projectedSteps(scope, namespaceId, workflowId)
            .filter { it.responsibility.kind == ResponsibilityKind.AGENT && it.dependsOn.isEmpty() }
        if (entries.size != 1) {
            throw IllegalStateException(
                "Workflow execution run requires exactly 1 entry agent step, found ${entries.size} " +
                    "(workflow '$workflowId')",
            )
        }
        return entries.single()
    }

    private fun hasAdoptedStandaloneWorkspace(scope: TenantScope, instance: WorkflowInstanceRecord?): Boolean =
        instance != null && workEnvironmentRepository?.findLatestByWorkflowId(scope, instance.workflowId)?.envType ==
            io.whozoss.factory.workspace.StandaloneWorkspaceProvisioningService.ENV_TYPE

    private fun parentRunIdOf(instance: WorkflowInstanceRecord?): String? {
        if (instance == null) return null
        (instance.instance["runId"] as? String)?.takeIf { it.isNotBlank() }?.let { return it }
        val relations = instance.instance["relations"] as? Map<*, *>
        return (relations?.get("runId") as? String)?.takeIf { it.isNotBlank() }
    }

    /**
     * Resolves the authenticated external user identity to relay to AgentOS as `X-External-User-Id`:
     * the run owner recorded at creation, else the boundary-authenticated `controllerRequest.actorId`.
     * Body-supplied execution actors and old environment owners are never used.
     */
    private fun resolveExternalUserId(scope: TenantScope, instance: WorkflowInstanceRecord?): String? =
        instance?.runOwner()

    /**
     * The projected step definitions of a workflow instance, reconstructed from
     * the persisted projection — the same source the run briefs are built from.
     */
    private fun projectedSteps(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
    ): List<WorkflowStepDefinition> {
        val instance = workflowRepository.findInstance(scope, namespaceId, workflowId) ?: return emptyList()
        val rawSteps = (instance.projection["steps"] as? List<*>)?.filterIsInstance<Map<*, *>>()
            ?: return emptyList()
        return rawSteps.mapNotNull(WorkflowStepDefinition::fromProjection)
    }

    /**
     * Resolves the durable case family of a NEW attempt:
     *  - the entry agent step anchors the run's root case, reserved atomically on
     *    the workflow instance before any remote call, and runs IN that root case
     *    (`caseId == rootCaseId`, `parentCaseId == null`);
     *  - a subsequent step runs in its own sub-case whose parent is the root case;
     *  - a legacy run without a reserved root case (and whose step is not the
     *    entry agent step) keeps a null family and is never implicitly converted.
     */
    private fun resolveCaseFamily(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        entryAgentStepId: String?,
    ): CaseFamily {
        val persistedRoot = workflowRepository.findInstance(scope, namespaceId, workflowId)?.rootCaseId
        if (entryAgentStepId != null && step.id == entryAgentStepId && persistedRoot == null) {
            val root = workflowRepository.reserveRootCase(scope, namespaceId, workflowId, stableCaseId(workflowId, step.id))
                ?: stableCaseId(workflowId, step.id)
            return CaseFamily(caseId = root, rootCaseId = root, parentCaseId = null)
        }
        if (entryAgentStepId != null && step.id == entryAgentStepId && persistedRoot != null) {
            return CaseFamily(caseId = persistedRoot, rootCaseId = persistedRoot, parentCaseId = null)
        }
        if (persistedRoot == null) {
            return CaseFamily(caseId = stableCaseId(workflowId, step.id), rootCaseId = null, parentCaseId = null)
        }
        return CaseFamily(
            caseId = stableCaseId(workflowId, step.id),
            rootCaseId = persistedRoot,
            parentCaseId = persistedRoot,
        )
    }

    /**
     * Registers/claims the durable attempt inside a short transaction. A recovered
     * non-terminal attempt is adopted (its `caseId`/`ownerToken` are reused) so the
     * bridge never re-creates the AgentOS case; a live competing lease yields a
     * conflicted reservation and no turn is started.
     */
    private fun reserveAgentAttempt(
        attempts: DurableAgentAttemptService,
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        attemptId: String,
        ownerToken: String,
        agentId: String,
        brief: String,
        contextEnvelope: String,
        entryAgentStepId: String?,
        expectedAmendmentSeq: Long?,
    ): AgentReservation {
        val existing = attempts.find(scope, namespaceId, workflowId, step.id, attemptId)
        if (existing != null && existing.status.terminal) {
            if (existing.status == AgentAttemptStatus.INDETERMINATE && existing.failureCode == "AGENT_NEEDS_RESEARCH" && step.decision == null) {
                val accepted = agentStepResultService?.acceptedResult(scope, namespaceId, workflowId, step.id, attemptId)
                // Only a final PASS/FAIL is replayed here: an accepted IN_PROGRESS is a poll, never an AgentFailed.
                if (accepted != null && (accepted.status == AgentStepResultStatus.PASS || accepted.status == AgentStepResultStatus.FAIL)) {
                    val outcome = if (accepted.status == AgentStepResultStatus.PASS) {
                        CapabilityOutcome.AgentCompleted(
                            step.id,
                            step.responsibility.name,
                            "PASS",
                            mapOf(
                                "summary" to accepted.summary,
                                "claims" to accepted.claims,
                                "findings" to accepted.findings,
                                "artifacts" to accepted.artifacts,
                            ).let { outputs -> accepted.selectedRoutes?.let { outputs + ("selectedRoutes" to it) } ?: outputs },
                        )
                    } else {
                        CapabilityOutcome.AgentFailed(
                            step.id,
                            step.responsibility.name,
                            "FACTORY_STEP_RESULT_FAILED",
                            accepted.summary,
                            mapOf("resultId" to accepted.resultId),
                        )
                    }
                    // Compatibility: this replays an accepted out-of-band resolution, not a new
                    // turn. No before/after workspace snapshots exist, so do not re-run validators
                    // with fabricated/unavailable evidence. Normal turn finalization still validates.
                    val evidenceId = UUID.randomUUID().toString()
                    evidenceRepository.append(
                        scope,
                        namespaceId,
                        workflowId,
                        WorkflowEvidenceItem(
                            evidenceId = evidenceId,
                            namespaceId = namespaceId,
                            workflowId = workflowId,
                            stepId = step.id,
                            kind = AGENT_RESULT_EVIDENCE_KIND,
                            outcome = if (accepted.status == AgentStepResultStatus.PASS) "pass" else "fail",
                            source = mapOf("kind" to "agentos-adapter", "agentId" to agentId, "attemptId" to attemptId),
                            facts = mapOf(
                                "status" to accepted.status.name,
                                "validatorsAccepted" to false,
                                "validationSource" to "accepted-late-result-compatibility",
                                "summary" to accepted.summary,
                                "outputs" to mapOf(
                                    "summary" to accepted.summary,
                                    "claims" to accepted.claims,
                                    "findings" to accepted.findings,
                                    "artifacts" to accepted.artifacts,
                                    "selectedRoutes" to accepted.selectedRoutes,
                                ),
                                "attemptId" to attemptId,
                                "stepId" to step.id,
                            ),
                            idempotencyKey = null,
                            createdAt = null,
                        ),
                    )
                    return AgentReservation(
                        attemptId = attemptId,
                        caseId = existing.caseId,
                        ownerToken = existing.ownerToken ?: ownerToken,
                        capabilityToken = existing.capabilityToken,
                        parentCaseId = existing.parentCaseId,
                        turnStarted = true,
                        terminalStatus = if (accepted.status == AgentStepResultStatus.PASS) {
                            AgentAttemptStatus.SUCCEEDED
                        } else {
                            AgentAttemptStatus.FAILED
                        },
                    )
                }
            }
            return AgentReservation(
                attemptId = attemptId,
                caseId = existing.caseId,
                ownerToken = existing.ownerToken ?: ownerToken,
                capabilityToken = existing.capabilityToken,
                parentCaseId = existing.parentCaseId,
                turnStarted = true,
                terminalStatus = existing.status,
            )
        }
        // Command idempotency: the same `attemptId` replayed with a DIFFERENT
        // command payload is an explicit collision, never a silent reuse. A null
        // stored brief is a legacy record and is tolerated.
        if (existing != null && existing.brief != null && existing.brief != brief) {
            throw IdempotencyKeyCollisionException(
                "Attempt '$attemptId' was registered with a different command payload",
                details = mapOf(
                    "attemptId" to attemptId,
                    "workflowId" to workflowId,
                    "stepId" to step.id,
                ),
            )
        }
        val newAttempt = existing == null
        if (newAttempt) {
            // Lot B durable case family: resolve (and atomically reserve, for the
            // entry step) the run's root case BEFORE the AgentOS case is created.
            val family = resolveCaseFamily(scope, namespaceId, workflowId, step, entryAgentStepId)
            // Bind the attempt to the environment it runs against, captured at
            // reservation time (Req 8). Null when no environment exists yet.
            val instance = workflowRepository.findInstance(scope, namespaceId, workflowId)
            val environmentOwnerId = parentRunIdOf(instance) ?: workflowId
            val environment = workEnvironmentRepository?.findLatestByWorkflowId(scope, environmentOwnerId)
                ?: workEnvironmentRepository?.findLatestByWorkflowId(scope, workflowId)
            if (parentRunIdOf(instance) == null && standaloneWorkspaceProvisioning?.enabled == true &&
                projectedSteps(scope, namespaceId, workflowId).any { it.responsibility.kind == ResponsibilityKind.CODE }) {
                check(environment != null && environment.workflowId == workflowId && environment.namespaceId == namespaceId &&
                    environment.parentCaseId == family.rootCaseId && environment.provisioningFailure == null &&
                    environment.lifecycleState == io.whozoss.factory.environment.domain.WorkEnvironmentState.READY) {
                    "Standalone workspace must be prepared before agent claim"
                }
            }
            val capabilityToken = issueDurableCapability(
                scope, namespaceId, workflowId, step, attemptId, family.caseId, agentId, brief,
            )
            attempts.register(
                scope,
                DurableAgentAttempt(
                    attemptId = attemptId,
                    caseId = family.caseId,
                    namespaceId = namespaceId,
                    workflowId = workflowId,
                    stepId = step.id,
                    attemptNumber = 1,
                    agentName = agentId,
                    capabilityToken = capabilityToken,
                    brief = brief,
                    contextEnvelope = contextEnvelope,
                    expectedAmendmentSeq = expectedAmendmentSeq,
                    environmentRef = environment?.environmentId,
                    expectedEnvironmentRevision = environment?.revision,
                    rootCaseId = family.rootCaseId,
                    parentCaseId = family.parentCaseId,
                ),
            )
        }
        val turnStarted = existing?.status in setOf(
            AgentAttemptStatus.STARTING,
            AgentAttemptStatus.RUNNING,
            AgentAttemptStatus.WAITING_HUMAN,
        )
        val persisted = attempts.find(scope, namespaceId, workflowId, step.id, attemptId)
            ?: error("Durable attempt '$attemptId' was not persisted before AgentOS case creation")
        val resolvedCaseId = persisted.caseId.takeIf { it.isNotBlank() } ?: stableCaseId(workflowId, step.id)
        val claimed = try {
            attempts.claim(
                scope,
                namespaceId,
                workflowId,
                step.id,
                attemptId,
                ownerToken,
                leaseTtlMs = agentLeaseTtlMs,
            )
            true
        } catch (_: AttemptClaimConflictException) {
            false
        }
        return AgentReservation(
            attemptId = attemptId,
            caseId = resolvedCaseId,
            ownerToken = ownerToken,
            capabilityToken = persisted.capabilityToken,
            parentCaseId = persisted.parentCaseId,
            turnStarted = turnStarted,
            conflicted = !claimed,
        )
    }

    /**
     * Phase 2 of the bridge: no Neo4j transaction is active while the remote turn
     * runs. The case is created or recovered (idempotent by `attemptId`), the turn
     * is started at most once, and the verdict is observed over SSE with REST
     * reconciliation. An ambiguous start or observation is reconciled, never
     * silently turned into a success.
     */
    private fun executeRemoteTurn(
        adapter: AgentOsExecutionAdapter,
        attempts: DurableAgentAttemptService,
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        reservation: AgentReservation,
        agentId: String,
        brief: String,
        externalUserId: String?,
        onAgentObservation: (AgentObservationUpdate) -> Unit,
    ): AgentOsObservationResult {
        val persistedAttempt = attempts.find(
            scope, namespaceId, workflowId, step.id, reservation.attemptId,
        ) ?: error("Durable attempt '${reservation.attemptId}' vanished before AgentOS execution")
        val executionId = currentExecution(scope, namespaceId, workflowId, step.id)?.get("executionId")
        if (executionId != null) {
            check(persistedAttempt.contextEnvelope?.let { AttemptContextEnvelope.fromJson(it).inputs["stepExecutionId"] } == executionId) {
                "EXECUTION_GENERATION_FENCED"
            }
        }
        // The run owner recorded at creation: the single identity every AgentOS call of this run acts as.
        // `SessionRunService` has already refused a run without an owner.
        val runOwner = workflowRepository.findInstance(scope, namespaceId, workflowId)
            ?.runOwner()
        // Short-circuit: a sub-case (parent set) never needs the entry-step lookup, which reads the repository and
        // may throw on an ambiguous definition.
        val entryStepOfWorkflow = if (reservation.parentCaseId == null) {
            requireSingleEntryAgentStep(scope, namespaceId, workflowId)
        } else {
            null
        }
        val isRootCase = reservation.parentCaseId == null && step.id == entryStepOfWorkflow?.id
        val binding = TrustedCaseBinding(
            caseId = reservation.caseId,
            namespaceId = namespaceId,
            parentCaseId = reservation.parentCaseId,
            // Every case of the run is created, driven and observed as the run owner recorded at creation (the
            // same identity for the root case and its sub-cases: a child case needs WRITE on its parent), never as
            // whoever triggered this continuation. `SessionRunService` has already refused a run without an owner.
            externalUserId = runOwner ?: externalUserId,
            // The entry-agent/root case retains its workflow title. Child cases
            // use the step label and persisted attempt number; recovery never
            // updates an existing AgentOS case.
            title = if (isRootCase) {
                val instance = workflowRepository.findInstance(scope, namespaceId, workflowId)?.instance
                instance?.let { rootCaseTitle(it, entryStepOfWorkflow?.name) }
            } else {
                stepCaseTitle(stepLabel = step.name, attemptNumber = persistedAttempt.attemptNumber)
            },
            stepTitleBase = if (isRootCase) null else shortStepName(step.name).takeIf { it.isNotBlank() },
            attemptId = reservation.attemptId,
            capabilityToken = reservation.capabilityToken,
            agentName = agentId,
            environmentRef = persistedAttempt.environmentRef,
            environmentRevision = persistedAttempt.expectedEnvironmentRevision,
            scope = scope,
            modelName = step.responsibility.model,
            delegation = step.responsibility.delegation,
        )
        // Validate the captured environment and the already-known case identity before any remote
        // create/recover side effect. The post-create validation below remains necessary because an
        // adapter may return a different recovered case id.
        if (!reservation.turnStarted) {
            ParentRunWorkspacePreflight(workEnvironmentRepository, agentOsWorkspaceIdentityValidator).validate(
                scope = scope,
                namespaceId = namespaceId,
                instance = workflowRepository.findInstance(scope, namespaceId, workflowId),
                attempt = persistedAttempt,
                binding = binding.copy(caseId = workflowRepository.findInstance(scope, namespaceId, workflowId)?.rootCaseId ?: binding.caseId),
            )
        }
        val handle = try {
            adapter.createOrRecoverExecution(binding, workflowId, step.id)
        } catch (error: Exception) {
            // The attempt already exists durably but no usable AgentOS execution
            // was obtained. Terminalize it now so the step-level recovery can
            // converge to FAILED instead of leaving a RUNNING projection forever.
            return AgentOsObservationResult(AgentOsExecutionVerdict.Indeterminate(
                reason = "AGENT_CASE_CREATION_ERROR: ${error.message ?: error.toString()}",
                evidence = mapOf("caseId" to reservation.caseId, "attemptId" to reservation.attemptId),
            ))
        }
        val caseId = handle.caseId
        if (!reservation.turnStarted) {
            // Preflight must complete before STARTING: STARTING means dispatch may have
            // happened and is therefore reserved exclusively for crash-safe replay.
            run {
                ParentRunWorkspacePreflight(workEnvironmentRepository, agentOsWorkspaceIdentityValidator).validate(
                    scope = scope,
                    namespaceId = namespaceId,
                    instance = workflowRepository.findInstance(scope, namespaceId, workflowId),
                    attempt = persistedAttempt,
                    binding = binding.copy(caseId = caseId),
                )
            }
            newTransaction {
                attempts.transition(scope, namespaceId, workflowId, step.id, reservation.attemptId, reservation.ownerToken, AgentAttemptStatus.STARTING)
            }
            try {
                adapter.startTurn(binding.copy(caseId = caseId), agentId, brief)
            } catch (error: Exception) {
                // Ambiguous dispatch: reconcile before deciding; never a false success.
                runCatching { adapter.reconcileResult(TurnToken.unbaselined(caseId, reservation.attemptId, scope)) }
                    .getOrNull()
                    ?.let { return it }
            }
        } else {
            // Claiming rotates the owner and resets the durable aggregate. The prior
            // STARTING/RUNNING/WAITING_HUMAN state proves the turn was already sent,
            // so re-enter the legal lifecycle without dispatching a second message.
            newTransaction {
                attempts.transition(scope, namespaceId, workflowId, step.id, reservation.attemptId, reservation.ownerToken, AgentAttemptStatus.STARTING)
            }
        }
        newTransaction {
            attempts.transition(scope, namespaceId, workflowId, step.id, reservation.attemptId, reservation.ownerToken, AgentAttemptStatus.RUNNING)
        }
        onAgentObservation(AgentObservationUpdate(status = "running"))
        val activeWait = AtomicReference<ActiveWait?>(null)
        val turn = TurnToken.unbaselined(caseId, reservation.attemptId, scope)

        /**
         * Moves the attempt from `WAITING_HUMAN` back to `RUNNING` once the wait [wait] was resumed by [resumeEvent],
         * refreshes the result capability for [generation] and projects `running`. A no-op when the attempt is no
         * longer `WAITING_HUMAN`.
         */
        fun resumeFromWait(resumeEvent: CaseEventView, generation: String) {
            newTransaction {
                val current = attempts.find(scope, namespaceId, workflowId, step.id, reservation.attemptId)
                if (current?.status == AgentAttemptStatus.WAITING_HUMAN) {
                    val running = attempts.transition(
                        scope, namespaceId, workflowId, step.id, reservation.attemptId,
                        reservation.ownerToken, AgentAttemptStatus.RUNNING,
                        lastObservedEventId = resumeEvent.eventId,
                    )
                    refreshCapabilityAfterHumanWait(scope, attempts, running, generation)
                    onAgentObservation(AgentObservationUpdate(status = "running"))
                }
            }
        }
        val observed = try {
            adapter.observeTurnResult(
                turn = turn,
                timeoutMs = agentObservationTimeoutMs ?: agentOsAdapterProperties.observationTimeoutMs,
                onIntermediateVerdict = { waiting ->
                    if (activeWait.get()?.ref != waiting.questionRef) {
                        activeWait.set(ActiveWait(waiting.questionRef, waiting.waitKind))
                        newTransaction {
                            attempts.transition(
                                scope, namespaceId, workflowId, step.id, reservation.attemptId,
                                reservation.ownerToken, AgentAttemptStatus.WAITING_HUMAN,
                            )
                        }
                        onAgentObservation(
                            AgentObservationUpdate(
                                status = "waiting_human",
                                questionRef = waiting.questionRef,
                                text = waiting.questionText?.take(MAX_QUESTION_TEXT),
                                type = waiting.evidence["questionType"]?.toString()?.take(MAX_QUESTION_TYPE),
                                waitKind = waiting.waitKind,
                                agentName = waiting.evidence["agentName"] as? String,
                                maxIterationsReached = (waiting.evidence["maxIterationsReached"] as? Number)?.toInt(),
                                toolName = waiting.evidence["toolName"] as? String,
                                options = (waiting.evidence["options"] as? List<*>)
                                    .orEmpty().mapNotNull { it?.toString()?.take(MAX_QUESTION_OPTION) }.take(MAX_QUESTION_OPTIONS),
                            ),
                        )
                    }
                },
                onAnswerObserved = { answer ->
                    val wait = activeWait.get()
                    if (wait != null && wait.waitKind == VerdictDeriver.WAIT_KIND_QUESTION &&
                        answer.answeredQuestionId == wait.ref
                    ) {
                        resumeFromWait(answer, VerdictDeriver.pauseGeneration(wait.ref, wait.waitKind, answer))
                        activeWait.set(null)
                    }
                },
                onPauseResumed = { resumeEvent ->
                    val wait = activeWait.get()
                    if (wait != null && wait.waitKind in VerdictDeriver.PAUSE_WAIT_KINDS) {
                        resumeFromWait(resumeEvent, VerdictDeriver.pauseGeneration(wait.ref, wait.waitKind, resumeEvent))
                        // Reset so that an AMBIGUOUS confirmation pausing again on the same ref is a new wait.
                        activeWait.set(null)
                    }
                },
            )
        } catch (error: Exception) {
            runCatching { adapter.reconcileResult(TurnToken.unbaselined(caseId, reservation.attemptId, scope)) }.getOrElse {
                AgentOsObservationResult(AgentOsExecutionVerdict.Indeterminate(
                    reason = "AGENT_OBSERVATION_ERROR: ${error.message ?: error.toString()}",
                    evidence = mapOf("caseId" to caseId, "attemptId" to reservation.attemptId),
                ))
            }
        }
        val parked = VerdictDeriver.parkedPause(observed.verdict)
        val pendingWait = activeWait.get()
        if (pendingWait != null && observed.verdict !is AgentOsExecutionVerdict.WaitingHuman && parked == null) {
            newTransaction {
                val current = attempts.find(scope, namespaceId, workflowId, step.id, reservation.attemptId)
                if (current?.status == AgentAttemptStatus.WAITING_HUMAN) {
                    val resumeEvent = persistedResumeOf(adapter, turn, caseId, pendingWait)
                    if (resumeEvent != null) {
                        val running = attempts.transition(
                            scope, namespaceId, workflowId, step.id, reservation.attemptId,
                            reservation.ownerToken, AgentAttemptStatus.RUNNING,
                            lastObservedEventId = resumeEvent.eventId,
                        )
                        refreshCapabilityAfterHumanWait(
                            scope, attempts, running,
                            VerdictDeriver.pauseGeneration(pendingWait.ref, pendingWait.waitKind, resumeEvent),
                        )
                        onAgentObservation(AgentObservationUpdate(status = "running"))
                    }
                }
            }
        }
        // A structured result accepted by Factory is the terminal authority.
        // AgentOS commonly becomes IDLE after the submit tool, so consult the
        // durable result before any reconnect/kill escalation.
        val acceptedResult = agentStepResultService?.acceptedResult(
            scope, namespaceId, workflowId, step.id, reservation.attemptId,
        )
        if (acceptedResult != null) {
            val businessVerdict = when (acceptedResult.status) {
                AgentStepResultStatus.PASS ->
                    AgentOsExecutionVerdict.Succeeded(
                        outputs = mapOf(
                            "summary" to acceptedResult.summary,
                            "claims" to acceptedResult.claims,
                            "findings" to acceptedResult.findings,
                            "artifacts" to acceptedResult.artifacts,
                        ).let { outputs -> acceptedResult.selectedRoutes?.let { outputs + ("selectedRoutes" to it) } ?: outputs },
                        evidence = mapOf("resultId" to acceptedResult.resultId, "source" to "factory-step-result"),
                    )
                AgentStepResultStatus.FAIL ->
                    AgentOsExecutionVerdict.Failed(
                        code = "FACTORY_STEP_RESULT_FAILED",
                        message = acceptedResult.summary,
                        evidence = mapOf("resultId" to acceptedResult.resultId, "source" to "factory-step-result"),
                    )
                AgentStepResultStatus.NEEDS_RESEARCH ->
                    // Blocked, not failed: the Succeeded carrier is used ONLY to
                    // hand the authoritative result to the finalize phase, which
                    // detects the `NEEDS_RESEARCH` marker and emits
                    // [CapabilityOutcome.AgentNeedsResearch] without terminalizing
                    // the attempt as a failure and without sealing the run.
                    AgentOsExecutionVerdict.Succeeded(
                        outputs = mapOf(
                            "summary" to acceptedResult.summary,
                            "claims" to acceptedResult.claims,
                            "findings" to acceptedResult.findings,
                            "artifacts" to acceptedResult.artifacts,
                        ),
                        evidence = mapOf(
                            "resultId" to acceptedResult.resultId,
                            "source" to "factory-step-result",
                            "status" to NEEDS_RESEARCH_MARKER,
                        ),
                    )
                AgentStepResultStatus.IN_PROGRESS ->
                    // Waiting for an external condition, not failed: same carrier technique as NEEDS_RESEARCH.
                    AgentOsExecutionVerdict.Succeeded(
                        outputs = mapOf(
                            "summary" to acceptedResult.summary,
                            "claims" to acceptedResult.claims,
                            "findings" to acceptedResult.findings,
                            "artifacts" to acceptedResult.artifacts,
                            "retryAfterSeconds" to acceptedResult.retryAfterSeconds,
                        ).filterValues { it != null },
                        evidence = mapOf(
                            "resultId" to acceptedResult.resultId,
                            "source" to "factory-step-result",
                            "status" to IN_PROGRESS_MARKER,
                        ),
                    )
            }
            return AgentOsObservationResult(businessVerdict, observed.runtimeProof)
        }
        parked?.let { return AgentOsObservationResult(it, observed.runtimeProof) }
        // Without an accepted result, an indeterminate observation starts the
        // normal reconnect/kill escalation chain.
        return if (observed.verdict is AgentOsExecutionVerdict.Indeterminate) {
            val escalation = observationEscalation.escalate(adapter, caseId, reservation.attemptId, observed.verdict)
            AgentOsObservationResult(escalation.verdict, escalation.runtimeProof)
        } else observed
    }

    /**
     * The persisted event that resumed [wait], read from the durable history after an observation that ended
     * without a verdict for it, or null when it was not resumed (or cannot be read).
     *
     * A question reads the whole case history for its `AnswerEvent`, as it always did. A pause reads only the events
     * of the current attempt's turn ([AgentOsExecutionAdapter.persistedTurnEvents]): a missing baseline or an
     * unreachable AgentOS means "not resumed", never a guess. Interruptions propagate.
     */
    private fun persistedResumeOf(
        adapter: AgentOsExecutionAdapter,
        turn: TurnToken,
        caseId: String,
        wait: ActiveWait,
    ): CaseEventView? {
        if (wait.waitKind == VerdictDeriver.WAIT_KIND_QUESTION) {
            return adapter.persistedEvents(caseId).lastOrNull {
                it.type == CaseEventView.ANSWER_EVENT && it.answeredQuestionId == wait.ref
            }
        }
        val events = try {
            adapter.persistedTurnEvents(turn)
        } catch (error: RestClientException) {
            if (isThreadInterruption(error)) {
                Thread.currentThread().interrupt()
                throw error
            }
            logger.warn { "AgentOS history unavailable while checking whether pause '${wait.ref}' was resumed: ${error.javaClass.simpleName}" }
            null
        } ?: return null
        return VerdictDeriver.resumeOf(events, wait.ref, wait.waitKind)
    }

    /**
     * Restarts the fixed 15-minute active capability budget only when the same
     * AgentOS attempt actually resumes from a persisted human wait. The question
     * id is the durable generation key: retries/restarts of the same answer do
     * not repeatedly extend the budget. Rotation and clear-token replacement are
     * both fenced; terminal/cancelled/superseded attempts remain closed.
     */
    private fun refreshCapabilityAfterHumanWait(
        scope: TenantScope,
        attempts: DurableAgentAttemptService,
        attempt: DurableAgentAttempt,
        questionId: String,
    ) {
        val resultService = agentStepResultService ?: return
        val oldToken = attempt.capabilityToken?.takeIf { it.isNotBlank() } ?: return
        val refreshKey = "agentos-query-user:${attempt.attemptId}:$questionId"
        val currentCapability = resultService.resolveCapability(scope, oldToken)
        if (currentCapability?.refreshKey == refreshKey) return
        val issued = try {
            resultService.refresh(
                scope = scope,
                observed = AgentStepResultObservedIdentity(
                    attemptId = attempt.attemptId,
                    caseId = attempt.caseId,
                    agentName = attempt.agentName,
                    namespaceId = attempt.namespaceId,
                ),
                runtimeId = AGENTOS_RUNTIME_ID,
                refreshKey = refreshKey,
            )
        } catch (_: ResultAttemptNotRefreshableException) {
            return
        }
        val replaced = attempts.replaceCapability(scope, attempt, oldToken, issued.token)
        if (replaced == null) {
            logger.info {
                "Result capability rotated but attempt ${attempt.attemptId} changed concurrently; " +
                    "the stale execution will remain fenced"
            }
        }
    }

    /**
     * Phase 3 of the bridge: validates the verdict, persists the durable outputs as
     * `agent-result` evidence and finalizes the attempt (fenced on the owner token).
     *
     * Authority note: a `pass` evidence is persisted here only on
     * [AgentOsExecutionVerdict.Succeeded]. The SSE verdict itself never derives
     * `Succeeded` from a free-text agent message (see
     * [io.whozoss.factory.adapter.agentos.VerdictDeriver]): the authoritative
     * success of an agent step is a structured result submitted through the
     * `agent-step-results` capability channel; the SSE verdict only observes
     * the lifecycle, explicit failures and human checkpoints.
     */
    private fun finalizeAgentAttempt(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        reservation: AgentReservation,
        verdict: AgentOsExecutionVerdict,
        workspaceDelta: WorkspaceDelta = WorkspaceDelta(),
        toolEvents: List<ToolEventView> = emptyList(),
        watchedPaths: List<String> = emptyList(),
        runtimeProof: VerdictDeriver.RuntimeCaseTerminationProof? = null,
    ): CapabilityExecution {
        val agentId = step.responsibility.name ?: "agent"
        val executionId = currentExecution(scope, namespaceId, workflowId, step.id)?.get("executionId")
        if (executionId != null) {
            val attempt = requireNotNull(durableAgentAttemptService.find(scope, namespaceId, workflowId, step.id, reservation.attemptId))
            val pinned = attempt.contextEnvelope?.let { AttemptContextEnvelope.fromJson(it).inputs["stepExecutionId"] }
            check(pinned == executionId) { "EXECUTION_GENERATION_FENCED" }
        }
        if (workspaceDeltaCollector != null && ( workspaceDelta.changedFilesDuringTurn.isNotEmpty() || workspaceDelta.watchedFiles.isNotEmpty())) {
            evidenceRepository.append(
                scope,
                namespaceId,
                workflowId,
                WorkflowEvidenceItem(
                    evidenceId = UUID.randomUUID().toString(),
                    namespaceId = namespaceId,
                    workflowId = workflowId,
                    stepId = step.id,
                    kind = "workspace-delta",
                    outcome = workspaceDelta.captureStatus.name.lowercase(),
                    source = mapOf("kind" to "agentos-workspace", "agentId" to agentId, "attemptId" to reservation.attemptId),
                    facts = mapOf(
                        "attemptId" to reservation.attemptId,
                        "stepId" to step.id,
                        "executionId" to executionId,
                        "captureStatus" to workspaceDelta.captureStatus.name,
                        "headShaBefore" to workspaceDelta.headShaBefore,
                        "headShaAfter" to workspaceDelta.headShaAfter,
                        "changedFilesDuringTurn" to workspaceDelta.changedFilesDuringTurn,
                        "watchedFiles" to workspaceDelta.watchedFiles.mapValues { (_, wf) ->
                            mapOf(
                                "path" to wf.path,
                                "existsBefore" to wf.existsBefore,
                                "sha256Before" to wf.sha256Before,
                                "existsAfter" to wf.existsAfter,
                                "sha256After" to wf.sha256After,
                                "patchAfter" to wf.patchAfter,
                            )
                        },
                        "degradedReason" to workspaceDelta.degradedReason,
                    ),
                    idempotencyKey = "workspace-delta:${reservation.attemptId}",
                    createdAt = null,
                ),
            )
        }
        fun persistEvidence(outcome: String, facts: Map<String, Any?>): String {
            val evidenceId = UUID.randomUUID().toString()
            evidenceRepository.append(
                scope,
                namespaceId,
                workflowId,
                WorkflowEvidenceItem(
                    evidenceId = evidenceId,
                    namespaceId = namespaceId,
                    workflowId = workflowId,
                    stepId = step.id,
                    kind = AGENT_RESULT_EVIDENCE_KIND,
                    outcome = outcome,
                    source = mapOf("kind" to "agentos-adapter", "agentId" to agentId, "attemptId" to reservation.attemptId),
                    facts = facts + mapOf("attemptId" to reservation.attemptId, "stepId" to step.id, "executionId" to executionId) + runtimeProofFacts(runtimeProof),
                    idempotencyKey = null,
                    createdAt = null,
                ),
            )
            return evidenceId
        }
        return when (verdict) {
            is AgentOsExecutionVerdict.Succeeded -> {
                if (verdict.evidence["status"] == IN_PROGRESS_MARKER) {
                    // Accepted IN_PROGRESS: the external condition is still pending. The attempt is closed as
                    // `indeterminate` (terminal, neither success nor failure) with a dedicated code; the sequencer
                    // parks the step in `waiting_external` and re-arms attempt N+1 at the next poll.
                    val evidenceId = persistEvidence(
                        "in_progress",
                        mapOf(
                            "status" to IN_PROGRESS_MARKER,
                            "summary" to verdict.outputs["summary"],
                            "outputs" to verdict.outputs,
                            "evidence" to verdict.evidence,
                        ),
                    )
                    durableAgentAttemptService.finalize(
                        scope, namespaceId, workflowId, step.id, reservation.attemptId, reservation.ownerToken,
                        AgentAttemptStatus.INDETERMINATE,
                        failureCode = AGENT_IN_PROGRESS_CODE,
                        resultEvidenceId = evidenceId,
                    )
                    CapabilityExecution(
                        CapabilityOutcome.AgentInProgress(
                            stepId = step.id,
                            persona = step.responsibility.name,
                            attemptId = reservation.attemptId,
                            resultId = verdict.evidence["resultId"]?.toString(),
                            summary = verdict.outputs["summary"]?.toString() ?: "",
                            retryAfterSeconds = (verdict.outputs["retryAfterSeconds"] as? Number)?.toInt(),
                        ),
                        evidenceId = evidenceId,
                        attemptId = reservation.attemptId,
                    )
                } else if (verdict.evidence["status"] == NEEDS_RESEARCH_MARKER) {
                    // Authoritative NEEDS_RESEARCH verdict: the step is BLOCKED, not
                    // failed. Persist the original proof and record the predecessor
                    // attempt as `indeterminate` (terminal, but neither a success nor
                    // a failure) — never as `failed`. The routing layer re-arms the
                    // step as a brand-new attempt on the same worktree.
                    val evidenceId = persistEvidence(
                        "needs_research",
                        mapOf(
                            "status" to NEEDS_RESEARCH_MARKER,
                            "summary" to verdict.outputs["summary"],
                            "outputs" to verdict.outputs,
                            "evidence" to verdict.evidence,
                        ),
                    )
                    durableAgentAttemptService.finalize(
                        scope, namespaceId, workflowId, step.id, reservation.attemptId, reservation.ownerToken,
                        AgentAttemptStatus.INDETERMINATE,
                        failureCode = "AGENT_NEEDS_RESEARCH",
                        resultEvidenceId = evidenceId,
                    )
                    CapabilityExecution(
                        CapabilityOutcome.AgentNeedsResearch(
                            stepId = step.id,
                            persona = step.responsibility.name,
                            attemptId = reservation.attemptId,
                            resultId = verdict.evidence["resultId"]?.toString(),
                            summary = verdict.outputs["summary"]?.toString() ?: "",
                            findings = (verdict.outputs["findings"] as? List<Any?>) ?: emptyList(),
                            artifacts = (verdict.outputs["artifacts"] as? List<Any?>) ?: emptyList(),
                            claims = (verdict.outputs["claims"] as? Map<*, *>)?.toCheckedJsonObject() ?: emptyMap(),
                        ),
                        evidenceId = evidenceId,
                        attemptId = reservation.attemptId,
                    )
                } else {
                    // Synchronous plugin step-result validation (Lot 2, §5.3 & §6.1)
                    val validationVerdict = evaluateStepResultValidators(
                        scope = scope,
                        namespaceId = namespaceId,
                        workflowId = workflowId,
                        step = step,
                        agentName = agentId,
                        outputs = verdict.outputs,
                        workspaceDelta = workspaceDelta,
                        toolEvents = toolEvents,
                        watchedPaths = watchedPaths,
                        attemptId = reservation.attemptId,
                    )
                    if (validationVerdict is StepValidationVerdict.Rejected) {
                        val wfInst = workflowRepository.findInstance(scope, namespaceId, workflowId)
                        val parentRunId = parentRunIdOf(wfInst)
                        if (parentRunId != null && validationVerdict.findings.isNotEmpty()) {
                            runService?.applyStepValidationUpdate(
                                scope = scope,
                                namespaceId = namespaceId,
                                runId = parentRunId,
                                sourceFragmentId = workflowId,
                                update = RunUpdate(addedFindings = validationVerdict.findings),
                                idempotencyKey = "validator-rejection:${reservation.attemptId}:${step.id}:${validationVerdict.reasonCode}",
                                joinCallerTransaction = true,
                            )
                        }
                        val failureMsg = validationVerdict.findings.firstOrNull()?.message
                            ?: "Step result rejected by validator (${validationVerdict.reasonCode})"
                        val evidenceId = persistEvidence(
                            "fail",
                            mapOf(
                                "status" to "FAILED",
                                "code" to validationVerdict.reasonCode,
                                "message" to failureMsg,
                                "findings" to validationVerdict.findings.map {
                                    mapOf(
                                        "id" to it.id,
                                        "code" to it.code,
                                        "severity" to it.severity.name,
                                        "message" to it.message,
                                        "stepId" to it.stepId,
                                        "filePath" to it.filePath,
                                    )
                                },
                                "outputs" to verdict.outputs,
                                "evidence" to verdict.evidence,
                            ),
                        )
                        durableAgentAttemptService.finalize(
                            scope, namespaceId, workflowId, step.id, reservation.attemptId, reservation.ownerToken,
                            AgentAttemptStatus.FAILED, failureCode = validationVerdict.reasonCode, resultEvidenceId = evidenceId,
                        )
                        return CapabilityExecution(
                            CapabilityOutcome.AgentFailed(
                                step.id,
                                step.responsibility.name,
                                validationVerdict.reasonCode,
                                failureMsg,
                                verdict.evidence,
                            ),
                            evidenceId = evidenceId,
                            attemptId = reservation.attemptId,
                        )
                    }
                    val evidenceId = persistEvidence(
                        "pass",
                        mapOf("status" to "PASS", "outputs" to verdict.outputs, "evidence" to verdict.evidence, "validatorsAccepted" to true),
                    )
                    durableAgentAttemptService.finalize(
                        scope, namespaceId, workflowId, step.id, reservation.attemptId, reservation.ownerToken,
                        AgentAttemptStatus.SUCCEEDED, resultEvidenceId = evidenceId,
                    )
                    CapabilityExecution(
                        CapabilityOutcome.AgentCompleted(step.id, step.responsibility.name, "PASS", verdict.outputs),
                        evidenceId = evidenceId,
                        attemptId = reservation.attemptId,
                    )
                }
            }
            is AgentOsExecutionVerdict.Failed -> {
                val evidenceId = persistEvidence(
                    "fail",
                    mapOf("status" to "FAILED", "code" to verdict.code, "message" to verdict.message, "evidence" to verdict.evidence),
                )
                durableAgentAttemptService.finalize(
                    scope, namespaceId, workflowId, step.id, reservation.attemptId, reservation.ownerToken,
                    AgentAttemptStatus.FAILED, failureCode = verdict.code, resultEvidenceId = evidenceId,
                )
                CapabilityExecution(
                    CapabilityOutcome.AgentFailed(step.id, step.responsibility.name, verdict.code, verdict.message, verdict.evidence),
                    evidenceId = evidenceId,
                    attemptId = reservation.attemptId,
                )
            }
            is AgentOsExecutionVerdict.Interrupted -> {
                // An interruption that records a user Stop is the user's cancellation, not a failure: the attempt
                // keeps the USER_CANCELLED code (so a replay recognises it) and the step is sealed `cancelled`.
                val userCancelled = verdict.reason.startsWith(VerdictDeriver.USER_CANCELLED_PREFIX)
                val evidenceId = persistEvidence(
                    "fail",
                    mapOf("status" to "INTERRUPTED", "reason" to verdict.reason, "evidence" to verdict.evidence),
                )
                durableAgentAttemptService.finalize(
                    scope, namespaceId, workflowId, step.id, reservation.attemptId, reservation.ownerToken,
                    AgentAttemptStatus.INTERRUPTED,
                    failureCode = if (userCancelled) USER_CANCELLED else "AGENT_INTERRUPTED",
                    resultEvidenceId = evidenceId,
                )
                CapabilityExecution(
                    if (userCancelled) {
                        CapabilityOutcome.AgentCancelled(step.id, step.responsibility.name, reservation.attemptId)
                    } else {
                        CapabilityOutcome.AgentFailed(step.id, step.responsibility.name, "AGENT_INTERRUPTED", verdict.reason, verdict.evidence)
                    },
                    evidenceId = evidenceId,
                    attemptId = reservation.attemptId,
                )
            }
            is AgentOsExecutionVerdict.Indeterminate -> {
                val evidenceId = persistEvidence(
                    "fail",
                    mapOf("status" to "INDETERMINATE", "reason" to verdict.reason, "evidence" to verdict.evidence),
                )
                durableAgentAttemptService.finalize(
                    scope, namespaceId, workflowId, step.id, reservation.attemptId, reservation.ownerToken,
                    AgentAttemptStatus.INDETERMINATE, failureCode = "AGENT_INDETERMINATE", resultEvidenceId = evidenceId,
                )
                CapabilityExecution(
                    CapabilityOutcome.AgentFailed(step.id, step.responsibility.name, "AGENT_INDETERMINATE", verdict.reason, verdict.evidence),
                    evidenceId = evidenceId,
                    attemptId = reservation.attemptId,
                )
            }
            is AgentOsExecutionVerdict.WaitingHuman -> {
                persistEvidence(
                    "waiting_human",
                    mapOf(
                        "status" to "WAITING_HUMAN",
                        "questionRef" to verdict.questionRef,
                        "questionText" to verdict.questionText,
                        "evidence" to verdict.evidence,
                    ),
                )
                // A paused observation that timed out is parked by the same observer lease: the attempt may
                // already be WAITING_HUMAN. The self-transition is skipped, never refused.
                val alreadyWaiting = durableAgentAttemptService
                    .find(scope, namespaceId, workflowId, step.id, reservation.attemptId)
                    ?.status == AgentAttemptStatus.WAITING_HUMAN
                if (!alreadyWaiting) {
                    durableAgentAttemptService.transition(
                        scope, namespaceId, workflowId, step.id, reservation.attemptId, reservation.ownerToken,
                        AgentAttemptStatus.WAITING_HUMAN,
                    )
                }
                CapabilityExecution(
                    CapabilityOutcome.HumanCheckpointRequired(step.id, step.responsibility.name),
                    attemptId = reservation.attemptId,
                )
            }
        }
    }

    /**
     * Replays a terminal attempt without re-driving AgentOS: the last durable
     * `agent-result` evidence (or the terminal status) decides the outcome.
     */
    private fun terminalAgentExecution(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        reservation: AgentReservation,
    ): CapabilityExecution {
        val status = reservation.terminalStatus ?: AgentAttemptStatus.INDETERMINATE
        val results = evidenceRepository.list(scope, namespaceId, workflowId, step.id)
            .filter { it.kind == AGENT_RESULT_EVIDENCE_KIND }
        val evidence = results.lastOrNull { it.facts["attemptId"] == reservation.attemptId }
            ?: results.lastOrNull { it.facts["attemptId"] == null }
        if (evidence?.outcome == "in_progress") {
            val accepted = acceptedStepResult(scope, namespaceId, workflowId, step.id, reservation.attemptId)
            if (accepted?.status == AgentStepResultStatus.IN_PROGRESS) {
                return CapabilityExecution(
                    CapabilityOutcome.AgentInProgress(step.id, step.responsibility.name, reservation.attemptId,
                        accepted.resultId, accepted.summary, accepted.retryAfterSeconds),
                    evidenceId = evidence.evidenceId, attemptId = reservation.attemptId,
                )
            }
        }
        if (evidence?.outcome == "needs_research") {
            val accepted = acceptedStepResult(scope, namespaceId, workflowId, step.id, reservation.attemptId)
            if (accepted?.status == AgentStepResultStatus.NEEDS_RESEARCH) {
                return CapabilityExecution(
                    CapabilityOutcome.AgentNeedsResearch(step.id, step.responsibility.name, reservation.attemptId,
                        accepted.resultId, accepted.summary, accepted.findings, accepted.artifacts),
                    evidenceId = evidence.evidenceId, attemptId = reservation.attemptId,
                )
            }
        }
        return when (status) {
            AgentAttemptStatus.SUCCEEDED -> CapabilityExecution(
                CapabilityOutcome.AgentCompleted(step.id, step.responsibility.name, "PASS", evidence?.facts ?: emptyMap()),
                evidenceId = evidence?.evidenceId,
                attemptId = reservation.attemptId,
            )
            else -> CapabilityExecution(
                CapabilityOutcome.AgentFailed(
                    step.id,
                    step.responsibility.name,
                    evidence?.facts?.get("code")?.toString() ?: "AGENT_${status.dbValue.uppercase()}",
                    evidence?.facts?.get("message")?.toString() ?: "Attempt already terminal as '${status.dbValue}'.",
                    evidence?.facts ?: emptyMap(),
                ),
                evidenceId = evidence?.evidenceId,
                attemptId = reservation.attemptId,
            )
        }
    }

    /**
     * Agent capability: three phases — claim (short tx), external turn (no tx),
     * terminalize + evidence (short tx). Any transport exception is turned into
     * an explicit failure and terminalized outside the failed call — never a
     * false success and never an unhandled 500 masking the cause.
     */
    private fun resolveAgentViaPolling(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        repoRoot: Path,
        ticket: String?,
    ): CapabilityExecution {
        val agentId = step.responsibility.name ?: "agent"
        val briefTemplate = buildBrief(scope, namespaceId, workflowId, step, ticket)
        // The Factory chooses the AgentOS case id so the submission capability
        // it mints can be bound to the exact case that will submit the result.
        val caseId = UUID.randomUUID().toString()

        // Phase 1 — short transaction: reserve the attempt and mint the token.
        val attemptId = UUID.randomUUID().toString()
        val brief = renderSubmissionIdentifiers(briefTemplate, attemptId)
        publishActiveAgentCase(scope, namespaceId, workflowId, step.id, attemptId, agentId, caseId)
        val claim = newTransaction {
            attemptRepository.insert(
                scope,
                AgentStepAttemptRecord(
                    namespaceId = namespaceId,
                    workflowId = workflowId,
                    stepId = step.id,
                    attemptId = attemptId,
                    agentId = agentId,
                    status = "running",
                    revision = 1,
                    payload = "{}",
                ),
            )
            AgentClaim(
                attemptId = attemptId,
                capabilityToken = issueCapability(scope, namespaceId, workflowId, step, attemptId, caseId, agentId, brief),
            )
        }

        // Phase 2 — no transaction: the (potentially long) AgentOS turn.
        val outcome = try {
            resolver.resolve(
                step,
                repoRoot,
                namespaceId,
                workflowId,
                brief,
                claim.attemptId,
                claim.capabilityToken,
                caseId,
            )
        } catch (error: Exception) {
            CapabilityOutcome.AgentFailed(
                stepId = step.id,
                persona = step.responsibility.name,
                code = "AGENT_TURN_ERROR",
                message = error.message ?: error.toString(),
            )
        }

        // Phase 3 — short transaction: terminalize the attempt and record the evidence.
        return newTransaction {
            val passed = outcome is CapabilityOutcome.AgentCompleted
            attemptRepository.terminalize(
                scope,
                namespaceId,
                workflowId,
                step.id,
                claim.attemptId,
                if (passed) "completed" else "failed",
            )
            val evidenceId = UUID.randomUUID().toString()
            evidenceRepository.append(
                scope,
                namespaceId,
                workflowId,
                WorkflowEvidenceItem(
                    evidenceId = evidenceId,
                    namespaceId = namespaceId,
                    workflowId = workflowId,
                    stepId = step.id,
                    kind = "agent-turn",
                    outcome = if (passed) "pass" else "fail",
                    source = mapOf("kind" to "agentos", "agentId" to agentId, "attemptId" to claim.attemptId),
                    facts = agentFacts(outcome, claim.attemptId),
                    idempotencyKey = null,
                    createdAt = null,
                ),
            )
            CapabilityExecution(outcome, evidenceId = evidenceId, attemptId = claim.attemptId)
        }
    }

    /** Publishes the current worker case as trusted Factory projection metadata. */
    private fun publishActiveAgentCase(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        stepId: String,
        attemptId: String,
        agentId: String,
        caseId: String,
    ) {
        val instance = workflowRepository.findInstance(scope, namespaceId, workflowId) ?: return
        val nextInstance = instance.instance.toMutableMap()
        val controllerExecution = linkedMapOf<String, Any?>(
            "kind" to "agentos",
            "runtimeId" to "agentos-primary",
            "agentId" to agentId,
            "caseId" to caseId,
            "stepId" to stepId,
            "attemptId" to attemptId,
        )
        nextInstance["controllerExecution"] = controllerExecution
        nextInstance["activeAgentCase"] = controllerExecution
        val next = instance.copy(
            revision = instance.revision + 1,
            instance = nextInstance,
        )
        nextInstance["revision"] = next.revision
        workflowRepository.updateInstance(scope, namespaceId, workflowId, instance.revision, next)
    }

    /**
     * Mint the single-use submission capability for [attemptId]. Issuance is
     * best-effort: a non-safe persona or a missing issuer must not fail the DAG
     * step, it only means the worker cannot submit through the capability
     * channel. Failures are swallowed (the step still runs and is recorded).
     */
    /**
     * Creates the result-channel attempt and capability before the AgentOS case request.
     * A configured issuer is authoritative: any issuance failure aborts the run before
     * the first message, so a governed worker can never start without its binding.
     * The null issuer remains supported only for source-level/unit compositions.
     */
    private fun issueDurableCapability(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        attemptId: String,
        caseId: String,
        agentName: String,
        brief: String,
    ): String? {
        val issuer = agentStepResultService ?: return null
        attemptRepository.insert(
            scope,
            AgentStepAttemptRecord(namespaceId, workflowId, step.id, attemptId, agentName, "running", 1, "{}"),
        )
        return issuer.issue(
            scope,
            AgentStepResultCapabilityIdentity(
                attemptId = attemptId,
                workflowId = workflowId,
                stepId = step.id,
                namespaceId = namespaceId,
                caseId = caseId,
                agentName = agentName,
                briefHash = CanonicalJsonHash.sha256(brief),
            ),
        ).token
    }

    private fun issueCapability(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        attemptId: String,
        caseId: String,
        agentName: String,
        brief: String?,
    ): String? {
        val issuer = agentStepResultService
        if (issuer == null) {
            // An absent issuer is an explicit fact, never a silent skip: only
            // pure unit tests may construct this service without the shared
            // AgentStepResultService. In production a missing issuer means a
            // broken composition root and must be observable.
            if (issuerAbsenceLogged.compareAndSet(false, true)) {
                logger.warn {
                    "RESULT_CAPABILITY_ISSUER_ABSENT: no AgentStepResultService is wired — " +
                        "agent steps run without a structured result-submission capability"
                }
            }
            return null
        }
        return runCatching {
            issuer.issue(
                scope,
                AgentStepResultCapabilityIdentity(
                    attemptId = attemptId,
                    workflowId = workflowId,
                    stepId = step.id,
                    namespaceId = namespaceId,
                    caseId = caseId,
                    agentName = agentName,
                    briefHash = CanonicalJsonHash.sha256(brief ?: ""),
                ),
            ).token
        }.getOrNull()
    }

    private fun runtimeProofFacts(proof: VerdictDeriver.RuntimeCaseTerminationProof?): Map<String, Any?> =
        proof?.let { mapOf("runtimeCaseTerminationProof" to mapOf("caseId" to it.caseId, "attemptId" to it.attemptId, "eventId" to it.eventId, "status" to it.status)) }.orEmpty()

    private fun agentFacts(outcome: CapabilityOutcome, attemptId: String): Map<String, Any?> = when (outcome) {
        is CapabilityOutcome.AgentCompleted ->
            outcome.facts + mapOf("attemptId" to attemptId, "status" to outcome.status)
        is CapabilityOutcome.AgentFailed ->
            outcome.facts + mapOf("attemptId" to attemptId, "code" to outcome.code, "message" to outcome.message)
        is CapabilityOutcome.AgentDeferred ->
            mapOf("attemptId" to attemptId, "code" to outcome.code, "message" to outcome.message)
        else -> mapOf("attemptId" to attemptId)
    }

    companion object {
        const val WORKTREE_OCCUPANCY_EVIDENCE_KIND = "worktree-occupancy"
        /** Evidence kind carrying the durable, structured outputs of an agent step. */
        const val AGENT_RESULT_EVIDENCE_KIND = "agent-result"
        const val CASE_GIT_UNAVAILABLE = "CASE_GIT_UNAVAILABLE"
        private const val MAX_COMMIT_SUBJECT = 120
        private const val MAX_SUMMARY_CHARS = 3000
        /** Evidence kind of the deterministic GitHub PR checks step. */
        const val CI_CHECKS_EVIDENCE_KIND = "ci-checks"
        /** Same 256 KiB bound as the worker result artifacts, shared by everything shown on a human gate. */
        private const val MAX_SUBMISSION_BYTES = 262_144
        private const val MAX_CI_CHECKS = 100

        /** Failure code of an agent attempt closed by an accepted IN_PROGRESS result (not a failure: a poll). */
        const val AGENT_IN_PROGRESS_CODE = "AGENT_IN_PROGRESS"
        private const val POLL_SUMMARY_IN_BRIEF = 1_000

        /** Evidence marker of an accepted IN_PROGRESS verdict (waiting for an external condition, not a failure). */
        const val IN_PROGRESS_MARKER = "IN_PROGRESS"


        /** Failure code of an attempt sealed by an explicit user cancellation (Stop). */
        const val USER_CANCELLED = "USER_CANCELLED"
        private const val RUN_BRIEF_KIND = "run-brief"
        private const val GITAY_AGENT = "Gitay"
        private const val A11Y_REVIEWER_AGENT = "A11yReviewer"

        /** Evidence marker of an authoritative NEEDS_RESEARCH verdict (blocked, not failed). */
        const val NEEDS_RESEARCH_MARKER = "NEEDS_RESEARCH"

        /** Failure code returned when another execution holds a live lease on the attempt. */
        const val AGENT_ATTEMPT_CONFLICT = "AGENT_ATTEMPT_CONFLICT"

        /** Deferred code returned when another writer occupies the parent Run worktree. */
        const val AGENT_WORKTREE_OCCUPIED = "AGENT_WORKTREE_OCCUPIED"

        /**
         * Deterministic, safe-identifier-compatible durable attempt id of a step
         * execution. Keying the UUID on `(workflowId, stepId)` makes the bridge replayable:
         * a retried run recovers the very same attempt (and its AgentOS case)
         * instead of creating a duplicate.
         */
        fun stableAttemptId(workflowId: String, stepId: String): String =
            UUID.nameUUIDFromBytes("factory-attempt|$workflowId|$stepId".toByteArray(Charsets.UTF_8)).toString()

        /**
         * Deterministic durable attempt id of the [attemptNumber]-th execution
         * of a step, used by the retry path. Attempt #1 keeps the historical
         * [stableAttemptId] form (so existing replay/idempotence behaviour is
         * unchanged); a retry allocates
         * [io.whozoss.factory.agentattempt.service.DurableAgentAttemptService.nextAttemptNumber]
         * (>= 2) and registers a brand-new attempt under this id — the prior
         * terminal attempt stays an immutable record of the earlier try.
         */
        fun retryAttemptId(workflowId: String, stepId: String, attemptNumber: Int): String =
            if (attemptNumber <= 1) {
                stableAttemptId(workflowId, stepId)
            } else {
                UUID.nameUUIDFromBytes(
                    "factory-attempt|$workflowId|$stepId|$attemptNumber".toByteArray(Charsets.UTF_8),
                ).toString()
            }

        /**
         * Deterministic AgentOS case UUID bound to a workflow step.
         *
         * AgentOS models case ids as UUIDs. UUID.nameUUIDFromBytes gives us a
         * stable, standards-compliant UUID while preserving replay idempotency.
         */
        fun stableCaseId(workflowId: String, stepId: String): String =
            UUID.nameUUIDFromBytes("$workflowId#$stepId".toByteArray(Charsets.UTF_8)).toString()

        /** Process-local locks serialising the register+claim of one attempt. */
        private val reservationLocks = ConcurrentHashMap<String, ReentrantLock>()
        private const val MAX_QUESTION_TEXT = 2_000
        private const val MAX_QUESTION_TYPE = 100
        private const val MAX_QUESTION_OPTIONS = 20
        private const val MAX_QUESTION_OPTION = 500
        private const val AGENTOS_RUNTIME_ID = "agentos-primary"

        /** Resolver codes produced only while loading/validating the target manifest, before execute(). */
        private val PRE_SPAWN_CODE_REFUSALS = setOf(
            CODE_WORKSPACE_NOT_MOUNTED,
            VERIFICATION_MANIFEST_MISSING,
            VERIFICATION_MANIFEST_INVALID,
            VERIFICATION_NOT_DECLARED,
        )
    }
}

