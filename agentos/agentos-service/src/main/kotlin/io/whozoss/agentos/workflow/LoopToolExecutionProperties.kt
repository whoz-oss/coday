package io.whozoss.agentos.workflow

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties("agentos.loop.tools")
data class LoopToolExecutionProperties(
    val workerCount: Int = 5,
    val batchSize: Int = 5,
    val emptyPollDelayMs: Long = 500,
    val resultPollDelayMs: Long = 500,
    val leaseSeconds: Long = 60,
    /** The deadline covers tool resolution and invocation. Blocking integrations must bound their own I/O. */
    val executionTimeoutSeconds: Long = 120,
) {
    init {
        require(workerCount > 0 && batchSize > 0) { "Loop tool worker-count and batch-size must be positive" }
        require(emptyPollDelayMs > 0 && resultPollDelayMs > 0) { "Loop tool poll delays must be positive" }
        require(leaseSeconds >= 3) { "Loop tool leases must last at least three seconds" }
        require(executionTimeoutSeconds > 0) { "Loop tool execution-timeout-seconds must be positive" }
    }
}
