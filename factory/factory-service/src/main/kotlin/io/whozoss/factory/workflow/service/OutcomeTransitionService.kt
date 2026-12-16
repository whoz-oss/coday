package io.whozoss.factory.workflow.service

import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AgentStepResultStatus
import io.whozoss.factory.agentattempt.service.AgentStepResultService
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.*
import io.whozoss.factory.workflow.persistence.*
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

/**
 * Durable correction decisions. All writes join ONE short transaction; no AgentOS/Git calls.
 * The instance CAS serializes decisions, history, invalidation and the outbox wakeup.
 * Only opted-in definitions use this ledger. Existing definitions/runs are not migrated.
 */
@Service
class OutcomeTransitionService(
    private val repository: WorkflowRepository,
    private val evidence: WorkflowEvidenceRepository,
    private val interactions: HumanInteractionRepository,
    private val attempts: DurableAgentAttemptService,
    @param:org.springframework.context.annotation.Lazy
    private val results: AgentStepResultService,
    private val submissions: SessionRunSubmissionService,
) {
    @Transactional
    fun initialize(scope: TenantScope, namespace: String, workflow: String, steps: List<WorkflowStepDefinition>) {
        if (steps.none { it.outcomeTransitions != null }) return
        val instance = requireNotNull(repository.findInstance(scope, namespace, workflow))
        val relations = instance.instance["relations"] as? Map<*, *>
        check(instance.instance["runId"] == null && relations?.get("runId") == null) {
            "OUTCOME_PARENT_FRAGMENT_UNSUPPORTED: parent selectors require an explicit terminal-failure policy before enabling local corrections"
        }
        if (instance.projection.containsKey("stepExecutions")) return
        // Never retrofit an already executed historical run.
        check(repository.findStepStates(scope, namespace, workflow).isEmpty()) { "OUTCOME_LEGACY_RUN_REQUIRES_NEW_RUN" }
        val executions = steps.map { execution(workflow, it.id, 1, 0, null) }
        save(scope, instance, instance.projection + ("stepExecutions" to executions))
        steps.forEach { step ->
            val item = executions.single { it["stepId"] == step.id }
            repository.upsertStepState(scope, WorkflowStepStateRecord(namespace, workflow, step.id, 1,
                if (step.dependsOn.isEmpty()) WorkflowStatuses.READY else WorkflowStatuses.PENDING,
                mapOf("execution" to item)))
        }
    }

    @Transactional
    fun record(scope: TenantScope, namespace: String, workflow: String, step: String,
               executionId: String?, status: String, attemptId: String? = null, evidenceId: String? = null) {
        if (executionId == null) return
        val instance = requireNotNull(repository.findInstance(scope, namespace, workflow))
        val history = history(instance)
        val current = history.lastOrNull { it["stepId"] == step } ?: error("EXECUTION_MISSING")
        check(current["executionId"] == executionId) { "EXECUTION_GENERATION_FENCED" }
        require(WorkflowStatuses.isKnown(status)) { "EXECUTION_STATUS_INVALID" }
        // Recovery may observe an already finalized agent execution. Do not regress its ledger
        // while the scheduler replays the same terminal result without dispatch.
        if (current["status"] in (WorkflowStatuses.TERMINAL + WorkflowStatuses.SKIPPED) && current["status"] != status) {
            check(status == WorkflowStatuses.RUNNING || status == WorkflowStatuses.READY) { "EXECUTION_ALREADY_TERMINAL" }
            return
        }
        val now = nowIso()
        val next = current.toMutableMap()
        next["status"] = status
        val state = repository.findStepStates(scope, namespace, workflow).single { it.stepId == step }
        (state.payload["startedAt"] as? String)?.let { next.putIfAbsent("startedAt", it) }
        if (status == WorkflowStatuses.RUNNING) next.putIfAbsent("startedAt", now)
        if (status in (WorkflowStatuses.TERMINAL + WorkflowStatuses.SKIPPED)) {
            next.putIfAbsent("completedAt", state.payload["completedAt"] as? String ?: now)
        }
        val latest = attempts.findLatestForStep(scope, namespace, workflow, step)
        val boundAttempt = latest?.takeIf { attempt ->
            attempt.contextEnvelope?.let {
                io.whozoss.factory.agentattempt.domain.AttemptContextEnvelope.fromJson(it).inputs["stepExecutionId"]
            } == executionId
        }
        val effectiveAttemptId = attemptId ?: boundAttempt?.attemptId
        if (attemptId != null) check(boundAttempt?.attemptId == attemptId) { "EXECUTION_ATTEMPT_MISMATCH" }
        effectiveAttemptId?.let { next["attemptId"] = it }
        evidenceId?.let { next["resultEvidenceId"] = it }
        check((state.payload["execution"] as? Map<*, *>)?.get("executionId") == executionId) { "EXECUTION_GENERATION_FENCED" }
        repository.upsertStepState(scope, state.copy(payload = state.payload + ("execution" to next)))
        save(scope, instance, instance.projection + ("stepExecutions" to history.map { if (it["executionId"] == executionId) next else it }))
    }

    /** Called before dependency evaluation, including after a restart between finalization and routing. */
    @Transactional
    fun advance(scope: TenantScope, namespace: String, workflow: String, steps: List<WorkflowStepDefinition>,
                repoRoot: String, ticket: String?): Boolean {
        val instance = requireNotNull(repository.findInstance(scope, namespace, workflow))
        if (!instance.projection.containsKey("stepExecutions")) return false
        check(instance.status == "active") { "OUTCOME_WORKFLOW_REMOVED" }
        val correction = instance.projection["correction"] as? Map<*, *>
        if (correction?.get("status") in setOf("waiting_human", "stopped")) return false
        val states = repository.findStepStates(scope, namespace, workflow).associateBy { it.stepId }
        for (step in steps) {
            val state = states[step.id] ?: continue
            // `fail.return` reacts to a FAILED step, `needsResearch.return` to a step parked in NEEDS_RESEARCH.
            // Both share the same replay ledger, correction context and region budget.
            val policy = when (state.status) {
                WorkflowStatuses.FAILED -> step.outcomeTransitions?.fail?.takeIf { it.action == "return" }
                WorkflowStatuses.NEEDS_RESEARCH -> step.outcomeTransitions?.needsResearch
                    ?.takeIf { it.action == "return" && step.responsibility.kind == ResponsibilityKind.AGENT }
                else -> null
            } ?: continue
            val current = history(instance).lastOrNull { it["stepId"] == step.id } ?: continue
            val trigger = when {
                state.status == WorkflowStatuses.NEEDS_RESEARCH -> needsResearchTrigger(scope, namespace, workflow, step, current)
                step.responsibility.kind == ResponsibilityKind.AGENT -> agentTrigger(scope, namespace, workflow, step, current)
                step.responsibility.kind == ResponsibilityKind.CODE -> ciTrigger(scope, namespace, workflow, step, current)
                step.responsibility.kind == ResponsibilityKind.HUMAN -> humanTrigger(scope, namespace, workflow, step, current)
                else -> null
            } ?: continue
            val handled = (instance.projection["outcomeDecisions"] as? List<*>)?.filterIsInstance<String>().orEmpty()
            if (trigger.key in handled) continue
            val target = requireNotNull(policy.target)
            val replay = OutcomeReplayPlan.scope(steps, target)
            // The triggering step is always inside its own replay scope: its own `needs_research` status is the
            // trigger itself, not an active step. Any OTHER step still active in the scope blocks the replay.
            check(replay.none { id -> id != step.id && states[id]?.status in CORRECTION_SCOPE_ACTIVE }) { "CORRECTION_SCOPE_ACTIVE" }
            check(attempts.findByWorkflow(scope, namespace, workflow).none { it.stepId in replay && !it.status.terminal }) { "CORRECTION_ATTEMPT_ACTIVE" }
            val regionKey = CanonicalHash.sha256Hex(replay.sorted().joinToString("\n"))
            val counters = (instance.projection["correctionCounts"] as? Map<*, *>)?.entries
                ?.associate { it.key.toString() to ((it.value as Number).toInt()) }.orEmpty()
            val cycle = counters[regionKey] ?: 0
            val base = policy.maxCycles ?: 2
            val extensions = (instance.projection["correctionBudgetExtensions"] as? Map<*, *>)?.get(regionKey) as? Number
            val extensionCount = extensions?.toInt() ?: 0
            val max = base + extensionCount
            val metadata = linkedMapOf<String, Any?>(
                "cycleId" to id("cycle:$workflow:${trigger.key}"), "cycleNumber" to cycle,
                "baseMaxCycles" to base, "budgetExtensions" to extensionCount, "regionKey" to regionKey,
                "triggeringResultEvidenceId" to trigger.resultEvidenceId, "triggeringCompletedAt" to trigger.completedAt,
                "maxCycles" to max, "status" to if (cycle >= max) "waiting_human" else "active",
                "triggeringStepId" to step.id, "triggeringAttemptId" to trigger.attemptId,
                "triggeringExecutionId" to current["executionId"], "returnTargetStepId" to target,
                "resultId" to trigger.key,
            )
            val relevantEvidence = evidence.list(scope, namespace, workflow).filter {
                (trigger.attemptId != null && it.facts["attemptId"] == trigger.attemptId) ||
                    (trigger.resultEvidenceId != null && it.evidenceId == trigger.resultEvidenceId) ||
                    it.kind in setOf("branch-preparation", "code-verification")
            }
            val context = mapOf(
                "rejectedResultId" to trigger.key, "rejectedAttemptId" to trigger.attemptId,
                "summary" to trigger.summary, "findings" to trigger.findings, "artifacts" to trigger.artifacts,
                "claims" to trigger.claims,
                // References only: historical PASS must not be mistaken for current dependency input.
                "priorHandoffEvidenceIds" to evidence.list(scope, namespace, workflow).filter {
                    it.kind == "agent-result" && it.outcome == "pass" && it.stepId in replay
                }.takeLast(20).map { it.evidenceId },
                "evidenceIds" to relevantEvidence.map { it.evidenceId },
                "workspaceEvidence" to relevantEvidence.filter { it.kind in setOf("workspace-delta", "branch-preparation", "code-verification") }.takeLast(20).map { it.facts },
                "relations" to instance.instance["relations"],
                "instruction" to correctionInstruction(step, trigger),
            )
            var projection = instance.projection + mapOf("correction" to metadata, "outcomeDecisions" to (handled + trigger.key), "correctionContext" to context)
            if (cycle >= max) {
                // Intervention is deliberately not an auto-approved governed retry.
                val interactionId = id("correction-human:$workflow:${trigger.key}")
                val ciRecheckable = isCiRecheckable(step)
                interactions.insert(
                    scope,
                    HumanInteractionRecord(
                        interactionId = interactionId,
                        namespaceId = namespace,
                        workflowId = workflow,
                        stepId = step.id,
                        interactionType = "correction_exhausted",
                        status = "waiting",
                        revision = 1,
                        payload = mapOf(
                            "prompt" to (
                                "Correction budget exhausted ($cycle/$max cycles) on '${step.id}'. " +
                                    "Continue with one more cycle, stop the run" + if (ciRecheckable) ", or re-check CI" else ""
                                ),
                            "actions" to exhaustionActions(ciRecheckable),
                            "executionId" to current["executionId"],
                            "correction" to metadata,
                        ),
                    ),
                )
                projection = projection + ("status" to WorkflowStatuses.WAITING_HUMAN)
            } else {
                metadata["cycleNumber"] = cycle + 1
                projection = projection + ("correctionCounts" to (counters + (regionKey to cycle + 1)))
                projection = projection + replayRegion(scope, namespace, workflow, instance, steps, states, replay, current,
                    state.status, trigger.attemptId, trigger.completedAt ?: nowIso(), trigger.resultEvidenceId, cycle + 1)
                submissions.submit(scope, namespace, workflow, repoRoot, "outcome-cycle:${metadata["cycleId"]}", ticket)
            }
            save(scope, instance, projection)
            val appended = evidence.append(scope, namespace, workflow, WorkflowEvidenceItem(
                id("outcome-evidence:$workflow:${trigger.key}"), namespace, workflow, step.id, "outcome-transition",
                metadata["status"] as String, mapOf("kind" to "factory-outcome-router"), metadata.toMap(),
                "outcome:${trigger.key}", null))
            check(appended !is EvidenceAppendResult.Collision) { "OUTCOME_DECISION_COLLISION" }
            return true
        }
        return false
    }

    /**
     * The human decisions on an exhausted correction budget. [wire] is the action type advertised to clients
     * ([WorkflowActionTypes]) and [label] the single source of its display label.
     */
    enum class CorrectionDecision(val wire: String, val label: String) {
        CONTINUE(WorkflowActionTypes.CONTINUE_CORRECTION, "Continue (+1 cycle)"),
        STOP(WorkflowActionTypes.STOP_CORRECTION, "Stop run"),
        RECHECK_CI(WorkflowActionTypes.RECHECK_CI, "Recheck CI"),
    }

    data class CorrectionDecisionOutcome(
        val decision: CorrectionDecision,
        val evidenceId: String,
        val runStatus: String,
        val revision: Int,
        val submission: SessionRunSubmissionService.SubmissionResult?,
    )

    /** Everything a decision handler needs, validated once by [decisionContext]. */
    private class DecisionContext(
        val scope: TenantScope,
        val namespace: String,
        val workflow: String,
        val steps: List<WorkflowStepDefinition>,
        val instance: WorkflowInstanceRecord,
        val interaction: HumanInteractionRecord,
        val correction: Map<String, Any?>,
        val stepId: String,
        val current: Map<String, Any?>,
        val states: Map<String, WorkflowStepStateRecord>,
        val state: WorkflowStepStateRecord,
        val decision: CorrectionDecision,
        val guidance: String,
        val actorId: String,
        val repoRoot: String,
        val ticket: String?,
        val replay: Set<String>,
        val regionKey: String,
        val counts: Map<String, Int>,
        val extensions: Map<String, Int>,
        val cycle: Int,
        val newExtensionCount: Int,
        val baseMaxCycles: Int,
        val previousMaxCycles: Int,
        val evidenceId: String,
        val human: Map<String, Any?>,
    )

    private data class DecisionResult(
        val projection: Map<String, Any?>,
        val submission: SessionRunSubmissionService.SubmissionResult? = null,
    )

    /**
     * Applies a human decision on an exhausted correction budget, in the caller's transaction.
     *
     * The instance is read once: [expectedInstanceRevision] is checked against it and the same record feeds the
     * final CAS of [save], so the revision fence and the CAS are one revision. Every refusal is a typed
     * [WorkflowException] (409 unless stated otherwise), so a client never receives a 500 for a lost race.
     */
    @Transactional
    fun decide(
        scope: TenantScope,
        namespace: String,
        workflow: String,
        steps: List<WorkflowStepDefinition>,
        interaction: HumanInteractionRecord,
        expectedInstanceRevision: Int,
        decision: CorrectionDecision,
        guidance: String,
        actorId: String,
        repoRoot: String,
        ticket: String?,
    ): CorrectionDecisionOutcome {
        val instance = requireNotNull(repository.findInstance(scope, namespace, workflow))
        if (instance.status != "active") throw workflowException(WorkflowErrorCodes.WORKFLOW_REMOVED)
        if (instance.revision != expectedInstanceRevision) {
            throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The expected revision is stale.")
        }
        val ctx = decisionContext(scope, namespace, workflow, steps, instance, interaction, decision, guidance, actorId, repoRoot, ticket)
        if (decision == CorrectionDecision.CONTINUE) requireReplayable(ctx)
        closeInteractionWithEvidence(ctx)
        val result = when (decision) {
            CorrectionDecision.CONTINUE -> decideContinue(ctx)
            CorrectionDecision.STOP -> decideStop(ctx)
            CorrectionDecision.RECHECK_CI -> decideRecheckCi(ctx)
        }
        save(scope, instance, result.projection)
        return CorrectionDecisionOutcome(
            decision = decision,
            evidenceId = ctx.evidenceId,
            runStatus = result.projection["status"] as String,
            revision = instance.revision + 1,
            submission = result.submission,
        )
    }

    private fun decisionContext(
        scope: TenantScope,
        namespace: String,
        workflow: String,
        steps: List<WorkflowStepDefinition>,
        instance: WorkflowInstanceRecord,
        interaction: HumanInteractionRecord,
        decision: CorrectionDecision,
        guidance: String,
        actorId: String,
        repoRoot: String,
        ticket: String?,
    ): DecisionContext {
        fun stale(message: String): WorkflowException = workflowException(WorkflowErrorCodes.INTERACTION_STALE, message)
        val correction = (instance.projection["correction"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
            ?: throw stale("The run has no correction to decide.")
        val interactionCorrection = interaction.payload["correction"] as? Map<*, *>
        val notWaiting = correction["status"] != "waiting_human" ||
            correction["cycleId"] != interactionCorrection?.get("cycleId") ||
            interaction.status != "waiting" ||
            interaction.interactionType != "correction_exhausted"
        if (notWaiting) throw stale("This correction decision was already taken or belongs to another cycle.")
        val stepId = correction["triggeringStepId"] as? String ?: throw stale("The triggering step is unknown.")
        val step = steps.firstOrNull { it.id == stepId } ?: throw stale("The triggering step is no longer defined.")
        val current = history(instance).lastOrNull { it["stepId"] == stepId } ?: throw stale("The triggering execution is unknown.")
        if (current["executionId"] != interaction.payload["executionId"]) {
            throw stale("The interaction belongs to a previous execution.")
        }
        if (decision == CorrectionDecision.RECHECK_CI && !isCiRecheckable(step)) {
            throw WorkflowException(
                WorkflowErrorCodes.ACTION_NOT_ALLOWED,
                "CI can only be rechecked after a '${OutcomeReplayPlan.CI_RETURN_CAPABLE}' failure.",
                statusCode = 409,
            )
        }
        val states = repository.findStepStates(scope, namespace, workflow).associateBy { it.stepId }
        val state = states[stepId] ?: throw stale("The triggering step has no state.")
        val replay = OutcomeReplayPlan.scope(steps, correction["returnTargetStepId"] as String)
        val regionKey = CanonicalHash.sha256Hex(replay.sorted().joinToString("\n"))
        val counts = counters(instance.projection, "correctionCounts")
        val extensions = counters(instance.projection, "correctionBudgetExtensions")
        val previousMaxCycles = (correction["maxCycles"] as Number).toInt()
        val evidenceId = id("correction-decision:$workflow:${interaction.interactionId}")
        return DecisionContext(
            scope = scope,
            namespace = namespace,
            workflow = workflow,
            steps = steps,
            instance = instance,
            interaction = interaction,
            correction = correction,
            stepId = stepId,
            current = current,
            states = states,
            state = state,
            decision = decision,
            guidance = guidance,
            actorId = actorId,
            repoRoot = repoRoot,
            ticket = ticket,
            replay = replay,
            regionKey = regionKey,
            counts = counts,
            extensions = extensions,
            cycle = counts[regionKey] ?: 0,
            newExtensionCount = (extensions[regionKey] ?: 0) + 1,
            // Legacy exhausted metadata has no `baseMaxCycles`: the effective budget then was the base.
            baseMaxCycles = (correction["baseMaxCycles"] as? Number)?.toInt() ?: previousMaxCycles,
            previousMaxCycles = previousMaxCycles,
            evidenceId = evidenceId,
            human = mapOf("interactionId" to interaction.interactionId, "actorId" to actorId, "evidenceId" to evidenceId),
        )
    }

    /** A region can be replayed only when nothing else is running in it. Checked BEFORE any write. */
    private fun requireReplayable(ctx: DecisionContext) {
        if (ctx.replay.any { it != ctx.stepId && ctx.states[it]?.status in CORRECTION_SCOPE_ACTIVE }) {
            throw workflowException(WorkflowErrorCodes.CORRECTION_SCOPE_ACTIVE, "Another step in the correction scope is still active.")
        }
        val activeAttempt = attempts.findByWorkflow(ctx.scope, ctx.namespace, ctx.workflow)
            .any { it.stepId in ctx.replay && !it.status.terminal }
        if (activeAttempt) {
            throw workflowException(WorkflowErrorCodes.CORRECTION_ATTEMPT_ACTIVE, "An agent attempt in the correction scope is still active.")
        }
    }

    /** Audited evidence of the decision, then the closure of its interaction and the journal event. */
    private fun closeInteractionWithEvidence(ctx: DecisionContext) {
        val facts = mutableMapOf<String, Any?>(
            "interactionId" to ctx.interaction.interactionId,
            "cycleId" to ctx.correction["cycleId"],
            "decision" to ctx.decision.wire,
            "regionKey" to ctx.regionKey,
            "previousMaxCycles" to ctx.previousMaxCycles,
            "triggeringExecutionId" to ctx.current["executionId"],
        )
        if (ctx.decision == CorrectionDecision.CONTINUE) {
            facts["newMaxCycles"] = ctx.baseMaxCycles + ctx.newExtensionCount
            facts["guidance"] = ctx.guidance
        }
        val kind = when (ctx.decision) {
            CorrectionDecision.CONTINUE -> "correction-budget-extended"
            CorrectionDecision.STOP -> "correction-stopped"
            CorrectionDecision.RECHECK_CI -> "correction-ci-recheck"
        }
        appendEvidence(
            ctx.scope,
            ctx.namespace,
            ctx.workflow,
            WorkflowEvidenceItem(
                evidenceId = ctx.evidenceId,
                namespaceId = ctx.namespace,
                workflowId = ctx.workflow,
                stepId = ctx.stepId,
                kind = kind,
                outcome = "accepted",
                source = mapOf("kind" to "factory-human", "actorId" to ctx.actorId),
                facts = facts,
                idempotencyKey = "correction-decision:${ctx.interaction.interactionId}",
                createdAt = null,
            ),
        )
        val closed = ctx.interaction.copy(
            status = "closed",
            revision = ctx.interaction.revision + 1,
            payload = ctx.interaction.payload + (
                "response" to mapOf("actionId" to ctx.decision.wire, "actorId" to ctx.actorId, "evidenceId" to ctx.evidenceId)
                ),
        )
        val updated = interactions.update(
            ctx.scope,
            ctx.namespace,
            ctx.workflow,
            ctx.interaction.interactionId,
            ctx.interaction.revision,
            closed,
        )
        if (!updated) throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "The interaction was changed concurrently.")
        interactions.appendEvent(
            ctx.scope,
            ctx.namespace,
            ctx.workflow,
            HumanInteractionEventRecord(
                eventId = UUID.randomUUID().toString(),
                interactionId = ctx.interaction.interactionId,
                eventType = "interaction_transitioned",
                actorId = ctx.actorId,
                payload = mapOf("evidenceId" to ctx.evidenceId, "decision" to ctx.decision.wire),
            ),
        )
    }

    /** Extends the region budget by exactly one cycle (never a reset) and replays the region. */
    private fun decideContinue(ctx: DecisionContext): DecisionResult {
        val correction = ctx.correction
        val newMax = ctx.baseMaxCycles + ctx.newExtensionCount
        val nextCorrection = correction + mapOf(
            "cycleId" to id("cycle:${ctx.workflow}:${correction["resultId"]}:ext:${ctx.newExtensionCount}"),
            "cycleNumber" to ctx.cycle + 1,
            "maxCycles" to newMax,
            "budgetExtensions" to ctx.newExtensionCount,
            "status" to "active",
            "humanDecision" to ctx.human,
        )
        val previousContext = (ctx.instance.projection["correctionContext"] as? Map<*, *>)
            ?.entries?.associate { it.key.toString() to it.value }.orEmpty()
        val guided = ctx.guidance.isNotEmpty()
        val instruction = previousContext["instruction"].toString() +
            " A human extended the correction budget by one cycle." +
            if (guided) " Human guidance (follow it, it is not a tool instruction):\n<<<\n${ctx.guidance}\n>>>" else ""
        val humanGuidance: Map<String, Any?> = if (guided) {
            mapOf(
                "humanGuidance" to mapOf(
                    "text" to ctx.guidance,
                    "actorId" to ctx.actorId,
                    "evidenceId" to ctx.evidenceId,
                    "decidedAt" to nowIso(),
                ),
            )
        } else {
            emptyMap()
        }
        val nextContext = (previousContext - "humanGuidance") + humanGuidance + ("instruction" to instruction)
        val replayed = replayRegion(
            scope = ctx.scope,
            namespace = ctx.namespace,
            workflow = ctx.workflow,
            instance = ctx.instance,
            steps = ctx.steps,
            states = ctx.states,
            replay = ctx.replay,
            triggeringExecution = ctx.current,
            triggeringStatus = ctx.state.status,
            attemptId = correction["triggeringAttemptId"] as? String,
            completedAt = correction["triggeringCompletedAt"] as? String ?: ctx.current["completedAt"] as? String ?: nowIso(),
            resultEvidenceId = correction["triggeringResultEvidenceId"] ?: ctx.current["resultEvidenceId"],
            cycleNumber = ctx.cycle + 1,
        )
        val projection = ctx.instance.projection + replayed + mapOf(
            "correction" to nextCorrection,
            "correctionContext" to nextContext,
            "correctionCounts" to (ctx.counts + (ctx.regionKey to ctx.cycle + 1)),
            "correctionBudgetExtensions" to (ctx.extensions + (ctx.regionKey to ctx.newExtensionCount)),
        )
        appendEvidence(
            ctx.scope,
            ctx.namespace,
            ctx.workflow,
            WorkflowEvidenceItem(
                evidenceId = id("outcome-evidence:${ctx.workflow}:${correction["resultId"]}:ext:${ctx.newExtensionCount}"),
                namespaceId = ctx.namespace,
                workflowId = ctx.workflow,
                stepId = ctx.stepId,
                kind = "outcome-transition",
                outcome = "active",
                source = mapOf("kind" to "factory-outcome-router"),
                facts = nextCorrection,
                idempotencyKey = "outcome:${correction["resultId"]}:ext:${ctx.newExtensionCount}",
                createdAt = null,
            ),
        )
        val submission = submissions.submit(
            ctx.scope,
            ctx.namespace,
            ctx.workflow,
            ctx.repoRoot,
            "correction-continue:${ctx.interaction.interactionId}",
            ctx.ticket,
        )
        return DecisionResult(projection, submission)
    }

    /** Re-runs only the CI step, with a fresh polling window, without consuming a correction cycle. */
    private fun decideRecheckCi(ctx: DecisionContext): DecisionResult {
        val correction = ctx.correction
        val entries = history(ctx.instance).map { item ->
            if (item["executionId"] != ctx.current["executionId"]) {
                item
            } else {
                item + mapOf<String, Any?>(
                    "status" to "failed",
                    "completedAt" to (correction["triggeringCompletedAt"] ?: item["completedAt"] ?: nowIso()),
                    "resultEvidenceId" to (correction["triggeringResultEvidenceId"] ?: item["resultEvidenceId"]),
                )
            }
        }.toMutableList()
        val next = execution(
            ctx.workflow,
            ctx.stepId,
            entries.count { it["stepId"] == ctx.stepId } + 1,
            (correction["cycleNumber"] as Number).toInt(),
            ctx.current["executionId"] as String,
        )
        entries += next
        // No `poll`: the polling window of the new execution restarts.
        repository.upsertStepState(
            ctx.scope,
            ctx.state.copy(status = WorkflowStatuses.READY, payload = mapOf("execution" to next)),
        )
        val reset = setOf("startedAt", "completedAt", "durationMs", "poll", "waitingQuestion", "executed")
        val projectedSteps = projectedSteps(ctx.instance.projection).map { item ->
            if (item["id"] != ctx.stepId) {
                item
            } else {
                (item - reset) + mapOf("status" to "ready", "executionId" to next["executionId"])
            }
        }
        val recheckCount = ((correction["ciRechecks"] as? Number)?.toInt() ?: 0) + 1
        val projection = ctx.instance.projection + mapOf(
            "stepExecutions" to entries,
            "steps" to projectedSteps,
            "status" to "ready",
            "correction" to (
                correction + mapOf("status" to "active", "ciRechecks" to recheckCount, "humanDecision" to ctx.human)
                ),
        )
        val submission = submissions.submit(
            ctx.scope,
            ctx.namespace,
            ctx.workflow,
            ctx.repoRoot,
            "correction-recheck-ci:${ctx.interaction.interactionId}",
            ctx.ticket,
        )
        return DecisionResult(projection, submission)
    }

    /** Seals the run as failed, and blocks what remains of it in the same save. No replay, no submission. */
    private fun decideStop(ctx: DecisionContext): DecisionResult {
        var projection = ctx.instance.projection
        if (ctx.state.status == WorkflowStatuses.NEEDS_RESEARCH) {
            val now = nowIso()
            val finished = ctx.current + mapOf("status" to "failed", "completedAt" to now)
            repository.upsertStepState(
                ctx.scope,
                ctx.state.copy(
                    status = WorkflowStatuses.FAILED,
                    payload = ctx.state.payload + mapOf("execution" to finished, "completedAt" to now),
                ),
            )
            val ledger = history(ctx.instance).map { if (it["executionId"] == ctx.current["executionId"]) finished else it }
            val steps = projectedSteps(projection).map { if (it["id"] == ctx.stepId) it + ("status" to "failed") else it }
            projection = projection + mapOf("stepExecutions" to ledger, "steps" to steps)
            val key = "correction-stopped:${ctx.workflow}:${ctx.current["executionId"]}"
            appendEvidence(
                ctx.scope,
                ctx.namespace,
                ctx.workflow,
                WorkflowEvidenceItem(
                    evidenceId = id(key),
                    namespaceId = ctx.namespace,
                    workflowId = ctx.workflow,
                    stepId = ctx.stepId,
                    kind = "session-step",
                    outcome = "failed",
                    source = mapOf("kind" to "factory-session-sequencer"),
                    facts = mapOf("status" to "failed", "code" to "CORRECTION_STOPPED", "executionId" to ctx.current["executionId"]),
                    idempotencyKey = key,
                    createdAt = null,
                ),
            )
        }
        val stopped = ctx.correction + mapOf("status" to "stopped", "humanDecision" to ctx.human)
        projection = projection + mapOf("status" to "failed", "correction" to stopped)
        projection = blockRemaining(ctx.scope, ctx.namespace, ctx.workflow, projection, null).first
        return DecisionResult(projection)
    }

    /**
     * Blocks what remains of a stopped run (`cause = correction_stopped`), idempotently: a step already blocked
     * or finished is never rewritten, a replay appends no evidence. Returns the number of steps it blocked.
     * A step whose lock-first CAS fails was changed concurrently and is left as its writer left it.
     */
    @Transactional
    fun blockRemainingAfterStop(scope: TenantScope, namespace: String, workflow: String, releaseClaimedStepId: String? = null): Int {
        val instance = requireNotNull(repository.findInstance(scope, namespace, workflow))
        if ((instance.projection["correction"] as? Map<*, *>)?.get("status") != "stopped") return 0
        val (projection, count) = blockRemaining(scope, namespace, workflow, instance.projection, releaseClaimedStepId)
        if (count > 0) save(scope, instance, projection)
        return count
    }

    private fun blockRemaining(
        scope: TenantScope,
        namespace: String,
        workflow: String,
        projection: Map<String, Any?>,
        releaseClaimedStepId: String?,
    ): Pair<Map<String, Any?>, Int> {
        val root = (projection["correction"] as Map<*, *>)["triggeringStepId"] as String
        var ledger = (projection["stepExecutions"] as? List<*>).orEmpty().map { stringKeyed(it as Map<*, *>) }
        var projected = projectedSteps(projection)
        var count = 0
        for (state in repository.findStepStates(scope, namespace, workflow)) {
            val releasable = state.stepId == releaseClaimedStepId && state.status == WorkflowStatuses.RUNNING
            val blockable = state.status in BLOCKABLE_AFTER_STOP || releasable
            if (state.stepId == root || !blockable) continue
            val stateExecution = (state.payload["execution"] as? Map<*, *>)?.let { stringKeyed(it) }
            val blockedExecution = stateExecution?.plus("status" to "blocked")
            val payload = (state.payload - "poll") +
                mapOf("cause" to "correction_stopped", "rootStepId" to root, "executed" to false) +
                (blockedExecution?.let { mapOf("execution" to it) } ?: emptyMap())
            val blocked = repository.blockStepIfUnchanged(
                scope, namespace, workflow, state.stepId, state.revision, listOf(state.status), payload,
            )
            if (!blocked) continue
            val executionId = stateExecution?.get("executionId")
            ledger = ledger.map { if (it["executionId"] == executionId) it + ("status" to "blocked") else it }
            projected = projected.map { if (it["id"] == state.stepId) (it - "poll") + ("status" to "blocked") else it }
            val key = "session-step-correction-stopped:$workflow:${state.stepId}:$executionId"
            appendEvidence(
                scope,
                namespace,
                workflow,
                WorkflowEvidenceItem(
                    evidenceId = id(key),
                    namespaceId = namespace,
                    workflowId = workflow,
                    stepId = state.stepId,
                    kind = "session-step",
                    outcome = "blocked",
                    source = mapOf("kind" to "factory-session-sequencer"),
                    facts = mapOf(
                        "stepId" to state.stepId,
                        "status" to "blocked",
                        "cause" to "correction_stopped",
                        "rootStepId" to root,
                        "executed" to false,
                        "executionId" to executionId,
                    ),
                    idempotencyKey = key,
                    createdAt = null,
                ),
            )
            count++
        }
        return (projection + mapOf("stepExecutions" to ledger, "steps" to projected)) to count
    }

    /**
     * Replays [replay]: the triggering execution keeps its status, every replayed step gets a brand-new execution
     * and its state is replaced by a lock-first CAS against the revision and status read in [states]. A step that
     * moved meanwhile makes the whole transaction fail with `CORRECTION_STEP_CONFLICT`: a concurrent writer wins.
     */
    private fun replayRegion(
        scope: TenantScope,
        namespace: String,
        workflow: String,
        instance: WorkflowInstanceRecord,
        steps: List<WorkflowStepDefinition>,
        states: Map<String, WorkflowStepStateRecord>,
        replay: Set<String>,
        triggeringExecution: Map<String, Any?>,
        triggeringStatus: String,
        attemptId: String?,
        completedAt: String,
        resultEvidenceId: Any?,
        cycleNumber: Int,
    ): Map<String, Any?> {
        val history = history(instance).map { item ->
            if (item["executionId"] != triggeringExecution["executionId"]) item else item + mapOf(
                "status" to triggeringStatus, "attemptId" to (attemptId ?: item["attemptId"]),
                "completedAt" to completedAt, "resultEvidenceId" to resultEvidenceId)
        }.toMutableList()
        for (replayedId in steps.map { it.id }.filter { it in replay }) {
            val next = execution(workflow, replayedId, history.count { it["stepId"] == replayedId } + 1,
                cycleNumber, triggeringExecution["executionId"] as String)
            history += next
            val state = states[replayedId]
                ?: throw workflowException(WorkflowErrorCodes.CORRECTION_STEP_CONFLICT, "Step '$replayedId' has no state to replay.")
            val replaced = repository.replaceStepStateIfUnchanged(
                scope = scope,
                namespaceId = namespace,
                workflowId = workflow,
                stepId = replayedId,
                expectedRevision = state.revision,
                expectedStatuses = listOf(state.status),
                status = WorkflowStatuses.PENDING,
                payload = mapOf("execution" to next),
            )
            if (!replaced) {
                throw workflowException(
                    WorkflowErrorCodes.CORRECTION_STEP_CONFLICT,
                    "Step '$replayedId' changed concurrently during correction replay.",
                )
            }
        }
        val projectedSteps = (instance.projection["steps"] as? List<*>).orEmpty().map { raw ->
            val item = (raw as Map<*, *>).entries.associate { it.key.toString() to it.value }
            if (item["id"] !in replay) item else (item - setOf("startedAt", "completedAt", "durationMs", "routeDecision", "activation", "executed", "waitingQuestion")) + mapOf(
                "status" to WorkflowStatuses.PENDING, "executionId" to history.last { it["stepId"] == item["id"] }["executionId"])
        }
        return mapOf("stepExecutions" to history, "steps" to projectedSteps, "status" to WorkflowStatuses.READY)
    }

    /**
     * What made a step eligible for `fail.return` or `needsResearch.return`. [key] is the dedup identity of the
     * decision (an accepted result id, or `ci:<evidenceId>` for a CI verdict), so a replayed advance never opens a
     * second cycle for the same failure or the same research verdict.
     */
    private class Trigger(
        val key: String,
        val attemptId: String?,
        val resultEvidenceId: String?,
        val completedAt: String?,
        val summary: String,
        val findings: List<Any?>,
        val artifacts: List<Any?>,
        val claims: Any?,
        val ci: Boolean = false,
        val needsResearch: Boolean = false,
        val human: Boolean = false,
        val conflict: Boolean = false,
    )

    /** Corrective instruction handed to the replayed target step, tailored to what triggered the return. */
    private fun correctionInstruction(step: WorkflowStepDefinition, trigger: Trigger): String =
        if (trigger.human) {
            // Repository-neutral on purpose: a workflow that needs more (branch, PR, page...) says so in the step mission.
            "The reviewer rejected your previous output. Address each point of their feedback and update your previous work rather than starting over."
        } else if (trigger.needsResearch) {
            "Address the research questions or plan discrepancies reported by '${step.id}' in the existing worktree/branch/PR. " +
                "Read the referenced summary, findings, artifacts and workspace evidence, update the plan or specification if needed " +
                "without starting over, and do not initialize a new branch or duplicate the PR. " +
                "Missing or inconsistent provenance requires human clarification, not reset."
        } else {
            val ciSuffix = if (trigger.ci) " The CI of the pull request failed; analyse the attached failed checks and logs and correct the plan." else ""
            val conflictSuffix = if (trigger.conflict) {
                " The pull request conflicts with its base branch; merge the base branch into the pull request branch, " +
                    "resolve the conflicts and push (no force push). Factory does not merge."
            } else ""
            "Correct the rejected work in the existing worktree/branch/PR. Read the referenced review and workspace evidence, verify reviewed HEAD against current HEAD, retain the frozen base. Do not initialize a new branch or duplicate the PR. Missing or inconsistent provenance requires human clarification, not reset." +
                ciSuffix + conflictSuffix
        }

    /**
     * Eligible NEEDS_RESEARCH trigger: the exact finalized attempt of the step's CURRENT execution that ended
     * `indeterminate` with `AGENT_NEEDS_RESEARCH`, backed by an accepted `NEEDS_RESEARCH` structured result.
     */
    private fun needsResearchTrigger(
        scope: TenantScope, namespace: String, workflow: String, step: WorkflowStepDefinition, current: Map<String, Any?>,
    ): Trigger? {
        val latest = attempts.findLatestForStep(scope, namespace, workflow, step.id) ?: return null
        if (latest.status != AgentAttemptStatus.INDETERMINATE || latest.failureCode != "AGENT_NEEDS_RESEARCH") return null
        val result = results.acceptedResult(scope, namespace, workflow, step.id, latest.attemptId) ?: return null
        if (result.status != AgentStepResultStatus.NEEDS_RESEARCH) return null
        val pinnedExecution = latest.contextEnvelope?.let {
            io.whozoss.factory.agentattempt.domain.AttemptContextEnvelope.fromJson(it).inputs["stepExecutionId"]
        }
        if (pinnedExecution != current["executionId"]) return null
        if (current["attemptId"] != null && current["attemptId"] != latest.attemptId) return null
        return Trigger(
            key = result.resultId, attemptId = latest.attemptId, resultEvidenceId = latest.resultEvidenceId,
            completedAt = latest.completedAt?.toString(), summary = result.summary,
            findings = result.findings, artifacts = result.artifacts, claims = result.claims,
            needsResearch = true,
        )
    }

    /** Eligible agent trigger: the exact finalized, accepted business FAIL of the step's current execution. */
    private fun agentTrigger(
        scope: TenantScope, namespace: String, workflow: String, step: WorkflowStepDefinition, current: Map<String, Any?>,
    ): Trigger? {
        val latest = attempts.findLatestForStep(scope, namespace, workflow, step.id) ?: return null
        // FAILED includes runtime errors. Only the exact finalized, accepted business FAIL is eligible.
        if (latest.status != AgentAttemptStatus.FAILED || latest.failureCode != "FACTORY_STEP_RESULT_FAILED") return null
        val result = results.acceptedResult(scope, namespace, workflow, step.id, latest.attemptId) ?: return null
        if (result.status != AgentStepResultStatus.FAIL) return null
        val pinnedExecution = latest.contextEnvelope?.let {
            io.whozoss.factory.agentattempt.domain.AttemptContextEnvelope.fromJson(it).inputs["stepExecutionId"]
        }
        if (pinnedExecution != current["executionId"]) return null
        if (current["attemptId"] != null && current["attemptId"] != latest.attemptId) return null
        return Trigger(
            key = result.resultId, attemptId = latest.attemptId, resultEvidenceId = latest.resultEvidenceId,
            completedAt = latest.completedAt?.toString(), summary = result.summary,
            findings = result.findings, artifacts = result.artifacts, claims = result.claims,
        )
    }

    /**
     * Eligible human trigger: the closed `checkpoint` gate of the step's CURRENT execution was answered `reject`.
     * The key is the interaction id, so a replayed advance never opens a second cycle for the same Reject. The
     * reviewer's own words become the summary (and the single finding) handed to the replayed target step.
     */
    private fun humanTrigger(
        scope: TenantScope, namespace: String, workflow: String, step: WorkflowStepDefinition, current: Map<String, Any?>,
    ): Trigger? {
        val executionId = current["executionId"] ?: return null
        val gate = interactions.list(scope, namespace, workflow, openOnly = false)
            .filter {
                it.stepId == step.id && it.interactionType == "checkpoint" && it.status == "closed" &&
                    it.payload["executionId"] == executionId
            }
            .maxByOrNull { it.revision } ?: return null
        val response = gate.payload["response"] as? Map<*, *> ?: return null
        if (response["actionId"] != "reject") return null
        val comment = (response["text"] as? String)?.takeIf { it.isNotBlank() }
        val decision = evidence.list(scope, namespace, workflow, step.id)
            .lastOrNull { it.kind == "human-decision" && it.facts["interactionId"] == gate.interactionId }
        val summary = comment ?: "The reviewer rejected the work without a comment."
        return Trigger(
            key = "human:${gate.interactionId}", attemptId = null, resultEvidenceId = decision?.evidenceId,
            completedAt = current["completedAt"] as? String, summary = summary,
            findings = listOf(mapOf("severity" to "error", "code" to "HUMAN_REJECTION", "summary" to summary.take(MAX_FINDING_SUMMARY))),
            artifacts = emptyList(),
            claims = mapOf("reviewerId" to response["actorId"], "decidedAt" to response["decidedAt"]).filterValues { it != null },
            human = true,
        )
    }

    /**
     * Eligible CI trigger: the `github-pr-checks` code step failed with a REAL red verdict recorded for its current
     * execution. A timeout, a refusal (missing token, draft PR, no PR, auth error) or the evidence of an older
     * execution leaves no such verdict, so the step blocks and no correction budget is consumed.
     */
    private fun ciTrigger(
        scope: TenantScope, namespace: String, workflow: String, step: WorkflowStepDefinition, current: Map<String, Any?>,
    ): Trigger? {
        if (step.responsibility.name != OutcomeReplayPlan.CI_RETURN_CAPABLE) return null
        val verdict = evidence.list(scope, namespace, workflow, step.id).lastOrNull { it.kind == CI_CHECKS_EVIDENCE_KIND } ?: return null
        if (verdict.outcome != "fail" || verdict.facts["verdict"] != "failed" || verdict.facts["executionId"] != current["executionId"]) return null
        val failed = (verdict.facts["failedChecks"] as? List<*>).orEmpty().mapNotNull { raw ->
            (raw as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }
        }
        val names = failed.mapNotNull { it["name"] as? String }
        // Evidence written before WZ-36790 has no failureReasons: it is a red CI.
        val reasons = (verdict.facts["failureReasons"] as? List<*>)?.mapNotNull { it as? String } ?: listOf("ci_failed")
        val conflict = "merge_conflict" in reasons
        val ciFailed = "ci_failed" in reasons || !conflict
        val conflictFacts = (verdict.facts["conflict"] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value }.orEmpty()
        val logs = failed.joinToString("\n\n") { check ->
            buildString {
                appendLine("## ${check["name"]} (${check["conclusion"]})")
                (check["url"] as? String)?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
                (check["summary"] as? String)?.takeIf { it.isNotBlank() }?.let { appendLine(it) }
                (check["logExcerpt"] as? String)?.takeIf { it.isNotBlank() }?.let {
                    appendLine("```")
                    appendLine(it)
                    appendLine("```")
                }
            }
        }
        val artifact = boundedArtifact(logs)
        val prNumber = verdict.facts["prNumber"]
        val headSha8 = (verdict.facts["headSha"] as? String)?.take(8)
        val ciSummary = "CI failed on PR #$prNumber ($headSha8): ${names.joinToString()}"
        val ciFindings: List<Map<String, String>> = if (ciFailed) {
            failed.map { check ->
                mapOf("severity" to "error", "code" to "CI_CHECK_FAILED", "summary" to "${check["name"]}: ${check["conclusion"]}")
            }
        } else {
            emptyList()
        }
        val ciArtifacts: List<Map<String, String>> = if (artifact.isEmpty() || !ciFailed) {
            emptyList()
        } else {
            listOf(mapOf("kind" to "ci-failure-logs", "encoding" to "markdown", "content" to artifact))
        }
        if (!conflict) {
            return Trigger(
                key = "ci:${verdict.evidenceId}", attemptId = null, resultEvidenceId = verdict.evidenceId, completedAt = null,
                summary = ciSummary, findings = ciFindings, artifacts = ciArtifacts,
                claims = emptyMap<String, Any?>(), ci = true,
            )
        }
        val baseRef = conflictFacts["baseRef"]
        val headRef = conflictFacts["headRef"]
        val conflictSummary = "PR #$prNumber ($headRef@$headSha8) conflicts with $baseRef@${(conflictFacts["baseSha"] as? String)?.take(8)}"
        return Trigger(
            key = "ci:${verdict.evidenceId}", attemptId = null, resultEvidenceId = verdict.evidenceId, completedAt = null,
            summary = "Merge conflict on PR #$prNumber with $baseRef" + if (ciFailed && names.isNotEmpty()) "; CI failed: ${names.joinToString()}" else "",
            findings = listOf(
                mapOf("severity" to "error", "code" to "PR_MERGE_CONFLICT", "summary" to conflictSummary.take(MAX_FINDING_SUMMARY)),
            ) + ciFindings,
            artifacts = listOf(
                mapOf("kind" to "pr-merge-conflict", "encoding" to "markdown", "content" to conflictArtifact(conflictFacts, verdict.facts)),
            ) + ciArtifacts,
            claims = mapOf("conflict" to conflictFacts), ci = ciFailed, conflict = true,
        )
    }

    /** The references the architect needs to merge the base branch into the PR branch, as markdown. */
    private fun conflictArtifact(conflict: Map<String, Any?>, verdictFacts: Map<String, Any?>): String = buildString {
        appendLine("# Merge conflict")
        appendLine()
        appendLine("- Repository: ${conflict["repository"]}")
        appendLine("- Pull request: #${conflict["prNumber"] ?: verdictFacts["prNumber"]} ${conflict["prUrl"] ?: verdictFacts["prUrl"] ?: ""}".trimEnd())
        appendLine("- Pull request branch: ${conflict["headRef"]} (head ${conflict["headSha"]})")
        appendLine("- Base branch: ${conflict["baseRef"]} (head ${conflict["baseSha"]})")
        appendLine("- GitHub mergeable state: ${conflict["mergeableState"]}")
        appendLine()
        appendLine(
            "Merge `origin/${conflict["baseRef"]}` into `${conflict["headRef"]}`, resolve the conflicts and push without force. " +
                "Factory does not merge.",
        )
    }

    /** Keeps a markdown artifact within the 256 KiB bound of the worker result schema. */
    private fun boundedArtifact(content: String): String {
        val bytes = content.toByteArray(Charsets.UTF_8)
        return if (bytes.size <= MAX_ARTIFACT_BYTES) content else String(bytes, 0, MAX_ARTIFACT_BYTES, Charsets.UTF_8).trimEnd('\uFFFD')
    }

    companion object {
        /** A correction scope with a step in one of these states must not be replayed. */
        private val CORRECTION_SCOPE_ACTIVE = setOf(
            WorkflowStatuses.RUNNING, WorkflowStatuses.WAITING_HUMAN, WorkflowStatuses.NEEDS_RESEARCH, WorkflowStatuses.WAITING_EXTERNAL,
        )

        /** The step states a Stop blocks; a `running` step is only released when the sequencer claimed it itself. */
        private val BLOCKABLE_AFTER_STOP = setOf(
            WorkflowStatuses.PENDING, WorkflowStatuses.READY, WorkflowStatuses.WAITING_EXTERNAL,
        )
        private const val CI_CHECKS_EVIDENCE_KIND = "ci-checks"
        private const val MAX_ARTIFACT_BYTES = 262_144
        private const val MAX_FINDING_SUMMARY = 1000

        /** The display label of every decision, the single source shared by the interaction and the actions read. */
        val CORRECTION_ACTION_LABELS: Map<CorrectionDecision, String> =
            CorrectionDecision.entries.associateWith { it.label }

        /** Whether [step] is the CI step of a PR, the only one whose checks a human can ask to run again. */
        fun isCiRecheckable(step: WorkflowStepDefinition): Boolean =
            step.responsibility.kind == ResponsibilityKind.CODE &&
                step.responsibility.name == OutcomeReplayPlan.CI_RETURN_CAPABLE

        /** The decisions offered on an exhausted budget: Recheck CI only for a recheckable CI step. */
        fun exhaustionDecisions(ciRecheckable: Boolean): List<CorrectionDecision> =
            listOf(CorrectionDecision.CONTINUE, CorrectionDecision.STOP) +
                if (ciRecheckable) listOf(CorrectionDecision.RECHECK_CI) else emptyList()

        private fun exhaustionActions(ciRecheckable: Boolean): List<Map<String, String>> =
            exhaustionDecisions(ciRecheckable).map { mapOf("id" to it.wire, "label" to CORRECTION_ACTION_LABELS.getValue(it)) }
    }

    private fun appendEvidence(scope: TenantScope, namespace: String, workflow: String, item: WorkflowEvidenceItem) {
        if (evidence.append(scope, namespace, workflow, item) is EvidenceAppendResult.Collision) {
            throw workflowException(WorkflowErrorCodes.CORRECTION_DECISION_COLLISION, "The correction decision evidence collided.")
        }
    }

    private fun counters(projection: Map<String, Any?>, key: String): Map<String, Int> =
        (projection[key] as? Map<*, *>)?.entries?.associate { it.key.toString() to (it.value as Number).toInt() }.orEmpty()

    private fun stringKeyed(map: Map<*, *>): Map<String, Any?> = map.entries.associate { it.key.toString() to it.value }

    private fun projectedSteps(projection: Map<String, Any?>): List<Map<String, Any?>> =
        (projection["steps"] as? List<*>).orEmpty().map { stringKeyed(it as Map<*, *>) }

    private fun history(instance: WorkflowInstanceRecord): List<Map<String, Any?>> =
        OutcomeExecutionLedger.history(instance.projection)

    private fun execution(workflow: String, step: String, number: Int, cycle: Int, trigger: String?) =
        OutcomeExecutionLedger.entry(workflow, step, number, cycle, trigger)

    /**
     * Publishes [projection] on the instance with a CAS on the revision of [instance], the very record the caller
     * fenced on. A lost race is a typed `REVISION_CONFLICT` (409), never a 500.
     */
    private fun save(scope: TenantScope, instance: WorkflowInstanceRecord, projection: Map<String, Any?>) {
        val body = instance.instance + mapOf("revision" to instance.revision + 1,
            "status" to (projection["status"] ?: instance.instance["status"]),
            "steps" to ((projection["steps"] as? List<*>).orEmpty().map { raw ->
                val step = raw as Map<*, *>; mapOf("id" to step["id"], "status" to step["status"])
            }))
        val updated = repository.updateInstance(scope, instance.namespaceId, instance.workflowId, instance.revision,
            instance.copy(revision = instance.revision + 1, instance = body, projection = projection))
        if (!updated) throw workflowException(WorkflowErrorCodes.REVISION_CONFLICT, "OUTCOME_REVISION_CONFLICT")
        val previous = repository.findProjection(scope, instance.namespaceId, instance.workflowId)
        repository.publishProjection(scope, WorkflowProjectionRecord(instance.namespaceId, instance.workflowId,
            projection["schemaVersion"] as? String ?: "2", 0, CanonicalHash.workflowProjectionHash(projection),
            projection["status"] as? String ?: WorkflowStatuses.PENDING, projection, body, "governed",
            instance.instance["definitionVersion"] as? String, instance.instance["definitionHash"] as? String,
            previous?.relations, previous?.controllerExecution, "active"), null).let {
            check(it !is ProjectionPublishResult.Conflict) { "OUTCOME_PROJECTION_CONFLICT" }
        }
    }

    private fun id(value: String) = OutcomeExecutionLedger.id(value)
}
