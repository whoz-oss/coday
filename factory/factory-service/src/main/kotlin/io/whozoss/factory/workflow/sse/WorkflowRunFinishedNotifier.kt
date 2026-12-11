package io.whozoss.factory.workflow.sse

import io.whozoss.factory.persistence.TenantScope
import org.springframework.stereotype.Component

/** A published projection transitioned from a non-terminal to a terminal status. */
data class WorkflowRunFinished(val scope: TenantScope, val namespaceId: String, val workflowId: String, val status: String)

@Component
class WorkflowRunFinishedNotifier(private val hub: WorkflowSseHub) {
    /** The hub defers delivery until commit, and drops it on rollback. */
    fun notify(event: WorkflowRunFinished) = hub.publish(
        event.scope,
        event.namespaceId,
        linkedMapOf("workflowId" to event.workflowId, "namespaceId" to event.namespaceId, "status" to event.status),
        WorkflowProjectionEvents.RUN_FINISHED,
    )
}
