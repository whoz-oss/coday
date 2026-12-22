package io.whozoss.factory.adapter.agentos

import java.util.concurrent.ConcurrentHashMap
import mu.KotlinLogging
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.web.client.HttpClientErrorException
import org.springframework.web.client.RestClient
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException

/** Thrown by [AgentOsExecutionAdapter.startTurn] when the case is not quiescent. */
class AgentOsCaseBusyException(caseId: String, status: String) : RuntimeException(
    "Case $caseId is in status $status; posting now would be silently abandoned.",
)

/**
 * Default Spring implementation of the AgentOS execution boundary.
 *
 * REST calls (`/api/cases`, `/api/cases/{id}/messages`,
 * `/api/case-events/by-parentId/{id}`, `/api/cases/{id}/kill`) mirror the
 * proven shapes of `HttpAgentOsProxyClient`; the trusted external identity is
 * propagated through `X-External-User-Id`. SSE streaming uses the JDK
 * `HttpClient` through [AgentOsSseClient].
 *
 * Idempotency: a boundary record keyed by `attemptId` remembers the case it
 * created; a repeated [createOrRecoverExecution] with the same `attemptId`
 * recovers instead of re-creating. Phase-1 the record is process-local —
 * losing it fails safe (a new case is created) and never produces a verdict
 * by silence.
 *
 * Per-turn baseline: [startTurn] captures the durable high-water mark of the
 * case **before** posting the turn, so the replayed history of a reused case
 * (an old `IDLE`, an old `AgentFinishedEvent`) is fenced out of the new
 * turn's observation and reconciliation — a previous turn can never close the
 * current one prematurely. Multi-turn safe: every turn captures its own
 * baseline, keyed by `(caseId, attemptId)`.
 *
 * Active-case tracking: every created/recovered case is registered in the
 * [ActiveCaseRegistry] (enumerable, process-wide) so the graceful shutdown
 * can interrupt/kill each of them — see [AgentOsCaseShutdownHook].
 */
class DefaultAgentOsExecutionAdapter(
    builder: RestClient.Builder,
    private val baseUrl: String,
    private val sseClientFactory: (baseUrl: String) -> AgentOsSseClient = { AgentOsSseClient(it) },
    private val checkpointStore: HighWaterMarkStore = HighWaterMarkStore(),
    private val registry: ActiveCaseRegistry = ActiveCaseRegistry(),
    private val modelObserver: AttemptModelObserver? = null,
) : AgentOsExecutionAdapter {

    private val logger = KotlinLogging.logger {}

    private val client: RestClient = builder.baseUrl(baseUrl).build()

    /** attemptId → the execution it created (idempotency record). */
    private val executions = ConcurrentHashMap<String, ExecutionRecord>()

    /** caseId → caller-initiated interruption reason (intent for verdict mapping). */
    private val interruptReasons = ConcurrentHashMap<String, String>()

    /** Cases whose local observation a user Stop abandoned (see [abandonObservation]). */
    private val abandonedObservations: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private data class ExecutionRecord(
        val caseId: String,
        val namespaceId: String?,
        val parentCaseId: String? = null,
        val externalUserId: String?,
        val capabilityToken: String?,
        val agentName: String? = null,
        val runtimeId: String? = null,
        val environmentRef: String? = null,
        val environmentRevision: Int? = null,
        val scope: io.whozoss.factory.persistence.TenantScope? = null,
    ) {
        fun toBinding(attemptId: String): TrustedCaseBinding = TrustedCaseBinding(
            caseId = caseId,
            namespaceId = namespaceId,
            parentCaseId = parentCaseId,
            attemptId = attemptId,
            runtimeId = runtimeId,
            capabilityToken = capabilityToken,
            agentName = agentName,
            environmentRef = environmentRef,
            environmentRevision = environmentRevision,
            externalUserId = externalUserId,
            scope = scope,
        )
    }

    /** Tenant of a turn: its own, else the one recorded when the attempt's case was bound. */
    private fun scopeOf(turn: TurnToken): io.whozoss.factory.persistence.TenantScope? =
        turn.scope ?: executions[turn.attemptId]?.scope

    private fun namespaceOf(turn: TurnToken): String? = executions[turn.attemptId]?.namespaceId

    private fun observeModel(turn: TurnToken, events: List<CaseEventView>) {
        val scope = scopeOf(turn) ?: return
        modelObserver?.observe(scope, namespaceOf(turn), turn.caseId, turn.attemptId, events)
    }

    private fun modelBaseline(turn: TurnToken): HighWaterMark? {
        val scope = scopeOf(turn) ?: return null
        return modelObserver?.baseline(scope, namespaceOf(turn), turn.caseId, turn.attemptId)
    }

    // ---- AgentRuntimeAdapter contract (binding/token based) ----

    override fun createOrRecoverExecution(binding: TrustedCaseBinding, workflowId: String, stepId: String): CaseHandle {
        // Hot path: this process already bound the attempt (idempotent by attemptId).
        executions[binding.attemptId]?.let {
            registry.register(it.toBinding(binding.attemptId))
            return CaseHandle(it.caseId, it.namespaceId, recovered = true)
        }
        // Cold cache: this process restarted or lost its in-memory record. The
        // deterministic caseId may already exist remotely in AgentOS; adopt it
        // when it belongs to the same case family instead of creating a
        // duplicate. A family mismatch is refused, never silently re-created.
        adoptRemoteCaseIfCompatible(binding)?.let { return it }
        val body = LinkedHashMap<String, Any?>()
        body["namespaceId"] = binding.namespaceId
        binding.title?.takeIf { it.isNotBlank() }?.let { body["title"] = it }
        body["id"] = binding.caseId
        if (!binding.parentCaseId.isNullOrBlank()) body["parentCaseId"] = binding.parentCaseId
        // Optional model override: sent only when declared, so a step without one posts exactly the historical body.
        if (!binding.modelName.isNullOrBlank()) body["modelName"] = binding.modelName
        // Always explicit (AgentOS defaults to true). False unless the step opted in: Factory follows the events of
        // this case only, a delegated sub-case would be work out of its sight.
        body["delegation"] = binding.delegation
        val spec = client.post()
            .uri("/api/cases")
            .contentType(MediaType.APPLICATION_JSON)
            .body(body)
        if (!binding.externalUserId.isNullOrBlank()) spec.header("X-External-User-Id", binding.externalUserId)
        val response = try {
            spec.retrieve().body(object : ParameterizedTypeReference<Map<String, Any?>>() {})
        } catch (conflict: HttpClientErrorException.Conflict) {
            // A concurrent creator won the race on this deterministic caseId.
            // Re-read it and adopt it when compatible — never duplicate, never
            // change the case id.
            return adoptRemoteCaseIfCompatible(binding)
                ?: throw IllegalStateException(
                    "AgentOS reports case ${binding.caseId} already exists but it could not be adopted by this binding",
                    conflict,
                )
        }
        val resolvedCaseId = (response?.get("id") as? String) ?: binding.caseId
        val record = ExecutionRecord(
            caseId = resolvedCaseId,
            namespaceId = binding.namespaceId,
            parentCaseId = binding.parentCaseId,
            externalUserId = binding.externalUserId,
            capabilityToken = binding.capabilityToken,
            agentName = binding.agentName,
            runtimeId = binding.runtimeId,
            environmentRef = binding.environmentRef,
            environmentRevision = binding.environmentRevision,
            scope = binding.scope,
        )
        val raced = executions.putIfAbsent(binding.attemptId, record)
        val effective = raced ?: record
        registry.register(effective.toBinding(binding.attemptId))
        return if (raced != null) {
            CaseHandle(raced.caseId, raced.namespaceId, recovered = true)
        } else {
            CaseHandle(resolvedCaseId, binding.namespaceId, recovered = false)
        }
    }

    /**
     * Cold-cache reconciliation: `GET /api/cases/{caseId}` and adopt the remote
     * case when it is compatible with the requested binding.
     *
     * @return the recovered [CaseHandle] when the remote case exists and is
     *   compatible, or `null` when no remote case exists (404) so the caller
     *   proceeds to creation.
     * @throws IllegalStateException when a remote case exists but belongs to a
     *   different namespace or case family: adoption is refused and the case id
     *   is never duplicated or changed.
     */
    private fun adoptRemoteCaseIfCompatible(binding: TrustedCaseBinding): CaseHandle? {
        if (binding.caseId.isBlank()) return null
        val remote = getRemoteCase(binding.caseId, binding.externalUserId) ?: return null
        val remoteNamespaceId = remote["namespaceId"] as? String
        val remoteParentId = (remote["parentCaseId"] as? String) ?: (remote["parentId"] as? String)
        val namespaceMatches = binding.namespaceId.isNullOrBlank() ||
            remoteNamespaceId.isNullOrBlank() ||
            binding.namespaceId == remoteNamespaceId
        val parentMatches = binding.parentCaseId.normalizedCaseId() == remoteParentId.normalizedCaseId()
        if (!namespaceMatches || !parentMatches) {
            throw IllegalStateException(
                "Case ${binding.caseId} exists in AgentOS but is not adoptable by this binding: " +
                    "namespaceId expected=${binding.namespaceId} actual=$remoteNamespaceId, " +
                    "parentCaseId expected=${binding.parentCaseId} actual=$remoteParentId",
            )
        }
        val record = ExecutionRecord(
            caseId = binding.caseId,
            namespaceId = remoteNamespaceId ?: binding.namespaceId,
            parentCaseId = remoteParentId ?: binding.parentCaseId,
            externalUserId = binding.externalUserId,
            capabilityToken = binding.capabilityToken,
            agentName = binding.agentName,
            runtimeId = binding.runtimeId,
            environmentRef = binding.environmentRef,
            environmentRevision = binding.environmentRevision,
            scope = binding.scope,
        )
        executions[binding.attemptId] = record
        registry.register(record.toBinding(binding.attemptId))
        renameIfFactoryTitled(binding, remote)
        logger.info { "Recovered existing AgentOS case ${binding.caseId} for attempt ${binding.attemptId} (cold cache)" }
        return CaseHandle(binding.caseId, record.namespaceId, recovered = true)
    }

    /**
     * Best-effort rename of a reused sub-case to the title of its new attempt (`<step>` then `<step> #N`).
     *
     * Only a sub-case (non-blank parent) carrying a [TrustedCaseBinding.stepTitleBase] is concerned, and only when
     * its current title is exactly the base or `<base> #<digits>`: a title changed by hand, or any other title, is
     * never touched. A failure is logged and never fails nor delays the turn; only a thread interruption propagates.
     */
    private fun renameIfFactoryTitled(binding: TrustedCaseBinding, remote: Map<String, Any?>) {
        val base = binding.stepTitleBase?.takeIf { it.isNotBlank() } ?: return
        val target = binding.title?.takeIf { it.isNotBlank() } ?: return
        if (binding.parentCaseId.isNullOrBlank()) return
        val current = remote["title"] as? String ?: return
        val factoryTitled = current == base || Regex("^" + Regex.escape(base) + " #\\d+$").matches(current)
        if (!factoryTitled || current == target) return
        try {
            val spec = client.put()
                .uri("/api/cases/${binding.caseId}")
                .contentType(MediaType.APPLICATION_JSON)
                .body(
                    mapOf(
                        "namespaceId" to ((remote["namespaceId"] as? String)?.takeIf { it.isNotBlank() } ?: binding.namespaceId),
                        "title" to target,
                    ),
                )
            if (!binding.externalUserId.isNullOrBlank()) spec.header("X-External-User-Id", binding.externalUserId)
            spec.retrieve().toBodilessEntity()
        } catch (e: Exception) {
            if (isThreadInterruption(e)) {
                Thread.currentThread().interrupt()
                throw e
            }
            logger.warn { "AgentOS rename of case ${binding.caseId} to a new attempt title failed (${describeFailure(e)})" }
            logger.debug(e) { "AgentOS rename of case ${binding.caseId} failed" }
        }
    }

    /** `GET /api/cases/{caseId}`; `null` when AgentOS reports the case does not exist (404). */
    private fun getRemoteCase(caseId: String, externalUserId: String?): Map<String, Any?>? {
        val spec = client.get().uri("/api/cases/$caseId")
        if (!externalUserId.isNullOrBlank()) spec.header("X-External-User-Id", externalUserId)
        return try {
            spec.retrieve().body(object : ParameterizedTypeReference<Map<String, Any?>>() {})
        } catch (_: HttpClientErrorException.NotFound) {
            null
        }
    }

    private fun String?.normalizedCaseId(): String? = this?.takeIf { it.isNotBlank() }

    override fun startTurn(binding: TrustedCaseBinding, persona: String, brief: String): TurnToken {
        val caseId = binding.caseId
        // Baseline FIRST: the durable high-water mark of everything the case
        // already did (older turns of a reused case) is captured BEFORE the
        // turn is posted, so no pre-existing IDLE/AgentFinishedEvent can ever
        // close this new turn prematurely.
        val durable = listEvents(caseId, binding.externalUserId)
            .filter { it.caseId == caseId && !it.isTransient() }
        val lastStatus = durable.lastOrNull { it.type == CaseEventView.CASE_STATUS_EVENT }?.status
        if (lastStatus != null && lastStatus !in CaseEventView.QUIESCENT_STATUSES) {
            throw AgentOsCaseBusyException(caseId, lastStatus)
        }
        val baseline = EventCheckpoint.baselineOf(durable)
        // Tenant-scoped and durable BEFORE dispatch: without a scope (legacy entry point) no attribution is kept.
        binding.scope?.let { scope ->
            modelObserver?.captureBaseline(scope, binding.namespaceId, caseId, binding.attemptId, baseline)
        }
        checkpointStore.setBaseline(caseId, binding.attemptId, baseline)
        registry.markBaseline(caseId, baseline)
        // A new turn starts a new observation: an abandonment requested for a previous turn of this case must not carry over.
        abandonedObservations.remove(caseId)
        val spec = client.post()
            .uri("/api/cases/$caseId/messages")
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("content" to "@$persona $brief"))
        if (!binding.externalUserId.isNullOrBlank()) spec.header("X-External-User-Id", binding.externalUserId)
        spec.retrieve().toBodilessEntity()
        registry.markState(caseId, ActiveCaseState.RUNNING)
        return TurnToken(caseId, binding.attemptId, baseline, binding.scope)
    }

    override fun observeTurn(
        turn: TurnToken,
        timeoutMs: Long,
        onIntermediateVerdict: (AgentOsExecutionVerdict.WaitingHuman) -> Unit,
        onAnswerObserved: (CaseEventView) -> Unit,
        onPauseResumed: (CaseEventView) -> Unit,
    ): AgentOsExecutionVerdict {
        val caseId = turn.caseId
        val record = executions[turn.attemptId] ?: executions.values.firstOrNull { it.caseId == caseId }
        val baseline = checkpointStore.baseline(caseId, turn.attemptId)
            ?: modelBaseline(turn) ?: turn.baseline
        val checkpoint = checkpointStore.checkpointWithBaseline(caseId, turn.attemptId, baseline)
        val verdict = sseClientFactory(baseUrl).observe(
            caseId = caseId,
            timeoutMs = timeoutMs,
            externalUserId = record?.externalUserId,
            checkpoint = checkpoint,
            context = contextFor(caseId),
            reconcile = { reconcileSnapshot(caseId, record?.externalUserId, baseline.takeIf { it.isPositioned() }) },
            abandoned = { abandonedObservations.contains(caseId) },
            onEvent = { event -> observeModel(turn, listOf(event)) },
            onIntermediateVerdict = onIntermediateVerdict,
            onAnswerObserved = onAnswerObserved,
            onPauseResumed = onPauseResumed,
        )
        when (verdict) {
            is AgentOsExecutionVerdict.WaitingHuman -> registry.markState(caseId, ActiveCaseState.WAITING_HUMAN)
            // Undecided is not an end: the case stays tracked for
            // reconciliation/escalation and the graceful shutdown.
            is AgentOsExecutionVerdict.Indeterminate -> Unit
            else -> registry.markState(caseId, ActiveCaseState.TERMINATED)
        }
        return verdict
    }

    override fun reconcile(turn: TurnToken): AgentOsExecutionVerdict {
        val caseId = turn.caseId
        val record = executions[turn.attemptId] ?: executions.values.firstOrNull { it.caseId == caseId }
        val baseline = checkpointStore.baseline(caseId, turn.attemptId)
            ?: modelBaseline(turn)
            ?: turn.baseline.takeIf { it.isPositioned() }
            ?: checkpointStore.latestBaseline(caseId)
        val result = try {
            reconcileSnapshot(caseId, record?.externalUserId, baseline?.takeIf { it.isPositioned() })
        } catch (e: Exception) {
            // An unreachable runtime makes the case state unknowable: the
            // verdict stays honestly indeterminate — never Succeeded, never a
            // failure proof, never a conclusion from silence.
            logger.warn(e) { "AgentOS runtime unreachable while reconciling case $caseId" }
            return AgentOsExecutionVerdict.Indeterminate(
                VerdictDeriver.RUNTIME_UNREACHABLE,
                mapOf("caseId" to caseId, "cause" to (e.message ?: e.javaClass.simpleName)),
            )
        }
        observeModel(turn, result.events)
        return result.verdict ?: AgentOsExecutionVerdict.Indeterminate(
            VerdictDeriver.NOT_QUIESCENT,
            mapOf(
                "caseId" to caseId,
                "caseStatus" to result.events
                    .lastOrNull { it.type == CaseEventView.CASE_STATUS_EVENT }
                    ?.status,
            ),
        )
    }

    override fun observeTurnResult(
        turn: TurnToken,
        timeoutMs: Long,
        onIntermediateVerdict: (AgentOsExecutionVerdict.WaitingHuman) -> Unit,
        onAnswerObserved: (CaseEventView) -> Unit,
        onPauseResumed: (CaseEventView) -> Unit,
    ): AgentOsObservationResult {
        val verdict = observeTurn(turn, timeoutMs, onIntermediateVerdict, onAnswerObserved, onPauseResumed)
        val baseline = checkpointStore.baseline(turn.caseId, turn.attemptId)
            ?: modelBaseline(turn) ?: turn.baseline
        // Only the AgentOS history read is tolerated: a transport failure keeps the observed verdict without proof.
        // An interruption is never swallowed, and a persistence failure of the model observer propagates as before.
        val events = try {
            persistedEvents(turn.caseId)
        } catch (e: RestClientException) {
            if (isThreadInterruption(e)) {
                Thread.currentThread().interrupt()
                throw e
            }
            logger.warn {
                "AgentOS history unavailable after observing case ${turn.caseId} (${describeFailure(e)}); " +
                    "keeping the observed verdict without runtime proof"
            }
            return AgentOsObservationResult(verdict, null)
        }
        observeModel(turn, events)
        val derived = VerdictDeriver.deriveWithProof(events, contextFor(turn.caseId), turn.attemptId, baseline)
        return AgentOsObservationResult(verdict, derived.runtimeProof)
    }

    override fun persistedTurnEvents(turn: TurnToken): List<CaseEventView>? {
        // An explicitly captured empty baseline (fresh case) means every durable event of the case belongs to the
        // turn, as in VerdictDeriver.deriveWithProof. An unbaselined token is never taken as proof of an empty case:
        // only the store and the persisted attempt can attest it, otherwise the turn cannot be scoped (null).
        val baseline = checkpointStore.baseline(turn.caseId, turn.attemptId)
            ?: modelBaseline(turn)
            ?: turn.baseline.takeIf { it.isPositioned() }
            ?: return null
        val record = executions[turn.attemptId] ?: executions.values.firstOrNull { it.caseId == turn.caseId }
        return listEvents(turn.caseId, record?.externalUserId)
            .filter { it.caseId == turn.caseId && !it.isTransient() && !EventCheckpoint.covers(baseline, it) }
    }

    override fun reconcileResult(turn: TurnToken): AgentOsObservationResult {
        val verdict = reconcile(turn)
        val baseline = checkpointStore.baseline(turn.caseId, turn.attemptId)
            ?: modelBaseline(turn)
            ?: turn.baseline.takeIf { it.isPositioned() }
            ?: checkpointStore.latestBaseline(turn.caseId)
        val events = runCatching { persistedEvents(turn.caseId) }.getOrDefault(emptyList())
        observeModel(turn, events)
        val derived = VerdictDeriver.deriveWithProof(events, contextFor(turn.caseId), turn.attemptId, baseline)
        return AgentOsObservationResult(verdict, derived.runtimeProof)
    }

    override fun persistedEvents(caseId: String): List<CaseEventView> = persistedEvents(caseId, null)

    override fun persistedEvents(caseId: String, externalUserId: String?): List<CaseEventView> {
        // An explicit identity wins over the (restart-volatile) record of the case.
        val identity = externalUserId?.takeIf { it.isNotBlank() }
            ?: executions.values.firstOrNull { it.caseId == caseId }?.externalUserId
        return listEvents(caseId, identity)
            .filter { it.caseId == caseId && !it.isTransient() }
    }

    override fun persistedEventsAs(caseId: String, readerUserId: String): List<CaseEventView> {
        require(readerUserId.isNotBlank()) { "readerUserId must not be blank" }
        return listEvents(caseId, readerUserId).filter { it.caseId == caseId && !it.isTransient() }
    }

    override fun interrupt(caseId: String, reason: String) {
        interrupt(caseId, reason, null)
    }

    override fun interrupt(caseId: String, reason: String, externalUserId: String?): KillResult {
        interruptReasons[caseId] = reason
        val result = postKill(caseId, externalUserId)
        // A refused kill proves nothing about the case: the intent must not turn a later, unrelated KILLED into an Interrupted.
        if (result == KillResult.REFUSED) interruptReasons.remove(caseId)
        return result
    }

    override fun abandonObservation(caseId: String) {
        abandonedObservations.add(caseId)
    }

    override fun caseStatus(caseId: String, externalUserId: String?): String? =
        try {
            getRemoteCase(caseId, externalUserId)?.get("status") as? String
        } catch (e: Exception) {
            logger.warn { "AgentOS status read of case $caseId failed (${describeFailure(e)})" }
            logger.debug(e) { "AgentOS status read of case $caseId failed" }
            null
        }

    override fun kill(caseId: String) {
        postKill(caseId, null)
        registry.markState(caseId, ActiveCaseState.TERMINATED)
    }

    /**
     * Close/seal: the AgentOS HTTP contract exposes no seal route today, so
     * closing is Factory-local bookkeeping only — the case leaves the active
     * registry. Best-effort, never throws.
     */
    override fun close(caseId: String) {
        logger.info { "Closing case $caseId (no AgentOS seal route; Factory-local deregistration)" }
        registry.deregister(caseId)
    }

    // ---- Historical signatures, adapted onto the binding/token contract ----

    override fun createOrRecoverExecution(
        namespaceId: String,
        workflowId: String,
        stepId: String,
        externalUserId: String?,
        attemptId: String,
        capabilityToken: String?,
        caseId: String,
        parentCaseId: String?,
    ): CaseHandle = createOrRecoverExecution(
        TrustedCaseBinding(
            caseId = caseId,
            namespaceId = namespaceId,
            attemptId = attemptId,
            parentCaseId = parentCaseId,
            capabilityToken = capabilityToken,
            externalUserId = externalUserId,
        ),
        workflowId = workflowId,
        stepId = stepId,
    )

    override fun startTurn(
        caseId: String,
        persona: String,
        brief: String,
        externalUserId: String?,
        attemptId: String,
        capabilityToken: String?,
    ) {
        startTurn(
            TrustedCaseBinding(
                caseId = caseId,
                namespaceId = executions[attemptId]?.namespaceId
                    ?: executions.values.firstOrNull { it.caseId == caseId }?.namespaceId,
                attemptId = attemptId,
                capabilityToken = capabilityToken,
                externalUserId = externalUserId,
            ),
            persona = persona,
            brief = brief,
        )
    }

    override fun observeTurn(
        caseId: String,
        attemptId: String,
        timeoutMs: Long,
    ): AgentOsExecutionVerdict =
        observeTurn(TurnToken.unbaselined(caseId, attemptId), timeoutMs, { }, { }, { })

    override fun observeTurn(
        caseId: String,
        attemptId: String,
        timeoutMs: Long,
        onIntermediateVerdict: (AgentOsExecutionVerdict.WaitingHuman) -> Unit,
        onAnswerObserved: (CaseEventView) -> Unit,
    ): AgentOsExecutionVerdict =
        observeTurn(TurnToken.unbaselined(caseId, attemptId), timeoutMs, onIntermediateVerdict, onAnswerObserved, { })

    override fun reconcile(caseId: String): AgentOsExecutionVerdict =
        reconcile(TurnToken.unbaselined(caseId, attemptId = ""))

    override fun postContinuation(caseId: String, content: String, actingUserId: String) {
        require(content.isNotBlank()) { "content must not be blank" }
        require(content.length <= MAX_ANSWER_LENGTH) { "content must contain at most $MAX_ANSWER_LENGTH characters" }
        require(actingUserId.isNotBlank()) { "actingUserId must not be blank" }
        client.post()
            .uri("/api/cases/$caseId/messages")
            .contentType(MediaType.APPLICATION_JSON)
            .header("X-External-User-Id", actingUserId)
            .body(mapOf("content" to content))
            .retrieve()
            .toBodilessEntity()
    }

    @Deprecated("Authenticated answers must supply answeringUserId")
    override fun answerQuestion(caseId: String, questionEventId: String, answer: String, attemptId: String) {
        throw IllegalArgumentException("answeringUserId is required")
    }

    override fun answerQuestion(
        caseId: String,
        questionEventId: String,
        answer: String,
        attemptId: String,
        answeringUserId: String,
    ) {
        require(answer.isNotBlank()) { "answer must not be blank" }
        require(answer.length <= MAX_ANSWER_LENGTH) { "answer must contain at most $MAX_ANSWER_LENGTH characters" }
        val spec = client.post()
            .uri("/api/cases/$caseId/messages")
            .contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("content" to answer, "answerToEventId" to questionEventId))
        require(answeringUserId.isNotBlank()) { "answeringUserId must not be blank" }
        spec.header("X-External-User-Id", answeringUserId)
        spec.retrieve().toBodilessEntity()
    }

    /**
     * Best-effort kill — never throws. AgentOS authorizes the kill (`Case` `DELETE`), so a caller
     * that acts for a user passes that user as [externalUserId], and only that explicit value is
     * sent as `X-External-User-Id`: there is deliberately no fallback to the identity recorded when
     * the case was bound, so the escalation and shutdown kills ([interrupt] without identity and
     * [kill]) keep their current, unauthenticated request.
     *
     * @return [KillResult.ACKNOWLEDGED] when AgentOS accepted the kill (2xx), [KillResult.REFUSED] when it answered
     *   401/403, [KillResult.UNREACHABLE] for any other failure. A failure is logged at WARN with the case id and the
     *   HTTP status only (no stack trace: it would flood the logs on a down runtime); the stack trace is at DEBUG.
     */
    private fun postKill(caseId: String, externalUserId: String?): KillResult {
        return try {
            val spec = client.post().uri("/api/cases/$caseId/kill")
            externalUserId?.takeIf { it.isNotBlank() }?.let { spec.header("X-External-User-Id", it) }
            spec.retrieve().toBodilessEntity()
            KillResult.ACKNOWLEDGED
        } catch (e: Exception) {
            val status = (e as? RestClientResponseException)?.statusCode?.value()
            logger.warn { "AgentOS kill of case $caseId failed (${describeFailure(e)})" }
            logger.debug(e) { "AgentOS kill of case $caseId failed" }
            if (status == 401 || status == 403) KillResult.REFUSED else KillResult.UNREACHABLE
        }
    }

    /** Short, stack-free description of a failed AgentOS call: the HTTP status, else the exception type. */
    private fun describeFailure(error: Exception): String =
        (error as? RestClientResponseException)?.statusCode?.value()?.let { "status=$it" }
            ?: "error=${error.javaClass.simpleName}"

    /**
     * REST catch-up against `GET /api/case-events/by-parentId/{caseId}`: the
     * durable, ordered events plus the verdict they derive (null when the case
     * is not yet quiescent). When a per-turn [baseline] is known, events at or
     * before it (older turns of a reused case) are filtered out first.
     */
    private fun reconcileSnapshot(
        caseId: String,
        externalUserId: String?,
        baseline: HighWaterMark? = null,
    ): AgentOsSseClient.ReconcileResult {
        val durable = if (externalUserId == null) {
            persistedEvents(caseId)
        } else {
            listEvents(caseId, externalUserId)
                .filter { it.caseId == caseId && !it.isTransient() }
        }
        val events = if (baseline == null) durable else durable.filter { !EventCheckpoint.covers(baseline, it) }
        return AgentOsSseClient.ReconcileResult(
            events = events,
            verdict = VerdictDeriver.derive(events, contextFor(caseId)),
        )
    }

    private fun contextFor(caseId: String): VerdictDeriver.DerivationContext = VerdictDeriver.DerivationContext(
        caseId = caseId,
        interruptRequested = interruptReasons.containsKey(caseId),
        interruptReason = interruptReasons[caseId],
    )

    private fun listEvents(caseId: String, externalUserId: String?): List<CaseEventView> {
        val spec = client.get().uri("/api/case-events/by-parentId/$caseId")
        if (!externalUserId.isNullOrBlank()) spec.header("X-External-User-Id", externalUserId)
        val raw = spec.retrieve()
            .body(object : ParameterizedTypeReference<List<Map<String, Any?>>>() {}) ?: emptyList()
        return raw.mapNotNull { CaseEventView.fromJson(it) }
    }

    private companion object {
        const val MAX_ANSWER_LENGTH = 2_000
    }
}
