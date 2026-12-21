package io.whozoss.agentos.agent

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.data.forAll
import io.kotest.data.row
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import io.whozoss.agentos.caseFlow.SessionContextKeys
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentRunningEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.user.User
import io.whozoss.agentos.workflow.AgentLoopAct
import io.whozoss.agentos.workflow.AgentLoopPayload
import io.whozoss.agentos.workflow.LoopRunContext
import io.whozoss.agentos.workflow.LoopRunOutcome
import io.whozoss.agentos.workflow.LoopWorkflowRunnerService
import kotlinx.coroutines.flow.toList
import org.slf4j.LoggerFactory
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.util.UUID

/**
 * Unit tests for [AgentLoop].
 *
 * AgentLoop reads its payload from the `flowConfiguration` of the last user message's session context when there
 * is one, and from [AgentLoop.loopConfig] (set at construction from [AgentConfig.loopConfig]) otherwise.
 * Message content is ignored for payload resolution.
 * These tests cover payload resolution and the mapping of [LoopRunOutcome] to case events.
 * The workflow itself is covered by [LoopWorkflowRunnerUnitSpec].
 */
class AgentLoopUnitSpec :
    StringSpec({

        val objectMapper = jacksonObjectMapper()
        val namespaceId: UUID = UUID.randomUUID()
        val caseId: UUID = UUID.randomUUID()

        val validPayloadJson =
            """
            {
                "search": {
                    "tool": "SearchTalents",
                    "params": {"talentId": ["6ac76692a909eaaae0b078d6"], "resolveTargets": ["MANAGER"], "next": null}
                },
                "act": {"agentName": "ProfileCaretaker", "promptTemplate": "This talent has not completed their profile. As their manager, I need you to help me review and improve it."}
            }
            """.trimIndent()

        val validLoopConfig: JsonNode = objectMapper.readTree(validPayloadJson)

        val completed =
            LoopRunOutcome.Completed(
                searchTool = "SearchTalents",
                returned = 1,
                totalCount = 1,
                hasMorePages = false,
                startedCaseIds = listOf(UUID.randomUUID()),
                unknownUser = 0,
                noAgentAccess = 0,
                failed = 0,
                overLimit = 0,
                maxItems = 50,
                targetAgent = "ProfileCaretaker",
                interrupted = false,
            )

        // -------------------------------------------------------------------------
        // Helpers
        // -------------------------------------------------------------------------

        fun runnerReturning(outcome: LoopRunOutcome): LoopWorkflowRunnerService =
            mockk<LoopWorkflowRunnerService>().also { coEvery { it.run(any(), any(), any()) } returns outcome }

        fun agent(
            runner: LoopWorkflowRunnerService = runnerReturning(completed),
            name: String = "loop-agent",
            resolvedTools: Collection<StandardTool<*>> = emptyList(),
            triggerUser: User? = null,
            loopConfig: JsonNode? = validLoopConfig,
        ) = AgentLoop(
            metadata = EntityMetadata(id = UUID.randomUUID()),
            name = name,
            objectMapper = objectMapper,
            runner = runner,
            resolvedTools = resolvedTools,
            triggerUser = triggerUser,
            loopConfig = loopConfig,
        )

        fun userMessage(
            text: String = "start",
            sessionContext: Map<String, Any?>? = null,
        ) = MessageEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            actor = Actor(id = "user-1", displayName = "Alice", role = ActorRole.USER),
            content = listOf(MessageContent.Text(text)),
            sessionContext = sessionContext,
        )

        fun agentMessage(text: String) =
            MessageEvent(
                namespaceId = namespaceId,
                caseId = caseId,
                actor = Actor(id = "agent-1", displayName = "loop-agent", role = ActorRole.AGENT),
                content = listOf(MessageContent.Text(text)),
            )

        fun List<CaseEvent>.warnMessage(): String = filterIsInstance<WarnEvent>().single().message

        // -------------------------------------------------------------------------
        // Completed outcome
        // -------------------------------------------------------------------------

        "completed run emits AgentRunningEvent, summary MessageEvent then AgentFinishedEvent" {
            val emitted = agent().run(listOf(userMessage())).toList()

            emitted shouldHaveSize 3
            emitted[0].shouldBeInstanceOf<AgentRunningEvent>()
            val summary = emitted[1].shouldBeInstanceOf<MessageEvent>()
            summary.actor.role shouldBe ActorRole.AGENT
            (summary.content.single() as MessageContent.Text).content shouldContain "Started 1 case(s)"
            emitted[2].shouldBeInstanceOf<AgentFinishedEvent>()
        }

        "payload from loopConfig is passed to the runner with the case context" {
            val runner = runnerReturning(completed)
            val user =
                User(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    externalId = "ext-trigger",
                    email = "t@example.com",
                )
            val payloadSlot = slot<AgentLoopPayload>()
            val contextSlot = slot<LoopRunContext>()

            agent(runner = runner, name = "my-loop", triggerUser = user)
                .run(listOf(userMessage()))
                .toList()

            coVerify { runner.run(capture(payloadSlot), capture(contextSlot), any()) }
            payloadSlot.captured.search.tool shouldBe "SearchTalents"
            payloadSlot.captured.act shouldBe
                AgentLoopAct(
                    "ProfileCaretaker",
                    "This talent has not completed their profile. As their manager, I need you to help me review and improve it.",
                )
            contextSlot.captured.namespaceId shouldBe namespaceId
            contextSlot.captured.caseId shouldBe caseId
            contextSlot.captured.agentName shouldBe "my-loop"
            contextSlot.captured.triggerUser shouldBe user
        }

        "unknown fields in loopConfig are ignored" {
            val runner = runnerReturning(completed)
            val withExtraFields =
                objectMapper.readTree(
                    """
                    {"search": {"tool": "SearchTalents", "params": {}, "version": 0},
                     "act": {"agentName": "ProfileCaretaker", "promptTemplate": "This talent has not completed their profile. As their manager, I need you to help me review and improve it.", "note": "x"}}
                    """.trimIndent(),
                )

            agent(runner = runner, loopConfig = withExtraFields).run(listOf(userMessage())).toList()

            coVerify(
                exactly = 1,
            ) {
                runner.run(
                    match { it.search.tool == "SearchTalents" && it.act.agentName == "ProfileCaretaker" },
                    any(),
                    any(),
                )
            }
        }

        // -------------------------------------------------------------------------
        // Aborted outcome
        // -------------------------------------------------------------------------

        "aborted run emits a WarnEvent carrying the reason" {
            val emitted =
                agent(
                    runner =
                        runnerReturning(
                            LoopRunOutcome.Aborted(
                                reason = "Search tool 'X' is not available",
                                logReason = "Search tool 'X' is not available",
                            ),
                        ),
                ).run(listOf(userMessage()))
                    .toList()

            emitted shouldHaveSize 3
            emitted[0].shouldBeInstanceOf<AgentRunningEvent>()
            emitted.warnMessage() shouldContain "Search tool 'X' is not available"
            emitted[2].shouldBeInstanceOf<AgentFinishedEvent>()
        }

        "an aborted run shows the reason to the user and logs only the logReason: tool output never reaches the logs" {
            val marker = "HR-DATA-MARKER-Jane-Doe-salary-91000"
            val outcome =
                LoopRunOutcome.Aborted(
                    reason = "Search tool 'X' returned a failure: $marker",
                    logReason = "Search tool 'X' returned a failure (BACKEND_ERROR, output ${marker.length} chars)",
                )
            val logger = LoggerFactory.getLogger(AgentLoop::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            val emitted =
                try {
                    agent(runner = runnerReturning(outcome)).run(listOf(userMessage())).toList()
                } finally {
                    logger.detachAppender(appender)
                    appender.stop()
                }

            emitted.warnMessage() shouldContain marker
            val logged = appender.list.filter { it.level.isGreaterOrEqual(Level.INFO) }
            logged.any { it.formattedMessage.contains("aborted: Search tool 'X' returned a failure (BACKEND_ERROR") } shouldBe true
            logged.forEach { it.formattedMessage shouldNotContain marker }
        }

        "an unparseable payload quotes its values to the user but not in the logs above DEBUG" {
            val marker = "PAYLOAD-VALUE-MARKER-4242"
            // act must be an object: a string makes Jackson fail, and its error message may quote the value
            val invalid =
                objectMapper.readTree(
                    """{"search": {"tool": "T", "params": {}}, "act": "$marker"}""",
                )
            val logger = LoggerFactory.getLogger(AgentLoop::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            logger.addAppender(appender)
            val emitted =
                try {
                    agent(loopConfig = invalid).run(listOf(userMessage())).toList()
                } finally {
                    logger.detachAppender(appender)
                    appender.stop()
                }

            emitted.filterIsInstance<WarnEvent>() shouldHaveSize 1
            // the user-facing text is allowed to quote what Jackson quoted, the logs are not
            appender.list.any { it.level == Level.ERROR } shouldBe true
            appender.list
                .filter { it.level.isGreaterOrEqual(Level.INFO) }
                .forEach {
                    it.formattedMessage shouldNotContain marker
                    // the throwable of an ERROR line would carry the message through its stack trace
                    (it.throwableProxy?.message ?: "") shouldNotContain marker
                }
        }

        // -------------------------------------------------------------------------
        // Missing / invalid loopConfig
        // -------------------------------------------------------------------------

        "no loopConfig emits a WarnEvent and does not call the runner" {
            val runner = runnerReturning(completed)

            val emitted = agent(runner = runner, loopConfig = null).run(listOf(userMessage())).toList()

            emitted shouldHaveSize 3
            emitted[0].shouldBeInstanceOf<AgentRunningEvent>()
            emitted[1].shouldBeInstanceOf<WarnEvent>()
            emitted.warnMessage() shouldContain "No flowConfiguration in the context"
            emitted.warnMessage() shouldContain "no loopConfig"
            emitted[2].shouldBeInstanceOf<AgentFinishedEvent>()
            coVerify(exactly = 0) { runner.run(any(), any(), any()) }
        }

        "invalid loopConfig emits a WarnEvent and does not call the runner" {
            val runner = runnerReturning(completed)
            val invalid = objectMapper.readTree("""{"note": "not a payload"}""")

            val emitted = agent(runner = runner, loopConfig = invalid).run(listOf(userMessage())).toList()

            emitted shouldHaveSize 3
            emitted[0].shouldBeInstanceOf<AgentRunningEvent>()
            emitted[1].shouldBeInstanceOf<WarnEvent>()
            emitted[2].shouldBeInstanceOf<AgentFinishedEvent>()
            coVerify(exactly = 0) { runner.run(any(), any(), any()) }
        }

        // -------------------------------------------------------------------------
        // flowConfiguration in the context of the triggering message
        // -------------------------------------------------------------------------

        fun contextPayload(
            tool: String = "searchAgentUsers",
            agentName: String = "ContextAgent",
        ): Map<String, Any?> =
            mapOf(
                "search" to mapOf("tool" to tool, "params" to mapOf("agentConfigId" to "abc")),
                "act" to mapOf("agentName" to agentName, "prompt" to "Hello from the context"),
            )

        "flowConfiguration in the last user message context takes precedence over loopConfig" {
            val runner = runnerReturning(completed)
            val payloadSlot = slot<AgentLoopPayload>()
            val context = mapOf(SessionContextKeys.FLOW_CONFIGURATION to contextPayload())

            agent(runner = runner).run(listOf(userMessage(sessionContext = context))).toList()

            coVerify { runner.run(capture(payloadSlot), any(), any()) }
            payloadSlot.captured.search.tool shouldBe "searchAgentUsers"
            payloadSlot.captured.search.params shouldBe objectMapper.readTree("""{"agentConfigId": "abc"}""")
            payloadSlot.captured.act shouldBe AgentLoopAct("ContextAgent", "Hello from the context")
        }

        "an invalid flowConfiguration in the context aborts with a WarnEvent, even with a valid loopConfig" {
            val runner = runnerReturning(completed)
            val context = mapOf(SessionContextKeys.FLOW_CONFIGURATION to mapOf("note" to "not a payload"))

            val emitted = agent(runner = runner).run(listOf(userMessage(sessionContext = context))).toList()

            emitted shouldHaveSize 3
            emitted.warnMessage() shouldContain "flowConfiguration of the triggering message"
            coVerify(exactly = 0) { runner.run(any(), any(), any()) }
        }

        "a blank search tool or act agentName in the context aborts with a WarnEvent" {
            val runner = runnerReturning(completed)

            forAll(
                row(contextPayload(tool = " "), "search.tool"),
                row(contextPayload(agentName = ""), "act.agentName"),
            ) { payload, field ->
                val context = mapOf(SessionContextKeys.FLOW_CONFIGURATION to payload)

                agent(runner = runner).run(listOf(userMessage(sessionContext = context))).toList().warnMessage() shouldContain field
            }

            coVerify(exactly = 0) { runner.run(any(), any(), any()) }
        }

        "flowConfiguration given as nested maps, as after persistence, is parsed" {
            val runner = runnerReturning(completed)

            // what a case event reloaded from the store holds: plain maps and lists all the way down
            @Suppress("UNCHECKED_CAST")
            val persisted =
                objectMapper.readValue(
                    objectMapper.writeValueAsString(mapOf(SessionContextKeys.FLOW_CONFIGURATION to contextPayload())),
                    Map::class.java,
                ) as Map<String, Any?>

            agent(runner = runner, loopConfig = null).run(listOf(userMessage(sessionContext = persisted))).toList()

            coVerify(exactly = 1) { runner.run(match { it.search.tool == "searchAgentUsers" }, any(), any()) }
        }

        "only the last user message is read for flowConfiguration" {
            val runner = runnerReturning(completed)
            val older = userMessage(sessionContext = mapOf(SessionContextKeys.FLOW_CONFIGURATION to contextPayload(agentName = "Older")))
            val last = userMessage(sessionContext = mapOf(SessionContextKeys.FLOW_CONFIGURATION to contextPayload(agentName = "Last")))

            agent(runner = runner).run(listOf(older, agentMessage("ok"), last)).toList()

            coVerify(exactly = 1) { runner.run(match { it.act.agentName == "Last" }, any(), any()) }
        }

        // -------------------------------------------------------------------------
        // Interruption and invariants
        // -------------------------------------------------------------------------

        "shouldContinue=false emits only AgentFinishedEvent and does not call the runner" {
            val runner = runnerReturning(completed)

            val emitted = agent(runner = runner).run(listOf(userMessage()), shouldContinue = { false }).toList()

            emitted shouldHaveSize 1
            emitted[0].shouldBeInstanceOf<AgentFinishedEvent>()
            coVerify(exactly = 0) { runner.run(any(), any(), any()) }
        }

        "empty event list throws IllegalArgumentException" {
            shouldThrow<IllegalArgumentException> {
                agent().run(emptyList()).toList()
            }
        }

        "AgentFinishedEvent carries agent identity and no llmProvider" {
            val loop = agent(name = "my-loop")

            val finished = loop.run(listOf(userMessage())).toList().last() as AgentFinishedEvent

            finished.agentName shouldBe "my-loop"
            finished.agentId shouldBe loop.id
            finished.llmProvider shouldBe null
            finished.llmModel shouldBe null
        }

        "all events carry the case namespaceId and caseId" {
            agent().run(listOf(userMessage())).toList().forEach { event ->
                event.namespaceId shouldBe namespaceId
                event.caseId shouldBe caseId
            }
        }

        "AgentRunningEvent carries null llmProvider and llmModel" {
            val running = agent().run(listOf(userMessage())).toList().first() as AgentRunningEvent

            running.llmProvider shouldBe null
            running.llmModel shouldBe null
        }

        "llmProvider and llmModel are sentinel values signalling no LLM usage" {
            val loop = agent()

            loop.llmProvider shouldBe AgentLoop.PROVIDER_NAME
            loop.llmModel shouldBe AgentLoop.MODEL_NAME
        }
    })
