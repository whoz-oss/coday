package io.whozoss.factory.workflow.service

import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.adapter.agentos.CaseEventView
import io.whozoss.factory.adapter.agentos.isThreadInterruption
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.AttemptContextEnvelope
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.HumanWaitDto
import io.whozoss.factory.workflow.domain.HumanWaitState
import io.whozoss.factory.workflow.domain.HumanWaitsResponseDto
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes.HUMAN_WAITS_UNAVAILABLE
import io.whozoss.factory.workflow.domain.workflowException
import mu.KotlinLogging
import org.springframework.stereotype.Service
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import java.time.Instant

@Service
class HumanWaitProjectionService(
    private val durableAgentAttemptService: DurableAgentAttemptService,
    private val adapter: AgentOsExecutionAdapter,
) {
    fun listHumanWaits(scope: TenantScope, namespaceId: String, workflowId: String, readerUserId: String): HumanWaitsResponseDto {
        val byCase = durableAgentAttemptService.findByWorkflow(scope, namespaceId, workflowId)
            .filter { it.caseId.isNotBlank() }
            .groupBy { it.caseId }
        val unreadableCaseIds = mutableListOf<String>()
        val waits = byCase.flatMap { (caseId, attempts) ->
            val events = try {
                adapter.persistedEventsAs(caseId, readerUserId).distinctBy { it.eventId }
            } catch (e: RestClientException) {
                if (isThreadInterruption(e)) {
                    Thread.currentThread().interrupt()
                    throw e
                }
                val status = (e as? RestClientResponseException)?.statusCode?.value()
                if (status !in unreadableStatuses) {
                    throw workflowException(HUMAN_WAITS_UNAVAILABLE, "AgentOS history could not be read; human waits are unavailable.")
                }
                logger.info { "AgentOS case $caseId is unreadable (HTTP $status)" }
                unreadableCaseIds.add(caseId)
                emptyList()
            }
            project(attempts, events)
        }
        return HumanWaitsResponseDto(
            waits.sortedWith(compareBy({ Instant.parse(it.startedAt) }, { it.questionEventId })),
            unreadableCaseIds.sorted(),
        )
    }

    private fun project(attempts: List<DurableAgentAttempt>, events: List<CaseEventView>): List<HumanWaitDto> {
        val orderedAttempts = attempts.sortedBy { it.startedAt ?: it.createdAt }
        val answers = events.mapNotNull { event ->
            event.answeredQuestionId?.let { it to Answer(event.eventId, timestamp(event)) }
        }.groupBy({ it.first }, { it.second }).mapValues { (_, answers) ->
            answers.minWith(compareBy<Answer>({ it.at == null }, { it.at }, { it.id }))
        }
        val questions = events.mapNotNull { event ->
            if (event.type != CaseEventView.QUESTION_EVENT) return@mapNotNull null
            val type = event.questionType ?: "FREE_TEXT"
            if (type !in questionTypes) return@mapNotNull null
            val at = timestamp(event) ?: return@mapNotNull null
            val attempt = orderedAttempts.lastOrNull { (it.startedAt ?: it.createdAt) <= at } ?: return@mapNotNull null
            if (attempt.completedAt?.isBefore(at) == true) return@mapNotNull null
            Question(event, type, at, attempt)
        }
        val latestByAttempt = questions.groupBy { it.attempt.attemptId }.mapValues { (_, questions) ->
            questions.maxWith(compareBy({ it.at }, { it.event.eventId })).event.eventId
        }
        return questions.map { (event, type, at, attempt) ->
            val answer = answers[event.eventId]
            val state = when {
                answer != null -> HumanWaitState.ANSWERED
                attempt.status == AgentAttemptStatus.WAITING_HUMAN &&
                    latestByAttempt[attempt.attemptId] == event.eventId -> HumanWaitState.WAITING
                else -> HumanWaitState.INTERRUPTED
            }
            val end = when (state) {
                HumanWaitState.ANSWERED -> answer?.at
                HumanWaitState.WAITING -> null
                HumanWaitState.INTERRUPTED -> attempt.completedAt
            }
            HumanWaitDto(
                questionEventId = event.eventId,
                caseId = attempt.caseId,
                attemptId = attempt.attemptId,
                attemptNumber = attempt.attemptNumber,
                stepId = attempt.stepId,
                executionId = attempt.contextEnvelope?.let {
                    runCatching { AttemptContextEnvelope.fromJson(it).inputs["stepExecutionId"] as? String }.getOrNull()
                },
                agentName = event.agentName ?: attempt.agentName,
                questionType = type,
                question = event.questionText.orEmpty(),
                startedAt = at.toString(),
                endedAt = end?.toString(),
                state = state,
                answerEventId = answer?.id,
            )
        }
    }

    private fun timestamp(event: CaseEventView): Instant? =
        event.timestamp?.let { runCatching { Instant.parse(it) }.getOrNull() }

    private data class Answer(val id: String, val at: Instant?)
    private data class Question(val event: CaseEventView, val type: String, val at: Instant, val attempt: DurableAgentAttempt)

    private companion object {
        val logger = KotlinLogging.logger {}
        val unreadableStatuses = setOf(401, 403, 404)
        val questionTypes = setOf("FREE_TEXT", "SINGLE_CHOICE", "OPEN_CHOICE")
    }
}
