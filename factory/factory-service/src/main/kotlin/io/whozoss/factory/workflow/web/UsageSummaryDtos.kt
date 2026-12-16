package io.whozoss.factory.workflow.web

data class UsageFiguresDto(val cost: Double, val unknownCostCount: Long, val totalTokens: Long, val inputTokens: Long, val outputTokens: Long)
data class WorkflowUsageDto(val cost: Double, val unknownCostCount: Long, val totalTokens: Long, val inputTokens: Long, val outputTokens: Long, val removed: Boolean, val status: String)
data class WorkflowStateDto(val status: String, val lifecycle: String)
data class UsageSummaryDto(val namespaceId: String, val observedAt: String, val total: UsageFiguresDto, val byWorkflow: Map<String, WorkflowUsageDto>, val unavailableWorkflowIds: List<String>, val workflowStates: Map<String, WorkflowStateDto>)
