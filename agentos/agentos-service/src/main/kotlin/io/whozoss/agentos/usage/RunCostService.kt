package io.whozoss.agentos.usage

import io.whozoss.agentos.caseEvent.CaseEventService
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.saveChange
import io.whozoss.agentos.chat.CostSplit
import io.whozoss.agentos.chat.UsageAccumulator
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.usageRecord.CostBreakdownDto
import io.whozoss.agentos.sdk.api.usageRecord.CostWindowDto
import io.whozoss.agentos.sdk.api.usageRecord.PausedCostDto
import io.whozoss.agentos.sdk.api.usageRecord.RunCostDto
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import mu.KLogging
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture

class CostRunStopped : RuntimeException("Execution stopped by the user")

/**
 * Shared live accounting for a case and its delegated work. A new human message starts
 * a new cost window; redirects and nested agent invocations share the same window. A sub-case has
 * no threshold of its own unless one was set on it, so the root case's threshold covers the whole
 * tree and one confirmation releases it.
 * Gates hold the actual request, so continuation does not replay tools or prompts.
 * Checks happen between requests: a response already in flight can overshoot the limit.
 */
@Service
class RunCostService(
    private val cases: CaseRepository,
    private val events: CaseEventService,
    private val namespaces: NamespaceService,
    private val records: UsageRecordService,
    private val usageConfig: UsageConfigProperties = UsageConfigProperties(),
) {
    private val sessions = mutableMapOf<UUID, Session>()

    /**
     * Bumped (under the monitor) every time an accumulator leaves the live set, i.e. every live -> persisted
     * handoff. [cumulativeUsage] reads persisted history WITHOUT the monitor and uses this to prove that no
     * handoff happened while it was reading.
     */
    private var handoffGeneration = 0L

    private data class Session(
        val caseId: UUID,
        val since: Instant,
        val ancestorIds: Set<UUID>,
        var cost: Double,
        var unknown: Long,
        var split: CostSplit,
        var threshold: Double?,
        val live: MutableSet<UsageAccumulator> = mutableSetOf(),
        var confirmation: CompletableFuture<Void>? = null,
        var stopped: Boolean = false,
        val cancellation: CompletableFuture<Void> = CompletableFuture(),
        val historyUnavailable: Boolean = false,
    )

    inner class Registration internal constructor(
        private val accumulator: UsageAccumulator,
        private val caseIds: List<UUID>,
    ) {
        fun beforeCall(): CompletableFuture<Void> =
            synchronized(this@RunCostService) {
                val waits =
                    caseIds.map { id ->
                        val session = sessions.getValue(id)
                        if (session.stopped) return@synchronized CompletableFuture.failedFuture(CostRunStopped())
                        val threshold = session.threshold
                        if (threshold != null && snapshot(session).cost >= threshold) {
                            session.confirmation ?: CompletableFuture<Void>().also { session.confirmation = it }
                        } else {
                            CompletableFuture.completedFuture(null)
                        }
                    }
                CompletableFuture
                    .anyOf(
                        CompletableFuture.allOf(*waits.toTypedArray()),
                        *caseIds.map { sessions.getValue(it).cancellation }.toTypedArray(),
                    ).thenApply { null }
            }

        /** Read before finish removes this registration; a graceful stop is not a failure. */
        fun isStopped(): Boolean = synchronized(this@RunCostService) {
            caseIds.any { sessions[it]?.stopped == true }
        }

        /** Keep the transfer from live usage to persisted usage atomic for readers. */
        fun finish(persist: () -> Unit) =
            synchronized(this@RunCostService) {
                try {
                    persist()
                } finally {
                    handoffGeneration++
                    val usage = accumulator.snapshot()
                    caseIds.forEach { id ->
                        sessions[id]?.let { session ->
                            if (session.live.remove(accumulator)) {
                                session.cost += usage.knownCost
                                session.unknown += usage.unknownCalls
                                session.split += usage.costSplit
                            }
                            if (session.live.isEmpty()) sessions.remove(id)
                        }
                    }
                }
            }
    }

    @Synchronized
    fun register(
        caseId: UUID,
        accumulator: UsageAccumulator,
    ): Registration {
        requireEnabled()
        val lineage = ancestors(caseId)
        val thresholds = lineage.associate { case ->
            val existing = sessions[case.id]
            // A running session keeps its snapshot, including an unlimited (null) threshold.
            case.id to if (existing != null) existing.threshold else resolveThreshold(case)
        }
        val allowHistoryFailure = thresholds.values.all { it == null }
        if (!allowHistoryFailure) {
            lineage.forEach { case -> sessions[case.id]?.let(::requireHistory) }
        }
        // Prepare the entire lineage before publishing any registration: a later read can fail.
        val runSessions = lineage.map { case ->
            sessions[case.id] ?: newSession(case, thresholds.getValue(case.id), allowHistoryFailure)
        }
        runSessions.forEach { session ->
            sessions[session.caseId] = session
            session.live.add(accumulator)
        }
        return Registration(accumulator, lineage.map { it.id }).also { accumulator.beforeCall = it::beforeCall }
    }

    @Synchronized
    fun state(caseId: UUID): RunCostDto {
        requireEnabled()
        val state = snapshot(sessions[caseId] ?: newSession(getCase(caseId)))
        val blockingAncestors = sessions[caseId]?.takeUnless { it.stopped }?.ancestorIds.orEmpty() - caseId
        val paused =
            sessions.values
                .filter {
                    (caseId in it.ancestorIds || it.caseId in blockingAncestors) &&
                        it.confirmation != null && !it.stopped
                }
                .map {
                    PausedCostDto(it.caseId, snapshot(it).cost, it.threshold!!, ancestor = it.caseId in blockingAncestors)
                }
        return state.copy(paused = state.paused || paused.any { it.ancestor }, pausedCases = paused)
    }

    /** Optimistic precondition prevents a retried/double-clicked request doubling twice. */
    @Synchronized
    fun continueRun(
        caseId: UUID,
        expectedThreshold: Double,
    ): RunCostDto {
        requireEnabled()
        val session = sessions[caseId] ?: throw ResponseStatusException(HttpStatus.CONFLICT, "No paused execution")
        val pending = session.confirmation ?: throw ResponseStatusException(HttpStatus.CONFLICT, "No cost confirmation pending")
        if (session.threshold != expectedThreshold) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "The threshold changed; refresh before confirming")
        }
        val case = getCase(caseId)
        // Zero has no positive double. An explicit positive edit is required first.
        val current = case.runCostThreshold ?: session.threshold!!
        val next = if (current != session.threshold) current else current * 2
        if (!next.isFinite() || next <= 0 || next <= expectedThreshold) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Set a positive, higher threshold before continuing")
        }
        cases.saveChange(case) { it.copy(runCostThreshold = next) }
        session.threshold = next
        // One click = one doubling. If a response overshot more than 2x, another
        // explicit confirmation is needed; never silently multiply several times.
        if (snapshot(session).cost < next) {
            session.confirmation = null
            pending.complete(null)
        }
        return state(caseId)
    }

    /**
     * Live cost window of a case (since the latest user message, delegated work included) with its threshold,
     * or null when usage tracking is off, no window is live, or its history could not be read.
     * In memory only: no database I/O under the monitor.
     */
    @Synchronized
    fun window(caseId: UUID): CostWindowDto? {
        val session = if (usageConfig.enabled) sessions[caseId] else null
        return session?.takeUnless { it.historyUnavailable }?.let {
            val state = snapshot(it)
            CostWindowDto(state.cost, state.unknownCostCount, state.runCostThreshold, state.costBreakdown)
        }
    }

    /**
     * Sets the threshold of the current window. The optimistic precondition guards against a stale client, and a
     * pending confirmation is released when the new threshold is above what is already spent.
     */
    @Synchronized
    fun adjustThreshold(
        caseId: UUID,
        expectedThreshold: Double,
        threshold: Double,
    ): RunCostDto {
        requireEnabled()
        if (!threshold.isFinite() || threshold <= 0) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Set a positive budget")
        }
        val case = getCase(caseId)
        val session = sessions[caseId]
        val current = if (session != null) session.threshold else resolveThreshold(case)
        if (current == null || current != expectedThreshold) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "The threshold changed; refresh before adjusting")
        }
        val spent = snapshot(session ?: newSession(case)).cost
        if (threshold <= spent) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "The budget must stay above what is already spent")
        }
        cases.saveChange(case) { it.copy(runCostThreshold = threshold) }
        if (session != null) {
            session.threshold = threshold
            val pending = session.confirmation
            if (pending != null) {
                session.confirmation = null
                pending.complete(null)
            }
        }
        return state(caseId)
    }

    @Synchronized
    fun stop(caseId: UUID) {
        if (!usageConfig.enabled) return
        sessions.values.filter { caseId in it.ancestorIds }.forEach { session ->
            session.stopped = true
            session.cancellation.completeExceptionally(CostRunStopped())
            session.confirmation?.completeExceptionally(CostRunStopped())
            session.confirmation = null
        }
    }

    /** Waiting on a descendant's human confirmation also pauses a delegation's budget. */
    @Synchronized
    fun isPaused(caseId: UUID): Boolean {
        if (!usageConfig.enabled) return false
        val ancestors = sessions[caseId]?.ancestorIds.orEmpty()
        return sessions.values.any { session ->
            session.confirmation != null && !session.stopped &&
                (session.caseId in ancestors || caseId in session.ancestorIds)
        }
    }

    /**
     * Lifetime analytics, deliberately independent of the last-user-message budget window.
     *
     * No database I/O runs under the service monitor (it is shared with every cost gate of the platform):
     * ancestry and persisted history are read outside it. An accumulator must count either live OR persisted,
     * never both nor neither, so the read is validated optimistically: the handoff generation is sampled
     * under the monitor before the history read and compared again under the monitor when the live
     * snapshot is taken. A handoff in between (finish persisted an accumulator) makes the history read
     * stale, so the whole read is retried; a bounded number of retries ends in an explicit 503, never in a
     * double-counted or partial figure. Ancestor reduction and accumulator identity dedup prevent
     * parent/child overlap.
     */
    fun cumulativeUsage(caseIds: Collection<UUID>, includeBreakdown: Boolean = false): io.whozoss.agentos.sdk.api.usageRecord.CumulativeUsageDto {
        requireEnabled()
        val requested = caseIds.toSet()
        val roots = requested.filter { id -> ancestors(id).drop(1).none { it.id in requested } }
        repeat(CUMULATIVE_READ_ATTEMPTS) {
            val generation = synchronized(this) { handoffGeneration }
            val history = if (includeBreakdown) emptyList() else roots.map { records.aggregateByCaseTree(it) }
            val slices = if (includeBreakdown) roots.flatMap { records.aggregateSlicesByCaseTree(it) } else emptyList()
            val dto = synchronized(this) {
                if (handoffGeneration != generation) {
                    null
                } else if (includeBreakdown) {
                    cumulativeBreakdown(requested, roots, slices)
                } else {
                    val live = sessions.values.filter { session -> roots.any { it in session.ancestorIds } }
                        .flatMap { it.live }.distinct().map { it.snapshot() }
                    io.whozoss.agentos.sdk.api.usageRecord.CumulativeUsageDto(
                        cost = history.sumOf { it.cost } + live.sumOf { it.knownCost },
                        // Persisted facts group priced/unpriced calls per invocation, not per request.
                        unknownCostCount = history.sumOf { it.unknownCostCount } + live.count { it.unknownCalls > 0 },
                        totalTokens = history.sumOf { it.totalTokens } + live.sumOf { it.usage.totalTokens },
                        inputTokens = history.sumOf { it.inputTokens } + live.sumOf { it.usage.inputTokens },
                        outputTokens = history.sumOf { it.outputTokens } + live.sumOf { it.usage.outputTokens },
                        cacheReadTokens = history.sumOf { it.cacheReadTokens } + live.sumOf { it.usage.cacheReadTokens },
                        cacheWriteTokens = history.sumOf { it.cacheWriteTokens } + live.sumOf { it.usage.cacheWriteTokens },
                        liveTokens = live.sumOf { it.usage.totalTokens },
                    )
                }
            }
            if (dto != null) return dto
        }
        throw ResponseStatusException(
            HttpStatus.SERVICE_UNAVAILABLE,
            "Cumulative usage could not be read consistently while runs were finishing; retry",
        )
    }

    /** Assign each persisted slice and live accumulator to its nearest requested ancestor. */
    private fun cumulativeBreakdown(
        requested: Set<UUID>,
        roots: List<UUID>,
        slices: List<CaseUsageSlice>,
    ): io.whozoss.agentos.sdk.api.usageRecord.CumulativeUsageDto {
        val persistedByOwner = slices.groupBy { slice -> slice.lineage.last { it in requested } }
        val liveByOwner = sessions.values.filter { session -> roots.any { it in session.ancestorIds } }
            .flatMap { it.live }.distinct().groupBy { accumulator ->
                sessions.values.filter { it.caseId in requested && accumulator in it.live }
                    .maxBy { it.ancestorIds.size }.caseId
            }
        val byCaseId = requested.associateWith { id ->
            val history = persistedByOwner[id].orEmpty().map { it.aggregate }
            val live = liveByOwner[id].orEmpty().map { it.snapshot() }
            io.whozoss.agentos.sdk.api.usageRecord.CumulativeUsageDto(
                cost = history.sumOf { it.cost } + live.sumOf { it.knownCost },
                unknownCostCount = history.sumOf { it.unknownCostCount } + live.count { it.unknownCalls > 0 },
                totalTokens = history.sumOf { it.totalTokens } + live.sumOf { it.usage.totalTokens },
                inputTokens = history.sumOf { it.inputTokens } + live.sumOf { it.usage.inputTokens },
                outputTokens = history.sumOf { it.outputTokens } + live.sumOf { it.usage.outputTokens },
                cacheReadTokens = history.sumOf { it.cacheReadTokens } + live.sumOf { it.usage.cacheReadTokens },
                cacheWriteTokens = history.sumOf { it.cacheWriteTokens } + live.sumOf { it.usage.cacheWriteTokens },
                liveTokens = live.sumOf { it.usage.totalTokens },
            )
        }
        val entries = byCaseId.values
        return io.whozoss.agentos.sdk.api.usageRecord.CumulativeUsageDto(
            cost = entries.sumOf { it.cost },
            unknownCostCount = entries.sumOf { it.unknownCostCount },
            totalTokens = entries.sumOf { it.totalTokens },
            inputTokens = entries.sumOf { it.inputTokens },
            outputTokens = entries.sumOf { it.outputTokens },
            cacheReadTokens = entries.sumOf { it.cacheReadTokens },
            cacheWriteTokens = entries.sumOf { it.cacheWriteTokens },
            liveTokens = entries.sumOf { it.liveTokens },
            byCaseId = byCaseId,
        )
    }

    private fun requireEnabled() {
        if (!usageConfig.enabled) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Usage tracking is disabled")
        }
    }

    private fun snapshot(session: Session): RunCostDto {
        requireHistory(session)
        val live = session.live.map { it.snapshot() }
        val split = live.fold(session.split) { sum, it -> sum + it.costSplit }
        return RunCostDto(
            caseId = session.caseId,
            since = session.since,
            cost = session.cost + live.sumOf { it.knownCost },
            unknownCostCount = session.unknown + live.sumOf { it.unknownCalls },
            runCostThreshold = session.threshold,
            paused = session.confirmation != null && !session.stopped,
            active = session.live.isNotEmpty(),
            liveTokens = live.sumOf { it.usage.totalTokens },
            costBreakdown = CostBreakdownDto(split.input, split.output, split.cache),
        )
    }

    private fun requireHistory(session: Session) {
        if (session.historyUnavailable) {
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Usage history is unavailable for this run")
        }
    }

    /** Only a root case inherits the namespace threshold: a sub-case without its own is covered by its root's. */
    private fun resolveThreshold(case: Case): Double? =
        case.runCostThreshold
            ?: if (case.parentCaseId == null) namespaces.resolveRunCostThreshold(case.namespaceId) else null

    private fun newSession(
        case: Case,
        threshold: Double? = resolveThreshold(case),
        allowHistoryFailure: Boolean = false,
    ): Session {
        val since =
            events
                .findByParent(case.id)
                .filterIsInstance<MessageEvent>()
                .lastOrNull { it.actor.role == ActorRole.USER }
                ?.timestamp ?: case.metadata.created
        var historyUnavailable = false
        val total = try {
            records.sumCostByCaseTreeSince(case.id, since)
        } catch (failure: Exception) {
            if (!allowHistoryFailure || failure is CancellationException || failure is InterruptedException) throw failure
            historyUnavailable = true
            logger.warn(failure) { "Usage history unavailable for unlimited case ${case.id}; run cost remains unavailable" }
            null
        }
        return Session(
            case.id,
            since,
            ancestors(case.id).map { it.id }.toSet(),
            total?.cost ?: 0.0,
            total?.unknownCostCount ?: 0,
            total?.let { CostSplit(it.inputCost, it.outputCost, it.cacheCost) } ?: CostSplit.ZERO,
            threshold,
            historyUnavailable = historyUnavailable,
        )
    }

    private fun getCase(id: UUID): Case =
        cases.findById(id)
            ?: throw ResponseStatusException(HttpStatus.NOT_FOUND, "Case not found")

    private fun ancestors(caseId: UUID): List<Case> {
        val result = mutableListOf<Case>()
        var current: UUID? = caseId
        while (current != null) {
            if (result.size >= 11 || result.any { it.id == current }) {
                throw IllegalStateException("Invalid case ancestry")
            }
            val case = getCase(current)
            result.add(case)
            current = case.parentCaseId
        }
        return result
    }

    companion object : KLogging() {
        private const val CUMULATIVE_READ_ATTEMPTS = 5
    }
}
