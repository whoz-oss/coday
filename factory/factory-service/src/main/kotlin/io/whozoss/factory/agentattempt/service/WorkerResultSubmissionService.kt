package io.whozoss.factory.agentattempt.service

import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.TurnToken
import io.whozoss.factory.adapter.agentos.VerdictDeriver
import io.whozoss.factory.adapter.agentos.isThreadInterruption
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AgentStepResultObservedIdentity
import io.whozoss.factory.agentattempt.domain.CanonicalJsonHash
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.InvalidResultRequestException
import io.whozoss.factory.agentattempt.domain.ResultAttemptNotRefreshableException
import io.whozoss.factory.agentattempt.persistence.ScopedDurableAgentAttempt
import io.whozoss.factory.error.ResourceNotFoundException
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import mu.KotlinLogging
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClientException
import tools.jackson.databind.JsonNode

/**
 * Accepts the structured result a worker submits through the standard AgentOS
 * `HTTP_API` integration (`POST /api/factory/agent-step-results`).
 *
 * The worker only knows the Factory `attemptId`. The workflow, step, namespace
 * and tenant are never taken from the caller: the attempt is resolved within the
 * caller's ORGANIZATION and the submission then runs under the attempt's OWN
 * persisted scope. Authentication establishes only the organization; the
 * attempt owns the authoritative workstream and namespace.
 */
@Service
class WorkerResultSubmissionService(
    private val durableAttempts: DurableAgentAttemptService,
    private val results: AgentStepResultService,
    @param:Autowired(required = false) private val agentOsExecutionAdapter: AgentOsExecutionAdapter? = null,
    @param:Autowired(required = false) private val workflowRepository: WorkflowRepository? = null,
) {
    private val logger = KotlinLogging.logger {}

    /**
     * Result of the submit-time capability refresh of a paused attempt.
     *
     * The refresh only ever writes the result capability, under the same compare-and-set operations as the live
     * observer, the continuation endpoint and the recovery worker.
     */
    sealed interface RefreshOutcome {
        /** The capability was rotated for the latest resumed pause; [attempt] carries the new token. */
        data class Refreshed(
            val attempt: DurableAgentAttempt,
        ) : RefreshOutcome

        /** The capability already is the one of the latest resume (or a concurrent writer just rotated it). */
        data class AlreadyCurrent(
            val attempt: DurableAgentAttempt,
        ) : RefreshOutcome

        /** Nothing to refresh: [reason] says why. The submission goes on with the current token. */
        data class NotApplicable(
            val reason: String,
        ) : RefreshOutcome
    }

    fun submit(
        organizationId: String,
        attemptId: String,
        result: JsonNode,
        idempotencyKey: String,
    ): AgentStepResultSubmission {
        val found = resolveAttempt(organizationId, attemptId)
        var attempt = found.attempt
        var effectiveKey = idempotencyKey

        // If an agent was resumed Directly in AgentOS (instead of via Factory's resume_research)
        // after a NEEDS_RESEARCH attempt, it reuses the predecessor's attemptId and Idempotency-Key.
        // Transparently redirect to (or create) the latest open attempt for this step.
        if (attempt.status == AgentAttemptStatus.INDETERMINATE &&
            attempt.failureCode == "AGENT_NEEDS_RESEARCH"
        ) {
            val latest =
                durableAttempts.findLatestForStep(
                    found.scope,
                    attempt.namespaceId,
                    attempt.workflowId,
                    attempt.stepId,
                )
            if (latest != null && latest.attemptId != attempt.attemptId && !latest.status.terminal) {
                effectiveKey = idempotencyKey.replace(attempt.attemptId, latest.attemptId)
                attempt = latest
            }
        }

        // Integrity: the attempt must still carry the frozen brief it was registered with.
        if (attempt.brief?.let(CanonicalJsonHash::sha256) == null) {
            throw InvalidResultRequestException("The durable attempt has no frozen context")
        }
        // Only a paused attempt can have been resumed outside Factory: every other submission is untouched.
        if (attempt.status == AgentAttemptStatus.WAITING_HUMAN && isPausedStep(found.scope, attempt)) {
            val outcome = refreshPausedCapability(found.scope, attempt)
            logger.info { "Submit-time capability refresh of attempt '${attempt.attemptId}': $outcome" }
            when (outcome) {
                is RefreshOutcome.Refreshed -> attempt = outcome.attempt
                is RefreshOutcome.AlreadyCurrent -> attempt = outcome.attempt
                is RefreshOutcome.NotApplicable -> Unit
            }
        }
        return results.submitTrusted(
            scope = found.scope,
            attempt = attempt,
            business = result,
            agentName = null,
            idempotencyKey = "${attempt.attemptId}:$effectiveKey",
        )
    }

    /**
     * True when the projected wait of the step of [attempt] is a **pause** (iteration limit or tool confirmation).
     * A cheap local read: a question wait, or no projection, is not paused.
     */
    private fun isPausedStep(
        scope: TenantScope,
        attempt: DurableAgentAttempt,
    ): Boolean {
        val repository = workflowRepository ?: return false
        val waitKind =
            (
                repository
                    .findStepStates(scope, attempt.namespaceId, attempt.workflowId)
                    .firstOrNull { it.stepId == attempt.stepId }
                    ?.payload
                    ?.get("waitingQuestion") as? Map<*, *>
            )?.get("waitKind") as? String
        return waitKind != null && waitKind in VerdictDeriver.PAUSE_WAIT_KINDS
    }

    /**
     * Refreshes the result capability of a paused attempt that was resumed outside Factory, so the agent's submit is
     * accepted.
     *
     * The history read is scoped to the attempt's own turn through the per-attempt baseline (never timestamps). A
     * failed read, a missing baseline, or a pause that was never resumed all give [RefreshOutcome.NotApplicable] and
     * the submission continues with the current token. Both the rotation and the replacement are compare-and-set:
     * when one of them loses a race the attempt is re-read and its current token is used.
     */
    private fun refreshPausedCapability(
        scope: TenantScope,
        attempt: DurableAgentAttempt,
    ): RefreshOutcome {
        val adapter =
            agentOsExecutionAdapter
                ?: return RefreshOutcome.NotApplicable("no AgentOS adapter")
        val oldToken =
            attempt.capabilityToken?.takeIf { it.isNotBlank() }
                ?: return RefreshOutcome.NotApplicable("attempt has no capability")
        val events =
            try {
                adapter.persistedTurnEvents(TurnToken.unbaselined(attempt.caseId, attempt.attemptId, scope))
            } catch (error: RestClientException) {
                if (isThreadInterruption(error)) {
                    Thread.currentThread().interrupt()
                    throw error
                }
                return RefreshOutcome.NotApplicable("AgentOS history unavailable (${error.javaClass.simpleName})")
            } ?: return RefreshOutcome.NotApplicable("no baseline for the attempt turn")
        val resumed =
            VerdictDeriver.lastResumedPause(events)
                ?: return RefreshOutcome.NotApplicable("the pause was not resumed")
        val generation = VerdictDeriver.pauseGeneration(resumed.ref, resumed.waitKind, resumed.resumeEvent)
        val key = "agentos-query-user:${attempt.attemptId}:$generation"
        if (results.resolveCapability(scope, oldToken)?.refreshKey == key) return RefreshOutcome.AlreadyCurrent(attempt)
        val issued =
            try {
                results.refresh(
                    scope,
                    AgentStepResultObservedIdentity(
                        attempt.attemptId,
                        attempt.caseId,
                        attempt.agentName,
                        attempt.namespaceId,
                    ),
                    AGENTOS_RUNTIME_ID,
                    key,
                )
            } catch (_: ResultAttemptNotRefreshableException) {
                return RefreshOutcome.AlreadyCurrent(reread(scope, attempt))
            }
        val replaced =
            durableAttempts.replaceCapability(scope, attempt, oldToken, issued.token)
                ?: return RefreshOutcome.AlreadyCurrent(reread(scope, attempt))
        return RefreshOutcome.Refreshed(replaced)
    }

    /** The attempt as it is now: a concurrent winner never leaves the submission with a stale token. */
    private fun reread(
        scope: TenantScope,
        attempt: DurableAgentAttempt,
    ): DurableAgentAttempt =
        durableAttempts.find(scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId)
            ?: attempt

    private fun resolveAttempt(
        organizationId: String,
        attemptId: String,
    ): ScopedDurableAgentAttempt {
        val matches = durableAttempts.findByOrganizationAndAttemptId(organizationId, attemptId)
        return when (matches.size) {
            0 -> throw ResourceNotFoundException("No durable attempt '$attemptId' exists")
            1 -> matches.single()
            else -> throw InvalidResultRequestException("The attemptId resolves to several durable attempts")
        }
    }

    private companion object {
        const val AGENTOS_RUNTIME_ID = "agentos-primary"
    }
}
