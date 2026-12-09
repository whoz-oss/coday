package io.whozoss.agentos.caseDebugExport

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseOutcome
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.time.Instant
import java.util.UUID

/** Unit tests for [CaseDebugTimeline]: every stored event is rendered, raw tool arguments, failures, cut texts. */
class CaseDebugTimelineUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val parentId = UUID.randomUUID()
        val case =
            Case(
                metadata = EntityMetadata(created = Instant.parse("2026-12-01T10:00:00Z")),
                namespaceId = namespaceId,
                title = "Build the page",
                status = CaseStatus.IDLE,
                parentCaseId = parentId,
            )
        val at = Instant.parse("2026-12-01T10:01:00Z")
        val user = Actor(id = UUID.randomUUID().toString(), displayName = "Alice", role = ActorRole.USER)

        "the header names the case, its parent, its status and the number of events" {
            val markdown = CaseDebugTimeline.render(case, emptyList())

            markdown shouldContain "# Timeline of \"Build the page\""
            markdown shouldContain "- Case: `${case.id}`"
            markdown shouldContain "- Parent case: `$parentId`"
            markdown shouldContain "- Status: IDLE"
            markdown shouldContain "- Stored events: 0"
            markdown shouldContain "_No stored events._"
        }

        "a tool call shows the arguments exactly as the model sent them, and a failed result is flagged" {
            val builderId = UUID.randomUUID()
            val running =
                AgentRunningEvent(namespaceId = namespaceId, caseId = case.id, timestamp = at, agentId = builderId, agentName = "Builder")
            val request =
                ToolRequestEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    timestamp = at,
                    toolRequestId = "call-1",
                    toolName = "case-exchange__editFiles",
                    args = """{"edits": "[{\"path\":\"a.txt\"}]"}""",
                    roundText = "I will edit the file.",
                    agentId = builderId,
                )
            val response =
                ToolResponseEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    timestamp = at,
                    toolRequestId = "call-1",
                    toolName = "case-exchange__editFiles",
                    output = MessageContent.Text("Error executing tool: Cannot deserialize value"),
                    success = false,
                    durationMs = 12,
                )

            val markdown = CaseDebugTimeline.render(case, listOf(running, request, response))

            markdown shouldContain "Tool call · case-exchange__editFiles · agent Builder (`$builderId`)"
            markdown shouldContain """{"edits": "[{\"path\":\"a.txt\"}]"}"""
            markdown shouldContain "> I will edit the file.\n\n- Arguments, as received from the model:"
            markdown shouldContain "Tool result · case-exchange__editFiles · **FAILED** · 12 ms"
            markdown shouldContain "Error executing tool: Cannot deserialize value"
            markdown shouldContain "`event ${request.id}`"
        }

        "warnings, the tool round limit and a sub-case that failed are all in the timeline" {
            val events =
                listOf(
                    WarnEvent(namespaceId = namespaceId, caseId = case.id, timestamp = at, message = "No ToolCallback found for tool name: GH_PLACEHOLDER"),
                    AgentFinishedEvent(
                        namespaceId = namespaceId,
                        caseId = case.id,
                        timestamp = at,
                        agentId = UUID.randomUUID(),
                        agentName = "Builder",
                        llmModel = "gpt-x",
                        maxIterationsReached = 20,
                    ),
                    SubCaseFinishedEvent(
                        namespaceId = namespaceId,
                        caseId = case.id,
                        timestamp = at,
                        delegationId = UUID.randomUUID(),
                        toolRequestId = "call-2",
                        subCaseId = UUID.randomUUID(),
                        agentName = "Tester",
                        outcome = SubCaseOutcome.TIMEOUT,
                    ),
                )

            val markdown = CaseDebugTimeline.render(case, events)

            markdown shouldContain "**Warning**"
            markdown shouldContain "GH_PLACEHOLDER"
            markdown shouldContain "Agent finished · Builder · gpt-x"
            markdown shouldContain "**Stopped at the tool round limit (20)**"
            markdown shouldContain "Sub-case finished · Tester"
            markdown shouldContain "TIMEOUT"
        }

        "a re-run message names the message it replaces" {
            val replaced = UUID.randomUUID()
            val message =
                MessageEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    timestamp = at,
                    actor = user,
                    content = listOf(MessageContent.Text("Try again")),
                    rerunOf = replaced,
                )

            CaseDebugTimeline.render(case, listOf(message)) shouldContain "Message · USER Alice · re-run of `$replaced`"
        }

        "a long text is cut, with how much was left out" {
            val message =
                MessageEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    timestamp = at,
                    actor = user,
                    content = listOf(MessageContent.Text("x".repeat(50))),
                )

            val markdown = CaseDebugTimeline.render(case, listOf(message), maxTextChars = 10)

            markdown shouldContain "x".repeat(10) + "\n[… 40 more characters, full text in events.jsonl]"
            markdown shouldNotContain "x".repeat(11)
        }

        "a message cut inside its own code block cannot swallow the entries after it" {
            val message =
                MessageEvent(
                    namespaceId = namespaceId,
                    caseId = case.id,
                    timestamp = at,
                    actor = user,
                    content = listOf(MessageContent.Text("### Plan\n```kotlin\n" + "val x = 1\n".repeat(20) + "```")),
                )
            val warning = WarnEvent(namespaceId = namespaceId, caseId = case.id, timestamp = at, message = "Run aborted")

            val markdown = CaseDebugTimeline.render(case, listOf(message, warning), maxTextChars = 40)

            // The text sits in a fence longer than its own backticks, so the heading and the open block stay inside it.
            markdown shouldContain "````text\n### Plan\n```kotlin"
            markdown shouldContain "full text in events.jsonl]\n````"
            markdown shouldContain "· **Warning**"
            markdown.lines().count { it.startsWith("### $at") } shouldBe 2
        }

        "a fence is longer than any run of backticks in its text" {
            CaseDebugTimeline.fence("a ``` b", "json") shouldBe "````json\na ``` b\n````"
            CaseDebugTimeline.fence("plain", "") shouldBe "```\nplain\n```"
        }
    })
