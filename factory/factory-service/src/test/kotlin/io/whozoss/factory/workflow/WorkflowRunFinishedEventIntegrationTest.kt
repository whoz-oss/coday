package io.whozoss.factory.workflow

import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.workflow.domain.WorkflowProjectionRecord
import io.whozoss.factory.workflow.persistence.ProjectionPublishResult
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.concurrent.CopyOnWriteArrayList

class WorkflowRunFinishedEventIntegrationTest : Neo4jDomainIntegrationTest() {
    @Autowired private lateinit var repository: WorkflowRepository
    @Autowired private lateinit var hub: WorkflowSseHub
    @Autowired private lateinit var tx: PlatformTransactionManager
    private val namespace = "ns-finish-events"
    private class CapturingEmitter : SseEmitter(0L) {
        val frames = CopyOnWriteArrayList<String>()
        override fun send(builder: SseEventBuilder) {
            (builder.build().firstOrNull()?.data as? String)?.let(frames::add)
        }
    }
    private fun record(status: String, revision: Int) = WorkflowProjectionRecord(
        namespace, "wf-finish", "2", 0, "$status-$revision", status,
        mapOf("status" to status), mapOf("revision" to revision), "governed", null, null, null, null, "active",
    )

    @Test
    fun `finish is emitted once after commit and stale updates and rollback emit nothing`() {
        val emitter = CapturingEmitter()
        hub.register(scope, namespace, emitter)
        repository.publishProjection(scope, record("running", 1), 0)
        emitter.frames.clear()
        TransactionTemplate(tx).execute {
            repository.publishProjection(scope, record("completed", 2), null)
            assertThat(emitter.frames).isEmpty()
            null
        }
        assertThat(emitter.frames).hasSize(1)
        assertThat(emitter.frames.single()).contains("workflow-run-finished", "completed")
        emitter.frames.clear()
        assertThat(repository.publishProjection(scope, record("running", 1), null)).isInstanceOf(ProjectionPublishResult.Idempotent::class.java)
        repository.publishProjection(scope, record("failed", 3), null)
        assertThat(emitter.frames).isEmpty()
        TransactionTemplate(tx).execute { status ->
            repository.publishProjection(scope, record("pending", 4), null)
            repository.publishProjection(scope, record("failed", 5), null)
            status.setRollbackOnly()
            null
        }
        assertThat(emitter.frames).isEmpty()
        assertThat(repository.findProjection(scope, namespace, "wf-finish")?.status).isEqualTo("failed")
    }
}
