package io.whozoss.factory.workflow.domain

import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonValue

enum class HumanWaitState(@get:JsonValue val wire: String) {
    WAITING("waiting"),
    ANSWERED("answered"),
    INTERRUPTED("interrupted"),
}

data class HumanWaitsResponseDto(val waits: List<HumanWaitDto>, val unreadableCaseIds: List<String>)

/** One wait derived from durable AgentOS events, for observability only; never a step or a case. */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class HumanWaitDto(
    val questionEventId: String,
    val caseId: String,
    val attemptId: String,
    val attemptNumber: Int,
    val stepId: String,
    val executionId: String?,
    val agentName: String,
    val questionType: String,
    val question: String,
    val startedAt: String,
    val endedAt: String?,
    val state: HumanWaitState,
    val answerEventId: String?,
)
