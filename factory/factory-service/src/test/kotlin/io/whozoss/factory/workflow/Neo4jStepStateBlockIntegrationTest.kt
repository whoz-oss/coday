package io.whozoss.factory.workflow

import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.workflow.domain.WorkflowStepStateRecord
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class Neo4jStepStateBlockIntegrationTest : Neo4jDomainIntegrationTest() {
    @Autowired lateinit var repository: WorkflowRepository
    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @Test
    fun `block is revision and status fenced`() {
        val state = repository.upsertStepState(scope, WorkflowStepStateRecord("ns", "wf", "step", 1, "ready", mapOf("old" to true)))
        assertThat(repository.blockStepIfUnchanged(scope, "ns", "wf", "step", state.revision + 1, listOf("ready"), emptyMap())).isFalse()
        assertThat(repository.blockStepIfUnchanged(scope, "ns", "wf", "step", state.revision, listOf("pending"), emptyMap())).isFalse()
        assertThat(repository.blockStepIfUnchanged(scope, "ns", "wf", "step", state.revision, listOf("ready"), mapOf("cause" to "correction_stopped"))).isTrue()
        val blocked = repository.findStepStates(scope, "ns", "wf").single()
        assertThat(blocked.status).isEqualTo("blocked")
        assertThat(blocked.revision).isEqualTo(state.revision + 1)
        assertThat(blocked.payload).containsEntry("cause", "correction_stopped")
    }

    @Test
    fun `claim holding the lock wins against stale stop block`() {
        val state = repository.upsertStepState(scope, WorkflowStepStateRecord("ns", "wf", "step", 1, "ready"))
        val claimed = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val claimant = pool.submit<Boolean> {
                TransactionTemplate(transactionManager).execute {
                    val result = repository.updateStepStatus(scope, "ns", "wf", "step", state.revision, "running", emptyMap())
                    claimed.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    result
                }!!
            }
            check(claimed.await(10, TimeUnit.SECONDS))
            val blocker = pool.submit<Boolean> {
                repository.blockStepIfUnchanged(scope, "ns", "wf", "step", state.revision, listOf("ready"), emptyMap())
            }
            release.countDown()
            assertThat(claimant.get(10, TimeUnit.SECONDS)).isTrue()
            assertThat(blocker.get(10, TimeUnit.SECONDS)).isFalse()
            val current = repository.findStepStates(scope, "ns", "wf").single()
            assertThat(current.status).isEqualTo("running")
            assertThat(current.revision).isEqualTo(state.revision + 1)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }
}
