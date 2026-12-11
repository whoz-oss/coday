package io.whozoss.factory.persistence

import mu.KotlinLogging
import org.neo4j.driver.exceptions.Neo4jException
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.ThreadLocalRandom

/**
 * Runs a block in its own Neo4j transaction and replays it, in a fresh transaction, when Neo4j reports a
 * transient error (`Neo.TransientError.*`: deadlock, lock contention, outdated transaction...).
 *
 * Neo4j's contract is that a transient error means the transaction was rolled back and may succeed if retried;
 * the official driver's managed transactions do exactly this. Spring's `@Transactional` does not, so a
 * concurrent write that loses a lock race surfaces as a 500 instead of being replayed.
 *
 * Rules:
 * - the retry owns the transaction boundary: a rolled-back Neo4j transaction cannot be resumed, only replayed.
 *   When a transaction is already active, the block just joins it and the error goes to the outer owner,
 *   which is the only one able to replay the whole unit of work;
 * - only transient errors are retried, except the ones the driver itself never retries (`Terminated`,
 *   `LockClientStopped`: the transaction was killed on purpose). Business errors are never retried;
 * - the block must be safe to replay: everything it wrote was rolled back with the failed attempt.
 */
class Neo4jTransientRetry(
    transactionManager: PlatformTransactionManager,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val backoff: (attempt: Int) -> Unit = ::jitteredBackoff,
) {
    private val template = TransactionTemplate(transactionManager)

    fun <T> inTransaction(block: () -> T): T {
        if (TransactionSynchronizationManager.isActualTransactionActive()) return block()
        var attempt = 1
        while (true) {
            try {
                @Suppress("UNCHECKED_CAST")
                return template.execute { block() } as T
            } catch (error: RuntimeException) {
                val code = retryableCode(error)
                if (code == null || attempt >= maxAttempts) throw error
                logger.warn { "Neo4j transient error $code (attempt $attempt/$maxAttempts); replaying in a fresh transaction" }
                backoff(attempt)
                attempt++
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 5

        /** Transient codes the Neo4j driver never retries: the transaction was terminated on purpose. */
        private val NON_RETRYABLE_CODES = setOf(
            "Neo.TransientError.Transaction.Terminated",
            "Neo.TransientError.Transaction.LockClientStopped",
        )

        private val logger = KotlinLogging.logger {}

        /** The Neo4j transient error code found in the cause chain of [error], or null when it must not be retried. */
        internal fun retryableCode(error: Throwable): String? =
            generateSequence(error) { it.cause }
                .filterIsInstance<Neo4jException>()
                .map { it.code() }
                .firstOrNull { it != null && it.startsWith("Neo.TransientError.") && it !in NON_RETRYABLE_CODES }

        private fun jitteredBackoff(attempt: Int) {
            try {
                Thread.sleep(attempt * 20L + ThreadLocalRandom.current().nextLong(20L))
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("Interrupted while waiting to replay a Neo4j transaction", interrupted)
            }
        }
    }
}
