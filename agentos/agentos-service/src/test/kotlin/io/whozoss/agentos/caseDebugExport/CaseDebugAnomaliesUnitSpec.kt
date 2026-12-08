package io.whozoss.agentos.caseDebugExport

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.caseDebugExport.CaseDebugAnomalies.Kind
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.delegation.DelegationTool
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.SubCaseFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseOutcome
import io.whozoss.agentos.sdk.caseEvent.SubCaseStartedEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import java.util.UUID

/** Unit tests for [CaseDebugAnomalies]: what is reported, and what a healthy case does not report. */
class CaseDebugAnomaliesUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val case = Case(namespaceId = namespaceId, status = CaseStatus.IDLE)

        fun request(id: String) =
            ToolRequestEvent(namespaceId = namespaceId, caseId = case.id, toolRequestId = id, toolName = "readFile", args = "{}")

        fun response(
            id: String,
            success: Boolean,
        ) = ToolResponseEvent(
            namespaceId = namespaceId,
            caseId = case.id,
            toolRequestId = id,
            toolName = "readFile",
            output = MessageContent.Text(if (success) "content" else "Error executing tool: no such file"),
            success = success,
        )

        fun started(delegationId: UUID) =
            SubCaseStartedEvent(
                namespaceId = namespaceId,
                caseId = case.id,
                delegationId = delegationId,
                toolRequestId = "delegate",
                subCaseId = UUID.randomUUID(),
                agentName = "Tester",
                task = "test it",
                resumed = false,
            )

        fun finished(
            delegationId: UUID,
            outcome: SubCaseOutcome,
        ) = SubCaseFinishedEvent(
            namespaceId = namespaceId,
            caseId = case.id,
            delegationId = delegationId,
            toolRequestId = "delegate",
            subCaseId = UUID.randomUUID(),
            agentName = "Tester",
            outcome = outcome,
        )

        "a healthy case reports nothing" {
            val delegation = UUID.randomUUID()
            val events = listOf(request("1"), response("1", true), started(delegation), finished(delegation, SubCaseOutcome.SUCCESS))

            CaseDebugAnomalies.detect(case, events).shouldBeEmpty()
        }

        "warnings, errors, failed tools, tools without result and the round limit are reported, in order" {
            val warn = WarnEvent(namespaceId = namespaceId, caseId = case.id, message = "Error during agent execution: No ToolCallback found")
            val error = ErrorEvent(namespaceId = namespaceId, caseId = case.id, message = "context too large", errorCode = "CONTEXT_TOO_LARGE")
            val limit = AgentFinishedEvent(namespaceId = namespaceId, caseId = case.id, agentId = UUID.randomUUID(), agentName = "Builder", maxIterationsReached = 20)
            val failedRequest = request("1")
            val failed = response("1", false)
            val pending = request("2")

            val anomalies = CaseDebugAnomalies.detect(case, listOf(warn, failedRequest, failed, pending, error, limit))

            anomalies.map { it.kind } shouldContainExactly
                listOf(Kind.WARNING, Kind.TOOL_FAILED, Kind.TOOL_WITHOUT_RESULT, Kind.ERROR, Kind.TOOL_ROUND_LIMIT)
            anomalies[0].eventId shouldBe warn.id
            anomalies[1].summary shouldBe "readFile: Error executing tool: no such file"
            anomalies[3].summary shouldBe "CONTEXT_TOO_LARGE: context too large"
        }

        "a sub-case that did not succeed, and one that never ended, are reported" {
            val timedOut = UUID.randomUUID()
            val open = UUID.randomUUID()

            val anomalies =
                CaseDebugAnomalies.detect(case, listOf(started(timedOut), finished(timedOut, SubCaseOutcome.TIMEOUT), started(open)))

            anomalies.map { it.kind } shouldContainExactly listOf(Kind.SUB_CASE_NOT_SUCCESSFUL, Kind.SUB_CASE_WITHOUT_END)
        }

        "a delegation that failed without a sub-case end is reported, even when the call succeeded" {
            val succeeded = UUID.randomUUID()
            val failedToStart = UUID.randomUUID()
            val timedOut = UUID.randomUUID()
            val output =
                """
                [
                  {"agentName": "Tester", "delegationId": "$succeeded", "success": true, "result": "ok"},
                  {"agentName": "Reviewer", "delegationId": "$failedToStart", "success": false,
                   "error": "Failed to start sub-case: no model", "errorType": "START_FAILED"},
                  {"agentName": "Writer", "delegationId": "$timedOut", "success": false, "errorType": "TIMEOUT"}
                ]
                """.trimIndent()
            val delegate =
                ToolResponseEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    toolRequestId = "delegate",
                    toolName = DelegationTool.TOOL_NAME,
                    output = MessageContent.Text(output),
                    success = true,
                )

            val anomalies =
                CaseDebugAnomalies.detect(
                    case,
                    listOf(
                        started(succeeded),
                        finished(succeeded, SubCaseOutcome.SUCCESS),
                        started(timedOut),
                        finished(timedOut, SubCaseOutcome.TIMEOUT),
                        delegate,
                    ),
                )

            // The timed-out delegation reports its own end; only the one that never started is added.
            anomalies.map { it.kind } shouldContainExactly listOf(Kind.SUB_CASE_NOT_SUCCESSFUL, Kind.DELEGATION_FAILED)
            anomalies.last().summary shouldBe "Reviewer: START_FAILED: Failed to start sub-case: no model"
            anomalies.last().eventId shouldBe delegate.id
        }

        "a case in error is reported first" {
            val anomalies = CaseDebugAnomalies.detect(case.copy(status = CaseStatus.ERROR), emptyList())

            anomalies.map { it.kind } shouldContainExactly listOf(Kind.CASE_ENDED_BADLY)
            anomalies.single().eventId shouldBe null
        }

        "a summary is one line and short" {
            val warn = WarnEvent(namespaceId = namespaceId, caseId = case.id, message = "line 1\nline 2 " + "y".repeat(400))

            val summary = CaseDebugAnomalies.detect(case, listOf(warn)).single().summary

            summary.startsWith("line 1 line 2 ") shouldBe true
            summary.length shouldBe 301
        }
    })
