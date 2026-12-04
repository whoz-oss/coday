package io.whozoss.factory.workflow

import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.workflow.domain.WorkflowStepStateRecord
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class Neo4jStepStateBlockIntegrationTest : Neo4jDomainIntegrationTest() {
    @Autowired lateinit var repository: WorkflowRepository

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    private fun seed(status: String = "ready", payload: Map<String, Any?> = emptyMap()): WorkflowStepStateRecord =
        repository.upsertStepState(scope, WorkflowStepStateRecord("ns", "wf", "step", 1, status, payload))

    private fun current(): WorkflowStepStateRecord = repository.findStepStates(scope, "ns", "wf").single()

    @Test
    fun `block is revision and status fenced`() {
        val state = seed(payload = mapOf("old" to true))
        assertThat(repository.blockStepIfUnchanged(scope, "ns", "wf", "step", state.revision + 1, listOf("ready"), emptyMap())).isFalse()
        assertThat(repository.blockStepIfUnchanged(scope, "ns", "wf", "step", state.revision, listOf("pending"), emptyMap())).isFalse()
        // A refused block leaves the node exactly as it was: same status, same payload, same revision.
        val untouched = current()
        assertThat(untouched.status).isEqualTo("ready")
        assertThat(untouched.payload).isEqualTo(mapOf("old" to true))
        assertThat(untouched.revision).isEqualTo(state.revision)

        assertThat(repository.blockStepIfUnchanged(scope, "ns", "wf", "step", state.revision, listOf("ready"), mapOf("cause" to "correction_stopped"))).isTrue()
        val blocked = current()
        assertThat(blocked.status).isEqualTo("blocked")
        assertThat(blocked.revision).isEqualTo(state.revision + 1)
        assertThat(blocked.payload).containsEntry("cause", "correction_stopped").doesNotContainKey("old")
    }

    @Test
    fun `replace is revision and status fenced and replaces status and payload`() {
        val state = seed(status = "failed", payload = mapOf("old" to true))
        assertThat(
            repository.replaceStepStateIfUnchanged(scope, "ns", "wf", "step", state.revision + 1, listOf("failed"), "pending", mapOf("x" to 1)),
        ).isFalse()
        assertThat(
            repository.replaceStepStateIfUnchanged(scope, "ns", "wf", "step", state.revision, listOf("completed"), "pending", mapOf("x" to 1)),
        ).isFalse()
        assertThat(current().status).isEqualTo("failed")
        assertThat(current().payload).isEqualTo(mapOf("old" to true))

        assertThat(
            repository.replaceStepStateIfUnchanged(scope, "ns", "wf", "step", state.revision, listOf("failed", "needs_research"), "pending", mapOf("x" to 1)),
        ).isTrue()
        val replaced = current()
        assertThat(replaced.status).isEqualTo("pending")
        assertThat(replaced.revision).isEqualTo(state.revision + 1)
        assertThat(replaced.payload).isEqualTo(mapOf("x" to 1))
    }

    @Test
    fun `claim holding the lock wins against stale stop block`() {
        val state = seed()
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
                repository.blockStepIfUnchanged(scope, "ns", "wf", "step", state.revision, listOf("ready"), mapOf("cause" to "correction_stopped"))
            }
            // The block is waiting on the node write lock held by the claimant's open transaction: it has not returned.
            Thread.sleep(500)
            assertThat(blocker.isDone).describedAs("the block must wait for the claimant's lock").isFalse()
            assertThatThrownBy { blocker.get(200, TimeUnit.MILLISECONDS) }.isInstanceOf(TimeoutException::class.java)

            release.countDown()
            assertThat(claimant.get(10, TimeUnit.SECONDS)).isTrue()
            assertThat(blocker.get(10, TimeUnit.SECONDS)).isFalse()
            val after = current()
            assertThat(after.status).isEqualTo("running")
            assertThat(after.revision).isEqualTo(state.revision + 1)
            assertThat(after.payload).doesNotContainKey("cause")
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `reverse order - block commits first, claim succeeds on top of blocked, then the post-claim block releases it`() {
        val state = seed()
        // The Stop's block commits first: ready -> blocked, revision + 1.
        assertThat(
            repository.blockStepIfUnchanged(scope, "ns", "wf", "step", state.revision, listOf("ready"), mapOf("cause" to "correction_stopped")),
        ).isTrue()
        val blocked = current()
        assertThat(blocked.status).isEqualTo("blocked")
        assertThat(blocked.revision).isEqualTo(state.revision + 1)

        // The sequencer claim is not lock-first: it still succeeds on top of `blocked` (documented existing behaviour).
        assertThat(repository.claimStep(scope, "ns", "wf", "step", listOf("ready", "blocked"), mapOf("claimed" to true))).isTrue()
        val claimedState = current()
        assertThat(claimedState.status).isEqualTo("running")
        assertThat(claimedState.revision).isEqualTo(blocked.revision + 1)

        // The post-claim fence releases it with the revision it read right after the claim.
        assertThat(
            repository.blockStepIfUnchanged(
                scope, "ns", "wf", "step", claimedState.revision, listOf("running"), mapOf("cause" to "correction_stopped"),
            ),
        ).isTrue()
        val released = current()
        assertThat(released.status).isEqualTo("blocked")
        assertThat(released.revision).isEqualTo(claimedState.revision + 1)
        assertThat(released.payload).containsEntry("cause", "correction_stopped").doesNotContainKey("claimed")
    }
}
