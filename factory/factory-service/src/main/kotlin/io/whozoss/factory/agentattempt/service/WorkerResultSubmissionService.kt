package io.whozoss.factory.agentattempt.service

import com.fasterxml.jackson.databind.JsonNode
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.VerdictDeriver
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AgentStepResultObservedIdentity
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.ResultAttemptNotRefreshableException
import io.whozoss.factory.persistence.TenantScope
import org.springframework.beans.factory.annotation.Autowired
import java.time.Instant
import io.whozoss.factory.agentattempt.domain.CanonicalJsonHash
import io.whozoss.factory.agentattempt.domain.InvalidResultRequestException
import io.whozoss.factory.agentattempt.persistence.ScopedDurableAgentAttempt
import io.whozoss.factory.error.ResourceNotFoundException
import org.springframework.stereotype.Service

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
) {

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
        if (attempt.status == io.whozoss.factory.agentattempt.domain.AgentAttemptStatus.INDETERMINATE &&
            attempt.failureCode == "AGENT_NEEDS_RESEARCH"
        ) {
            val latest = durableAttempts.findLatestForStep(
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
        if (attempt.status == AgentAttemptStatus.WAITING_HUMAN) {
            attempt = refreshParkedCapability(found.scope, attempt) ?: attempt
        }
        return results.submitTrusted(
            scope = found.scope,
            attempt = attempt,
            business = result,
            agentName = null,
            idempotencyKey = "${attempt.attemptId}:$effectiveKey",
        )
    }

    private fun refreshParkedCapability(scope: TenantScope, attempt: DurableAgentAttempt): DurableAgentAttempt? {
        val adapter = agentOsExecutionAdapter ?: return null
        val oldToken = attempt.capabilityToken?.takeIf { it.isNotBlank() } ?: return null
        val events = runCatching { adapter.persistedEvents(attempt.caseId) }.getOrNull() ?: return null
        val ownEvents = events.filter { event ->
            val timestamp = event.timestamp?.let { runCatching { Instant.parse(it) }.getOrNull() }
            attempt.startedAt == null || timestamp == null || !timestamp.isBefore(attempt.startedAt)
        }
        val resumed = VerdictDeriver.lastResumedPause(ownEvents) ?: return null
        val generation = VerdictDeriver.pauseGeneration(resumed.ref, resumed.waitKind, resumed.resumeEvent)
        val key = "agentos-query-user:${attempt.attemptId}:$generation"
        if (results.resolveCapability(scope, oldToken)?.refreshKey == key) return null
        val issued = try {
            results.refresh(scope, AgentStepResultObservedIdentity(attempt.attemptId, attempt.caseId, attempt.agentName, attempt.namespaceId), "agentos-primary", key)
        } catch (_: ResultAttemptNotRefreshableException) { return null }
        durableAttempts.replaceCapability(scope, attempt, oldToken, issued.token)
        return durableAttempts.find(scope, attempt.namespaceId, attempt.workflowId, attempt.stepId, attempt.attemptId)
    }

    private fun resolveAttempt(organizationId: String, attemptId: String): ScopedDurableAgentAttempt {
        val matches = durableAttempts.findByOrganizationAndAttemptId(organizationId, attemptId)
        return when (matches.size) {
            0 -> throw ResourceNotFoundException("No durable attempt '$attemptId' exists")
            1 -> matches.single()
            else -> throw InvalidResultRequestException("The attemptId resolves to several durable attempts")
        }
    }
}
