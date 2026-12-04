package io.whozoss.agentos.casePlugin

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseStatusEvent
import io.whozoss.agentos.sdk.caseEvent.ConfirmationResolvedEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEvent
import io.whozoss.agentos.sdk.caseEvent.IntentionGeneratedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.SubCaseOutcome
import io.whozoss.agentos.sdk.caseEvent.SubCaseStartedEvent
import io.whozoss.agentos.sdk.caseEvent.ThinkingEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.ToolSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.caseFlow.CaseStatus
import java.time.Instant
import java.util.UUID

/** Unit tests for [CaseTranscriptMarkdown]: the conversational rule, the header and the exclusion of technical events. */
class CaseTranscriptMarkdownUnitSpec :
    StringSpec({
        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val link = "/agentos/home?ns=$namespaceId&case=$caseId"
        val createdAt = Instant.parse("2026-01-02T03:04:05Z")
        val generatedAt = Instant.parse("2026-02-03T04:05:06Z")

        fun source(guestIds: Set<String> = emptySet()) =
            CaseTranscriptMarkdown.TranscriptSource(
                title = "Billing migration",
                namespaceName = "Finance",
                createdAt = createdAt,
                link = link,
                generatedAt = generatedAt,
                guestIds = guestIds,
            )

        fun at(second: Int): Instant = Instant.parse("2026-01-02T03:10:%02dZ".format(second))

        val alice = Actor(id = UUID.randomUUID().toString(), displayName = "Alice", role = ActorRole.USER)
        val agent = Actor(id = UUID.randomUUID().toString(), displayName = "Helper", role = ActorRole.AGENT)

        fun message(
            actor: Actor,
            vararg content: MessageContent,
            second: Int = 0,
            startsAgentTurn: Boolean = true,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            timestamp = at(second),
            actor = actor,
            content = content.toList(),
            startsAgentTurn = startsAgentTurn,
        )

        "the header holds the title, the namespace, the dates, the link and the notice" {
            val markdown = CaseTranscriptMarkdown.render(source(), emptyList())

            markdown shouldContain "# Transcript of \"Billing migration\""
            markdown shouldContain "- Source case: [Billing migration]($link)"
            markdown shouldContain "- Source namespace: Finance"
            markdown shouldContain "- Source case created: $createdAt"
            markdown shouldContain "- Transcript generated: $generatedAt"
            markdown shouldContain "> Conversation text only. Tool calls and tool outputs are not included."
        }

        "an empty conversation renders the header and a placeholder" {
            CaseTranscriptMarkdown.render(source(), emptyList()).trimEnd().endsWith("_No messages._") shouldBe true
        }

        "files that were not requested are said not to be copied, and no list is shown" {
            val markdown = CaseTranscriptMarkdown.render(source(), emptyList())

            markdown shouldContain "> The files of the source case were not copied. References to files in this conversation point to the source case."
            markdown shouldNotContain "## Files copied"
        }

        "files requested from a source that had none say so" {
            val markdown =
                CaseTranscriptMarkdown.render(
                    source().copy(files = CaseTranscriptMarkdown.TranscriptFiles.Copied(emptyList())),
                    emptyList(),
                )

            markdown shouldContain "## Files copied from the source case"
            markdown shouldContain "_The source case had no files._"
            markdown shouldNotContain "were not copied"
        }

        "the files copied are listed in the order given, a renamed one with the name it is stored under" {
            val markdown =
                CaseTranscriptMarkdown.render(
                    source().copy(
                        files =
                            CaseTranscriptMarkdown.TranscriptFiles.Copied(
                                listOf(
                                    CaseTranscriptMarkdown.CopiedFile("a.txt", "a.txt"),
                                    CaseTranscriptMarkdown.CopiedFile("docs/spec.md", "docs/spec.md"),
                                    CaseTranscriptMarkdown.CopiedFile("transcript.md", "previous-transcript.md"),
                                ),
                            ),
                    ),
                    listOf(message(alice, MessageContent.Text("Hello"))),
                )

            val lines =
                listOf(
                    "- `a.txt`",
                    "- `docs/spec.md`",
                    "- `transcript.md` (stored as `previous-transcript.md`)",
                )
            val positions = lines.map { markdown.indexOf(it) }
            positions.all { it >= 0 } shouldBe true
            positions shouldBe positions.sorted()
            // The section sits between the header and the conversation.
            (markdown.indexOf("## Files copied") < markdown.indexOf("**Alice**")) shouldBe true
            (markdown.indexOf("> Conversation text only") < markdown.indexOf("## Files copied")) shouldBe true
        }

        "user, agent and team messages, a question with options, an answer, a warning and an error come in input order" {
            val question =
                QuestionEvent(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    timestamp = at(2),
                    agentId = UUID.randomUUID(),
                    agentName = "Helper",
                    question = "Which one?",
                    options = listOf("a", "b"),
                )
            val events =
                listOf(
                    message(alice, MessageContent.Text("Hello"), second = 0),
                    message(agent, MessageContent.Text("Hi Alice"), second = 1),
                    question,
                    AnswerEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        timestamp = at(3),
                        questionId = question.id,
                        actor = alice,
                        answer = "b",
                    ),
                    message(alice, MessageContent.Text("A team remark"), second = 4, startsAgentTurn = false),
                    WarnEvent(namespaceId = namespaceId, caseId = caseId, timestamp = at(5), message = "careful"),
                    ErrorEvent(namespaceId = namespaceId, caseId = caseId, timestamp = at(6), message = "broken"),
                )

            val markdown = CaseTranscriptMarkdown.render(source(), events)

            val expected =
                listOf(
                    "**Alice** · ${at(0)}\nHello",
                    "**Helper** · ${at(1)}\nHi Alice",
                    "**Helper (question)** · ${at(2)}\nWhich one?\nOptions: a, b",
                    "**Alice** · ${at(3)}\nb",
                    "**Alice** · ${at(4)}\nA team remark",
                    "**Warning** · ${at(5)}\ncareful",
                    "**Error** · ${at(6)}\nbroken",
                )
            val positions = expected.map { markdown.indexOf(it) }
            positions.all { it >= 0 } shouldBe true
            positions shouldBe positions.sorted()
        }

        "a guest author gets a suffix, the agent of the same name does not" {
            val guest = Actor(id = UUID.randomUUID().toString().uppercase(), displayName = "Gus", role = ActorRole.USER)
            val markdown =
                CaseTranscriptMarkdown.render(
                    source(guestIds = setOf(guest.id.lowercase())),
                    listOf(message(guest, MessageContent.Text("hi"))),
                )

            markdown shouldContain "**Gus (Guest)**"
        }

        "an image and an audio part are replaced by a marker" {
            val markdown =
                CaseTranscriptMarkdown.render(
                    source(),
                    listOf(
                        message(
                            alice,
                            MessageContent.Text("see"),
                            MessageContent.Image(content = "BASE64-DATA", mimeType = "image/png"),
                            MessageContent.Audio(path = "voice/secret-name.webm", mimeType = "audio/webm"),
                        ),
                    ),
                )

            markdown shouldContain "see\n[image]\n[audio]"
            markdown shouldNotContain "BASE64-DATA"
            markdown shouldNotContain "secret-name"
        }

        "tool calls, tool outputs and every orchestration event leave no trace, neither content nor type" {
            val toolRequestId = "req-1"
            val events =
                listOf(
                    message(alice, MessageContent.Text("visible")),
                    ToolRequestEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        toolRequestId = toolRequestId,
                        toolName = "SECRET_TOOL",
                        args = "SECRET-ARG",
                    ),
                    ToolResponseEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        toolRequestId = toolRequestId,
                        toolName = "SECRET_TOOL",
                        output = MessageContent.Text("SECRET-OUTPUT"),
                    ),
                    ToolSelectedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), toolName = "SELECTED_TOOL"),
                    IntentionGeneratedEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        agentId = UUID.randomUUID(),
                        intention = "SECRET-INTENTION",
                        toolName = "INTENT_TOOL",
                    ),
                    ThinkingEvent(namespaceId = namespaceId, caseId = caseId),
                    AgentSelectedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "AGENT-SELECTED-NAME"),
                    AgentRunningEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "AGENT-RUNNING-NAME"),
                    AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = UUID.randomUUID(), agentName = "AGENT-FINISHED-NAME"),
                    CaseStatusEvent(metadata = io.whozoss.agentos.sdk.entity.EntityMetadata(), namespaceId = namespaceId, caseId = caseId, status = CaseStatus.IDLE),
                    PendingConfirmationEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        toolRequestId = toolRequestId,
                        toolName = "PENDING_TOOL",
                        inputJson = "SECRET-INPUT-JSON",
                    ),
                    ConfirmationResolvedEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        pendingEventId = UUID.randomUUID(),
                        confirmed = true,
                        resultText = "SECRET-RESULT",
                    ),
                    SubCaseStartedEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        delegationId = UUID.randomUUID(),
                        toolRequestId = toolRequestId,
                        subCaseId = UUID.randomUUID(),
                        agentName = "SUBCASE-AGENT",
                        task = "SECRET-TASK",
                        resumed = false,
                    ),
                    SubCaseFinishedEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        delegationId = UUID.randomUUID(),
                        toolRequestId = toolRequestId,
                        subCaseId = UUID.randomUUID(),
                        agentName = "SUBCASE-AGENT",
                        outcome = SubCaseOutcome.SUCCESS,
                    ),
                )

            val markdown = CaseTranscriptMarkdown.render(source(), events)

            markdown shouldContain "visible"
            listOf(
                "SECRET",
                "SELECTED_TOOL",
                "INTENT_TOOL",
                "AGENT-SELECTED-NAME",
                "AGENT-RUNNING-NAME",
                "AGENT-FINISHED-NAME",
                "PENDING_TOOL",
                "SUBCASE-AGENT",
                "ToolRequest",
                "ToolResponse",
                "TOOL_REQUEST",
                "TOOL_RESPONSE",
            ).forEach { markdown shouldNotContain it }
        }
    })
