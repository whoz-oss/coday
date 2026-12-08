package io.whozoss.factory.capability

import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.domain.StepQuestionLimits
import io.whozoss.factory.agentattempt.persistence.AgentStepAttemptRepository
import io.whozoss.factory.agentattempt.service.AgentStepResultService
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import io.whozoss.factory.workflow.persistence.EvidenceAppendResult
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import org.springframework.stereotype.Service
import tools.jackson.databind.ObjectMapper
import java.nio.charset.StandardCharsets
import java.util.UUID

data class SubCaseRetry(
    val attemptId: String,
    val caseId: String,
    val previousCaseId: String,
    val rootCaseId: String,
)

/**
 * Bounded view of the result of a failed attempt, handed to [NeedsResearchRouter.retryFailed].
 *
 *  - [resultId] is the accepted structured result, when one exists;
 *  - [failureCode] is the durable failure code of the attempt, when it has one;
 *  - [summary] is the business summary (or the failure code and message read from the
 *    `agent-result` evidence). A blank or `null` summary means the previous result could not be retrieved;
 *  - [findings] are the structured findings of the accepted result.
 */
data class FailedAttemptSummary(
    val resultId: String?,
    val failureCode: String?,
    val summary: String?,
    val findings: List<*> = emptyList<Any?>(),
) {
    /** Whether anything about the previous result could be retrieved. */
    val available: Boolean get() = !summary.isNullOrBlank()
}

/**
 * Governed successor attempts: durable preservation of a NEEDS_RESEARCH verdict, governed human
 * resumption of that verdict and governed human retry of a failed agent step.
 *
 * Factory never spawns an undeclared agent when an agent step's authoritative result is
 * `NEEDS_RESEARCH`, and never seals the run as a terminal `FAIL`. [preserveProof] durably
 * records the original verdict (summary / findings / artifacts / claims) as an append-only
 * `needs-research` evidence item, which is never rewritten. The step then stays in
 * `needs_research` until either:
 *  - its definition declares `outcomeTransitions.needsResearch.return`, and the outcome router
 *    replays the declared upstream region (see `OutcomeTransitionService`); or
 *  - an authenticated engineer calls [resume] (the governed `resume_research` action).
 *
 * [resume] is the human counterpart: an authenticated engineer supplies missing
 * information (or confirms that repository access was fixed out of band) and a
 * brand-new attempt `N+1` is registered. The successor always gets:
 *  - its OWN result-channel row and single-use capability, bound to the hash of
 *    ITS brief (the predecessor's capability is consumed and never reused);
 *  - a brief whose submission identifiers (`attemptId`, `Idempotency-Key`) are
 *    those of the successor, enriched with the supplemental context;
 *  - the predecessor's case family, environment link and amendment pin.
 *
 * [retryFailed] is the human retry of a FAILED agent step. It registers the same kind of successor
 * (same case family, own capability, brief rewritten with the successor ids) and enriches the brief with
 * the previous attempt's result and the engineer's optional text. Renaming this class to a neutral
 * successor-attempt name is out of scope.
 */
@Service
class NeedsResearchRouter(
    private val attempts: DurableAgentAttemptService,
    private val evidence: WorkflowEvidenceRepository,
    private val resultService: AgentStepResultService? = null,
    /**
     * Legacy result-channel attempt rows. A capability can only be issued for an
     * existing row, so the successor row is registered here before issuance.
     * Optional so narrow unit compositions can omit it.
     */
    private val stepAttempts: AgentStepAttemptRepository? = null,
) {
    /**
     * Durable, append-only preservation of the original NEEDS_RESEARCH proof.
     * Returns the id of the item actually persisted: on an idempotent replay it
     * is the pre-existing item, never the freshly generated candidate id.
     * [WorkflowService.resumeResearch][io.whozoss.factory.workflow.service.WorkflowService.resumeResearch]
     * relies on this exact `needs-research` evidence item.
     */
    fun preserveProof(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        result: CapabilityOutcome.AgentNeedsResearch,
    ): String {
        val candidateId = UUID.randomUUID().toString()
        val appended =
            evidence.append(
                scope,
                namespaceId,
                workflowId,
                WorkflowEvidenceItem(
                    evidenceId = candidateId,
                    namespaceId = namespaceId,
                    workflowId = workflowId,
                    stepId = step.id,
                    kind = NEEDS_RESEARCH_EVIDENCE_KIND,
                    outcome = NEEDS_RESEARCH_OUTCOME,
                    source =
                        mapOf(
                            "kind" to "factory-needs-research-router",
                            "attemptId" to result.attemptId,
                            "persona" to result.persona,
                        ),
                    facts =
                        mapOf(
                            "stepId" to step.id,
                            "status" to "NEEDS_RESEARCH",
                            "summary" to result.summary,
                            "findings" to result.findings,
                            "artifacts" to result.artifacts,
                            "claims" to result.claims,
                            "resultId" to result.resultId,
                            "attemptId" to result.attemptId,
                        ),
                    idempotencyKey = "needs-research:${result.attemptId ?: step.id}",
                    createdAt = null,
                ),
            )
        return persistedEvidenceId(appended)
    }

    private fun persistedEvidenceId(result: EvidenceAppendResult): String =
        when (result) {
            is EvidenceAppendResult.Created -> result.item.evidenceId
            is EvidenceAppendResult.Idempotent -> result.item.evidenceId
            is EvidenceAppendResult.Collision -> error("Evidence append collided: ${result.code}")
        }

    /**
     * Issues the successor's OWN capability (see [SuccessorAttempts.issueCapability]).
     */
    private fun issueSuccessorCapability(
        scope: TenantScope,
        predecessor: DurableAgentAttempt?,
        successorId: String,
        successorBrief: String?,
        namespaceId: String,
        workflowId: String,
        stepId: String,
    ): String? =
        SuccessorAttempts.issueCapability(
            resultService,
            stepAttempts,
            scope,
            predecessor,
            successorId,
            successorBrief,
            namespaceId,
            workflowId,
            stepId,
        )

    /**
     * Human, governed resumption of a NEEDS_RESEARCH step as attempt `N+1`.
     *
     * The supplemental context is persisted as an audited evidence item, stored
     * in the bounded resumption context AND injected into the successor's brief
     * so the resumed turn actually receives it. Returns the successor attempt id.
     */
    fun resume(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        result: CapabilityOutcome.AgentNeedsResearch,
        additionalContext: String,
        actorId: String,
    ): String {
        val predecessor =
            result.attemptId?.let { attempts.find(scope, namespaceId, workflowId, step.id, it) }
                ?: error("NEEDS_RESEARCH predecessor attempt is unavailable")
        val nextNumber = attempts.nextAttemptNumber(scope, namespaceId, workflowId, step.id)
        val successorId = CapabilityExecutionService.retryAttemptId(workflowId, step.id, nextNumber)

        val evidenceId =
            persistedEvidenceId(
                evidence.append(
                    scope,
                    namespaceId,
                    workflowId,
                    WorkflowEvidenceItem(
                        evidenceId = UUID.randomUUID().toString(),
                        namespaceId = namespaceId,
                        workflowId = workflowId,
                        stepId = step.id,
                        kind = RESUMPTION_EVIDENCE_KIND,
                        outcome = "accepted",
                        source = mapOf("kind" to "factory-needs-research-resumption", "actorId" to actorId),
                        facts =
                            mapOf(
                                "attemptId" to result.attemptId,
                                "resultId" to result.resultId,
                                "successorAttemptId" to successorId,
                                "additionalContext" to additionalContext,
                            ),
                        idempotencyKey = "needs-research-resumption:$successorId",
                        createdAt = null,
                    ),
                ),
            )
        val context = resumptionContextJson(result, evidenceId)
        val brief = successorBrief(predecessor, successorId, supplement = researchSupplement(result, additionalContext))
        attempts.registerRetry(
            scope,
            DurableAgentAttempt(
                attemptId = successorId,
                caseId = predecessor.caseId,
                namespaceId = namespaceId,
                workflowId = workflowId,
                stepId = step.id,
                attemptNumber = nextNumber,
                agentName = predecessor.agentName,
                capabilityToken =
                    issueSuccessorCapability(
                        scope,
                        predecessor,
                        successorId,
                        brief,
                        namespaceId,
                        workflowId,
                        step.id,
                    ),
                brief = brief,
                environmentRef = predecessor.environmentRef,
                expectedEnvironmentRevision = predecessor.expectedEnvironmentRevision,
                resumptionContext = context,
                contextEnvelope = successorEnvelope(predecessor, brief, nextNumber),
                expectedAmendmentSeq = predecessor.expectedAmendmentSeq,
                rootCaseId = predecessor.rootCaseId,
                parentCaseId = predecessor.parentCaseId,
            ),
        )
        return successorId
    }

    /**
     * Human, governed retry of a FAILED agent step as attempt `N+1`, in the same case family.
     *
     * A failed attempt without an accepted result keeps its physical worktree (fail-closed). The successor
     * inherits that exact occupation: it is TRANSFERRED to it inside the caller's transaction (never released),
     * so a rollback of the retry leaves the predecessor's occupation untouched. The predecessor attempt and its
     * evidence are never rewritten. Returns the successor attempt id.
     */
    fun retryFailed(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        predecessor: DurableAgentAttempt,
        previousResult: FailedAttemptSummary,
        additionalContext: String,
        actorId: String,
        stepExecutionId: String? = null,
    ): String {
        val nextNumber = attempts.nextAttemptNumber(scope, namespaceId, workflowId, step.id)
        val successorId = CapabilityExecutionService.retryAttemptId(workflowId, step.id, nextNumber)

        val evidenceId =
            persistedEvidenceId(
                evidence.append(
                    scope,
                    namespaceId,
                    workflowId,
                    WorkflowEvidenceItem(
                        evidenceId = UUID.randomUUID().toString(),
                        namespaceId = namespaceId,
                        workflowId = workflowId,
                        stepId = step.id,
                        kind = FAILED_STEP_RETRY_EVIDENCE_KIND,
                        outcome = "accepted",
                        source = mapOf("kind" to "factory-failed-step-retry", "actorId" to actorId),
                        facts =
                            mapOf(
                                "attemptId" to predecessor.attemptId,
                                "successorAttemptId" to successorId,
                                "previousFailureCode" to previousResult.failureCode,
                                "previousResultId" to previousResult.resultId,
                                "additionalContext" to additionalContext,
                            ) + (stepExecutionId?.let { mapOf("stepExecutionId" to it) } ?: emptyMap()),
                        idempotencyKey = "failed-step-retry:$successorId",
                        createdAt = null,
                    ),
                ),
            )
        val context = retryContextJson(predecessor, previousResult, evidenceId)
        val brief =
            successorBrief(
                predecessor,
                successorId,
                retrySupplement(previousResult, additionalContext),
                stepExecutionId,
            )
        // One call: registration, fenced occupation transfer and binding commit or roll back together with the
        // caller's transaction. Nothing is released here, a release would commit on its own.
        attempts.registerRetryTransferringOccupancy(
            scope,
            predecessor,
            DurableAgentAttempt(
                attemptId = successorId,
                caseId = predecessor.caseId,
                namespaceId = namespaceId,
                workflowId = workflowId,
                stepId = step.id,
                attemptNumber = nextNumber,
                agentName = predecessor.agentName,
                capabilityToken =
                    issueSuccessorCapability(
                        scope,
                        predecessor,
                        successorId,
                        brief,
                        namespaceId,
                        workflowId,
                        step.id,
                    ),
                brief = brief,
                environmentRef = predecessor.environmentRef,
                expectedEnvironmentRevision = predecessor.expectedEnvironmentRevision,
                resumptionContext = context,
                contextEnvelope = successorEnvelope(predecessor, brief, nextNumber, stepExecutionId),
                expectedAmendmentSeq = predecessor.expectedAmendmentSeq,
                rootCaseId = predecessor.rootCaseId,
                parentCaseId = predecessor.parentCaseId,
            ),
        )
        return successorId
    }

    /** Registers a clean-context successor in a new child of the workflow root, within the caller's transaction. */
    fun retryFailedInSubCase(
        scope: TenantScope,
        namespaceId: String,
        workflowId: String,
        step: WorkflowStepDefinition,
        predecessor: DurableAgentAttempt,
        previousResult: FailedAttemptSummary,
        additionalContext: String,
        actorId: String,
        stepExecutionId: String? = null,
    ): SubCaseRetry {
        val root = predecessor.rootCaseId?.takeIf { it.isNotBlank() } ?: error("Sub-case retry needs a root case")
        val nextNumber = attempts.nextAttemptNumber(scope, namespaceId, workflowId, step.id)
        val successorId = CapabilityExecutionService.retryAttemptId(workflowId, step.id, nextNumber)
        val newCaseId = subCaseId(workflowId, step.id, nextNumber)
        val evidenceId =
            persistedEvidenceId(
                evidence.append(
                    scope,
                    namespaceId,
                    workflowId,
                    WorkflowEvidenceItem(
                        evidenceId = UUID.randomUUID().toString(),
                        namespaceId = namespaceId,
                        workflowId = workflowId,
                        stepId = step.id,
                        kind = SUB_CASE_RETRY_EVIDENCE_KIND,
                        outcome = "accepted",
                        source = mapOf("kind" to SUB_CASE_RETRY_SOURCE_KIND, "actorId" to actorId),
                        facts =
                            mapOf(
                                "attemptId" to predecessor.attemptId,
                                "previousAttemptId" to predecessor.attemptId,
                                "successorAttemptId" to successorId,
                                "previousCaseId" to predecessor.caseId,
                                "newCaseId" to newCaseId,
                                "rootCaseId" to root,
                                "previousFailureCode" to previousResult.failureCode,
                                "previousResultId" to previousResult.resultId,
                                "additionalContext" to additionalContext,
                            ) + (stepExecutionId?.let { mapOf("stepExecutionId" to it) } ?: emptyMap()),
                        idempotencyKey = "sub-case-retry:$successorId",
                        createdAt = null,
                    ),
                ),
            )
        val context =
            mapper.writeValueAsString(
                linkedMapOf(
                    "reason" to SUB_CASE_RETRY_REASON,
                    "previousAttemptId" to predecessor.attemptId,
                    "previousResultId" to previousResult.resultId,
                    "failureCode" to previousResult.failureCode?.take(FAILURE_CODE_LIMIT),
                    "previousCaseId" to predecessor.caseId,
                    "newCaseId" to newCaseId,
                    "retryEvidenceId" to evidenceId,
                ),
            )
        val brief =
            successorBrief(
                predecessor,
                successorId,
                subCaseSupplement(previousResult, additionalContext),
                stepExecutionId,
            )
        attempts.registerSubCaseRetryTransferringOccupancy(
            scope,
            predecessor,
            DurableAgentAttempt(
                attemptId = successorId,
                caseId = newCaseId,
                namespaceId = namespaceId,
                workflowId = workflowId,
                stepId = step.id,
                attemptNumber = nextNumber,
                agentName = predecessor.agentName,
                capabilityToken =
                    SuccessorAttempts.issueCapability(
                        resultService,
                        stepAttempts,
                        scope,
                        predecessor,
                        successorId,
                        brief,
                        namespaceId,
                        workflowId,
                        step.id,
                        successorCaseId = newCaseId,
                    ),
                brief = brief,
                environmentRef = predecessor.environmentRef,
                expectedEnvironmentRevision = predecessor.expectedEnvironmentRevision,
                resumptionContext = context,
                contextEnvelope = successorEnvelope(predecessor, brief, nextNumber, stepExecutionId),
                expectedAmendmentSeq = predecessor.expectedAmendmentSeq,
                rootCaseId = root,
                parentCaseId = root,
            ),
        )
        return SubCaseRetry(successorId, newCaseId, predecessor.caseId, root)
    }

    private fun subCaseSupplement(
        previousResult: FailedAttemptSummary,
        additionalContext: String,
    ): String =
        buildString {
            appendLine("## Retry in a new sub-case")
            append("A previous attempt of this step failed because its context exceeded the model limit. An engineer asked to rerun the ")
            appendLine("step in a new sub-case of the root case, with the same worktree and branch.")
            append("The conversation of the previous attempt is not carried over: ")
            appendLine("rely on this brief, the inputs above and the current state of the worktree.")
            if (previousResult.available) {
                appendLine("Previous result: ${previousResult.summary!!.take(SUMMARY_IN_BRIEF)}")
            } else {
                appendLine(RESULT_UNAVAILABLE_SENTENCE)
            }
            if (additionalContext.isNotBlank()) {
                appendLine("Information supplied by the engineer:")
                appendLine("<<<")
                appendLine(additionalContext)
                appendLine(">>>")
            }
            append(
                "Complete the same step. Submit your result with the identifiers above; do not reuse identifiers of the previous attempt.",
            )
        }

    /** Brief section handed to the retried turn. The engineer text is fenced, never interpreted as tool instructions. */
    private fun retrySupplement(
        previousResult: FailedAttemptSummary,
        additionalContext: String,
    ): String =
        buildString {
            appendLine("## Retry of a failed attempt")
            appendLine("A previous attempt of this step failed and an engineer asked to retry it in the same case.")
            if (previousResult.available) {
                appendLine("Previous result: ${previousResult.summary!!.take(SUMMARY_IN_BRIEF)}")
            } else {
                appendLine(RESULT_UNAVAILABLE_SENTENCE)
            }
            if (additionalContext.isNotBlank()) {
                appendLine("Information supplied by the engineer:")
                appendLine("<<<")
                appendLine(additionalContext)
                appendLine(">>>")
            }
            append("Fix the cause of the failure and complete the same step. Submit your result with the identifiers above; ")
            append("do not reuse identifiers of the previous attempt.")
        }

    /**
     * Resumption context of a failed-step retry, serialized with Jackson. It only carries identifiers and a
     * short failure code: the engineer text and the previous summary are already in the audit evidence
     * (`retryEvidenceId`) and in the brief, so this document stays far below
     * [StepQuestionLimits.RESUMPTION_CONTEXT_BYTES] whatever the engineer typed (multibyte text included).
     */
    private fun retryContextJson(
        predecessor: DurableAgentAttempt,
        previousResult: FailedAttemptSummary,
        retryEvidenceId: String,
    ): String =
        mapper.writeValueAsString(
            linkedMapOf(
                "reason" to "FAILED_STEP_RETRY",
                "previousAttemptId" to predecessor.attemptId,
                "previousResultId" to previousResult.resultId,
                "failureCode" to previousResult.failureCode?.take(FAILURE_CODE_LIMIT),
                "retryEvidenceId" to retryEvidenceId,
            ),
        )

    /**
     * The successor brief: the predecessor's frozen brief with its submission
     * identifiers rewritten to the successor's, plus an optional supplement. The
     * predecessor's attempt id is a UUID, so a plain textual replacement is exact.
     */
    private fun successorBrief(
        predecessor: DurableAgentAttempt,
        successorId: String,
        supplement: String?,
        stepExecutionId: String? = null,
    ): String? = SuccessorAttempts.brief(predecessor, successorId, supplement, stepExecutionId)

    /** Brief section handed to the resumed turn. The user text is fenced, never interpreted as instructions about tools. */
    private fun researchSupplement(
        result: CapabilityOutcome.AgentNeedsResearch,
        additionalContext: String,
    ): String =
        buildString {
            appendLine("## Research resumption")
            appendLine("A previous attempt of this step ended with NEEDS_RESEARCH and an engineer has now supplied more information.")
            appendLine("Previous blocking summary: ${result.summary.take(SUMMARY_IN_BRIEF)}")
            appendLine("Information supplied by the engineer (it may also state that repository access was fixed out of band):")
            appendLine("<<<")
            appendLine(additionalContext)
            appendLine(">>>")
            append("Continue the same step with this information. Submit your result with the identifiers above; ")
            append("do not reuse identifiers of the previous attempt. Submit NEEDS_RESEARCH again only if a blocker remains.")
        }

    /** Keeps the predecessor envelope verbatim unless the brief changed, in which case only its hash/number are re-pinned. */
    private fun successorEnvelope(
        predecessor: DurableAgentAttempt,
        brief: String?,
        attemptNumber: Int,
        stepExecutionId: String? = null,
    ): String? = SuccessorAttempts.envelope(predecessor, brief, attemptNumber, stepExecutionId)

    /**
     * Bounded resumption context of a human resumption, serialized with Jackson
     * (never hand-escaped). It only carries identifiers and the previous summary, shrunk first when the byte
     * bound would be exceeded. The engineer text is NOT in this document: it is in the audit evidence
     * (`resumptionEvidenceId`) and in the successor brief, so its size can never break the byte bound.
     */
    private fun resumptionContextJson(
        result: CapabilityOutcome.AgentNeedsResearch,
        resumptionEvidenceId: String,
    ): String {
        fun build(summaryLimit: Int): String =
            mapper.writeValueAsString(
                linkedMapOf(
                    "reason" to "NEEDS_RESEARCH",
                    "summary" to result.summary.take(summaryLimit),
                    "previousResultId" to result.resultId,
                    "previousAttemptId" to result.attemptId,
                    "resumptionEvidenceId" to resumptionEvidenceId,
                ),
            )
        for (limit in intArrayOf(SUMMARY_LIMIT, 500, 0)) {
            val json = build(limit)
            if (json.toByteArray(StandardCharsets.UTF_8).size <= StepQuestionLimits.RESUMPTION_CONTEXT_BYTES) return json
        }
        throw IllegalArgumentException(
            "The research resumption context exceeds ${StepQuestionLimits.RESUMPTION_CONTEXT_BYTES} bytes",
        )
    }

    companion object {
        const val SUB_CASE_RETRY_EVIDENCE_KIND = "sub-case-retry"
        const val SUB_CASE_RETRY_SOURCE_KIND = "factory-sub-case-retry"
        const val SUB_CASE_RETRY_REASON = "SUB_CASE_RETRY"

        fun subCaseId(
            workflowId: String,
            stepId: String,
            attemptNumber: Int,
        ): String = CapabilityExecutionService.stableCaseId(workflowId, "$stepId#$attemptNumber")

        /** Durable evidence kind of a preserved NEEDS_RESEARCH verdict. */
        const val NEEDS_RESEARCH_EVIDENCE_KIND = "needs-research"
        const val NEEDS_RESEARCH_OUTCOME = "needs_research"

        /** Durable evidence kind of an audited human resumption. */
        const val RESUMPTION_EVIDENCE_KIND = "needs-research-resumption"

        /** Durable evidence kind of an audited human retry of a failed agent step. */
        const val FAILED_STEP_RETRY_EVIDENCE_KIND = "failed-step-retry"

        /** Sentence of the retry brief when nothing could be retrieved about the previous result. */
        const val RESULT_UNAVAILABLE_SENTENCE = "The previous result could not be retrieved."

        private const val SUMMARY_LIMIT = 2_000
        private const val SUMMARY_IN_BRIEF = 1_000
        private const val FAILURE_CODE_LIMIT = 128
        private val mapper = ObjectMapper()
    }
}
