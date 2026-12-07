package io.whozoss.factory.workflow.service

import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

class OutcomeExecutionLedgerTest {
    @Test
    fun `classic runs have no execution to allocate`() {
        assertThat(OutcomeExecutionLedger.allocateRetry(emptyMap(), "wf", "A")).isNull()
    }

    @Test
    fun `retry appends one execution in the same cycle without changing previous entries or budget`() {
        val failed = mapOf("executionId" to "a1", "stepId" to "A", "executionNumber" to 1, "cycleNumber" to 1, "status" to "failed")
        val other = mapOf("executionId" to "b1", "stepId" to "B", "status" to "pending")
        val counts = mapOf("region" to 1)
        val projection = mutableMapOf("stepExecutions" to listOf(failed, other), "correctionCounts" to counts)
        val retry = requireNotNull(OutcomeExecutionLedger.allocateRetry(projection, "wf", "A"))
        assertThat(retry.executionId).isEqualTo(UUID.nameUUIDFromBytes("execution:wf:A:2".toByteArray()).toString())
        assertThat(retry.execution).containsEntry("executionNumber", 2).containsEntry("cycleNumber", 1)
            .containsEntry("retryOfExecutionId", "a1").containsEntry("status", "pending").doesNotContainKey("triggeringExecutionId")
        assertThat(retry.stepExecutions).containsExactly(failed, other, retry.execution)
        assertThat(projection).isEqualTo(mapOf("stepExecutions" to listOf(failed, other), "correctionCounts" to counts))
    }

    @Test
    fun `an outcome-managed run without the step entry refuses allocation`() {
        assertThatThrownBy { OutcomeExecutionLedger.allocateRetry(mapOf("stepExecutions" to emptyList<Any>()), "wf", "A") }
            .isInstanceOf(IllegalStateException::class.java).hasMessage("EXECUTION_MISSING")
    }
}
