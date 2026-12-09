package io.whozoss.factory.persistence

import io.mockk.mockk
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowException
import io.whozoss.factory.workflow.domain.workflowException
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.neo4j.driver.exceptions.TransientException
import org.springframework.dao.TransientDataAccessResourceException
import org.springframework.transaction.PlatformTransactionManager
import java.util.concurrent.atomic.AtomicInteger

class Neo4jTransientRetryTest {
    private val retry = Neo4jTransientRetry(
        mockk<PlatformTransactionManager>(relaxed = true),
        maxAttempts = 3,
        backoff = {},
    )

    @Test
    fun `a translated Neo4j transient error replays the block and returns the later result`() {
        val calls = AtomicInteger()
        val result = retry.inTransaction {
            if (calls.incrementAndGet() == 1) throw transient("Neo.TransientError.Transaction.DeadlockDetected")
            "won-after-fresh-transaction"
        }
        assertThat(result).isEqualTo("won-after-fresh-transaction")
        assertThat(calls.get()).isEqualTo(2)
    }

    @Test
    fun `a business refusal is never replayed`() {
        val calls = AtomicInteger()
        assertThatThrownBy {
            retry.inTransaction<String> {
                calls.incrementAndGet()
                throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_DEPRECATED)
            }
        }.isInstanceOf(WorkflowException::class.java)
        assertThat(calls.get()).isEqualTo(1)
    }

    @Test
    fun `a deliberately terminated transaction is never replayed`() {
        val calls = AtomicInteger()
        assertThatThrownBy {
            retry.inTransaction<String> {
                calls.incrementAndGet()
                throw transient("Neo.TransientError.Transaction.Terminated")
            }
        }.isInstanceOf(TransientDataAccessResourceException::class.java)
        assertThat(calls.get()).isEqualTo(1)
    }

    @Test
    fun `the replay is bounded and rethrows the last failure`() {
        val calls = AtomicInteger()
        var last: Throwable? = null
        assertThatThrownBy {
            retry.inTransaction<String> {
                calls.incrementAndGet()
                throw transient("Neo.TransientError.Transaction.LockAcquisitionTimeout").also { last = it }
            }
        }.isSameAs(last)
        assertThat(calls.get()).isEqualTo(3)
    }

    private fun transient(code: String): RuntimeException =
        TransientDataAccessResourceException("translated", TransientException(code, "lock contention"))
}
