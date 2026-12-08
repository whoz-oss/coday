package io.whozoss.factory.workflow.service

import io.whozoss.factory.workflow.domain.WorkflowStatuses
import java.util.UUID

internal object OutcomeExecutionLedger {
    data class RetryExecution(
        val executionId: String,
        val execution: Map<String, Any?>,
        val stepExecutions: List<Map<String, Any?>>,
    )

    fun history(projection: Map<String, Any?>): List<Map<String, Any?>> =
        (projection["stepExecutions"] as? List<*>).orEmpty().map { raw ->
            (raw as Map<*, *>).entries.associate { it.key.toString() to it.value }
        }

    fun entry(workflow: String, step: String, number: Int, cycle: Int, trigger: String?) = buildMap<String, Any?> {
        put("executionId", id("execution:$workflow:$step:$number"))
        put("stepId", step)
        put("executionNumber", number)
        put("cycleNumber", cycle)
        put("status", WorkflowStatuses.PENDING)
        trigger?.let { put("triggeringExecutionId", it) }
    }

    fun id(value: String): String = UUID.nameUUIDFromBytes(value.toByteArray(Charsets.UTF_8)).toString()

    /** Returns null for classic runs; never mutates the projection or consumes a correction cycle. */
    fun allocateRetry(projection: Map<String, Any?>, workflowId: String, stepId: String): RetryExecution? {
        if (!projection.containsKey("stepExecutions")) return null
        val history = history(projection)
        val current = history.lastOrNull { it["stepId"] == stepId } ?: error("EXECUTION_MISSING")
        val number = history.count { it["stepId"] == stepId } + 1
        val cycle = (current["cycleNumber"] as? Number)?.toInt() ?: 0
        val next = entry(workflowId, stepId, number, cycle, null) + ("retryOfExecutionId" to current["executionId"])
        return RetryExecution(next["executionId"] as String, next, history + next)
    }
}
