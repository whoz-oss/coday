package io.whozoss.agentos.caseDebugExport

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.delegation.DelegationTool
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
        DELEGATION_FAILED,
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
            events.flatMap { event ->
                when (event) {
                    is ToolResponseEvent ->
                        buildList {
                            if (!event.success) add(at(event, Kind.TOOL_FAILED, "${event.toolName}: ${outputText(event)}"))
                            if (event.toolName == DelegationTool.TOOL_NAME) {
                                failedDelegations(event, ended).forEach { add(at(event, Kind.DELEGATION_FAILED, it)) }
                            }
                        }
                    else -> listOfNotNull(fromEvent(event, answered, ended, ::at))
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

    /** The anomaly one event shows by itself, if any (tool results are read by [detect]). */
    private fun fromEvent(
        event: CaseEvent,
        answered: Set<String>,
        ended: Set<UUID>,
        at: (CaseEvent, Kind, String) -> Anomaly,
    ): Anomaly? =
        when (event) {
            is WarnEvent -> at(event, Kind.WARNING, event.message)
            is ErrorEvent -> at(event, Kind.ERROR, listOfNotNull(event.errorCode, event.message).joinToString(": "))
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

    /**
     * The delegations of a `delegate` call that failed without a sub-case end to show it: typically a sub-case that
     * could not even start. The call itself succeeds when one of its delegations does, so nothing else reports them.
     * A delegation that started reports its own end ([SubCaseFinishedEvent]): it is not repeated here.
     */
    private fun failedDelegations(
        event: ToolResponseEvent,
        ended: Set<UUID>,
    ): List<String> {
        val results = (event.output as? MessageContent.Text)?.content?.let { runCatching { json.readTree(it) }.getOrNull() }
        if (results == null || !results.isArray) return emptyList()
        return results
            .filter { it.path("success").isBoolean && !it.path("success").booleanValue() }
            .filter { result -> textOf(result, "delegationId")?.let { runCatching { UUID.fromString(it) }.getOrNull() } !in ended }
            .map { result ->
                listOfNotNull(textOf(result, "agentName") ?: "unknown agent", textOf(result, "errorType"), textOf(result, "error"))
                    .joinToString(": ")
            }
    }

    private fun textOf(
        node: JsonNode,
        field: String,
    ): String? = node.path(field).takeIf { it.isTextual }?.textValue()

    private val json = ObjectMapper()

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
