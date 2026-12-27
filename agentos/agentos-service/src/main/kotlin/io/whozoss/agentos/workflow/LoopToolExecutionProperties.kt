package io.whozoss.agentos.workflow

import org.springframework.boot.context.properties.ConfigurationProperties

/** Settings of the AgentLoop tool workers. Every duration is in milliseconds. */
@ConfigurationProperties("agentos.loop.tools")
data class LoopToolExecutionProperties(
    val workerCount: Int = 5,
    val batchSize: Int = 5,
    val emptyPollDelayMs: Long = 500,
    val resultPollDelayMs: Long = 500,
    val leaseMs: Long = 60_000,
    /** The deadline covers tool resolution and invocation. Blocking integrations must bound their own I/O. */
    val executionTimeoutMs: Long = 120_000,
    /**
     * How long a worker that started a case keeps its slot while that case runs its first turn. This is what bounds
     * how many cases the loops run at once: about [workerCount] per instance. 0 disables the wait, and the starts are
     * then only bounded by how fast the workers claim them.
     */
    val startedCaseWatchTimeoutMs: Long = 300_000,
) {
    init {
        require(workerCount > 0 && batchSize > 0) { "Loop tool worker-count and batch-size must be positive" }
        require(emptyPollDelayMs > 0 && resultPollDelayMs > 0) { "Loop tool poll delays must be positive" }
        require(leaseMs >= MIN_LEASE_MS) { "Loop tool leases must last at least $MIN_LEASE_MS ms" }
        require(executionTimeoutMs > 0) { "Loop tool execution-timeout-ms must be positive" }
        require(startedCaseWatchTimeoutMs >= 0) { "Loop tool started-case-watch-timeout-ms must not be negative" }
    }

    private companion object {
        const val MIN_LEASE_MS = 3_000L
    }
}
