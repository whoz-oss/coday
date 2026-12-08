package io.whozoss.agentos.caseDebugExport

import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.SubCaseFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseOutcome
import io.whozoss.agentos.sdk.caseEvent.SubCaseStartedEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import java.time.Instant
import java.util.UUID

/**
 * What looks wrong in a case, read from its stored events: the "Anomalies" section of a case debug export, the first
 * place a reader goes to.
 *
 * It only points: each anomaly names the case and, when there is one, the event to look at in the timeline. It
 * judges nothing the events do not say (a tool call without a result may be one still running when the export was
 * taken: the summary says so).
 *
 * Pure: no Spring, no clock.
 */
object CaseDebugAnomalies {
    enum class Kind {
        CASE_ENDED_BADLY,
        WARNING,
        ERROR,
        TOOL_FAILED,
        TOOL_WITHOUT_RESULT,
        TOOL_ROUND_LIMIT,
        SUB_CASE_NOT_SUCCESSFUL,
        SUB_CASE_WITHOUT_END,
    }

    data class Anomaly(
        val caseId: UUID,
        val kind: Kind,
        val summary: String,
        val eventId: UUID? = null,
        val timestamp: Instant? = null,
    )

    /** Longest summary, in characters: the timeline holds the full text. */
    private const val SUMMARY_CHARS = 300

    fun detect(
        case: Case,
        events: List<CaseEvent>,
    ): List<Anomaly> {
        val caseId = case.id
        val answered = events.filterIsInstance<ToolResponseEvent>().mapTo(HashSet()) { it.toolRequestId }
        val ended = events.filterIsInstance<SubCaseFinishedEvent>().mapTo(HashSet()) { it.delegationId }

        fun at(
            event: CaseEvent,
            kind: Kind,
            summary: String,
        ) = Anomaly(caseId, kind, short(summary), event.id, event.timestamp)

        val fromEvents =
            events.mapNotNull { event ->
                when (event) {
                    is WarnEvent -> at(event, Kind.WARNING, event.message)
                    is ErrorEvent -> at(event, Kind.ERROR, listOfNotNull(event.errorCode, event.message).joinToString(": "))
                    is ToolResponseEvent ->
                        if (event.success) null else at(event, Kind.TOOL_FAILED, "${event.toolName}: ${outputText(event)}")
                    is ToolRequestEvent ->
                        if (event.toolRequestId in answered) {
                            null
                        } else {
                            at(event, Kind.TOOL_WITHOUT_RESULT, "${event.toolName}: no result stored (still running, or lost)")
                        }
                    is AgentFinishedEvent ->
                        event.maxIterationsReached?.let {
                            at(event, Kind.TOOL_ROUND_LIMIT, "${event.agentName} stopped at the tool round limit ($it)")
                        }
                    is SubCaseFinishedEvent ->
                        if (event.outcome == SubCaseOutcome.SUCCESS) {
                            null
                        } else {
                            val error = event.errorType?.let { " ($it)" }.orEmpty()
                            at(event, Kind.SUB_CASE_NOT_SUCCESSFUL, "${event.agentName} in ${event.subCaseId}: ${event.outcome}$error")
                        }
                    is SubCaseStartedEvent ->
                        if (event.delegationId in ended) {
                            null
                        } else {
                            at(event, Kind.SUB_CASE_WITHOUT_END, "${event.agentName} in ${event.subCaseId}: no end stored")
                        }
                    else -> null
                }
            }
        val status =
            if (case.status == CaseStatus.ERROR || case.status == CaseStatus.KILLED) {
                listOf(Anomaly(caseId, Kind.CASE_ENDED_BADLY, "The case is ${case.status}"))
            } else {
                emptyList()
            }
        return status + fromEvents
    }

    private fun outputText(event: ToolResponseEvent): String =
        when (val output = event.output) {
            is MessageContent.Text -> output.content
            else -> output::class.simpleName.orEmpty()
        }

    private fun short(text: String): String {
        val oneLine = text.replace(Regex("\\s+"), " ").trim()
        return if (oneLine.length <= SUMMARY_CHARS) oneLine else oneLine.take(SUMMARY_CHARS) + "…"
    }
}
