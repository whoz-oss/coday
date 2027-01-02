package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.ConfirmationMode
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.flow.toList
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.tool.ToolCallback
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * AgentSimple cannot ask the user for a confirmation: a call that needs one must never run silently.
 */
class AgentSimpleConfirmationUnitSpec :
    StringSpec({
        timeout = 5000

        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val agentId = UUID.randomUUID()

        class ProbeTool(
            override val name: String,
            private val mode: ConfirmationMode = ConfirmationMode.NONE,
            private val effect: ToolEffect = ToolEffect.UNKNOWN,
            override val externalContent: Boolean = false,
        ) : StandardTool<Nothing> {
            val runs = AtomicInteger()
            override val description = "probe"
            override val inputSchema = """{"type":"object","properties":{}}"""
            override val version = "1"
            override val paramType: Class<Nothing>? = null

            override suspend fun getConfirmationMode(argsJson: String?, context: ToolContext?) = mode

            override fun getEffect(argsJson: String?, context: ToolContext?) = effect

            override suspend fun execute(input: Nothing?, context: ToolContext): ToolExecutionResult {
                runs.incrementAndGet()
                return ToolExecutionResult.success("ran $name")
            }
        }

        fun user(text: String = "do it") =
            MessageEvent(
                namespaceId = namespaceId,
                caseId = caseId,
                actor = Actor("u", "User", ActorRole.USER),
                content = listOf(MessageContent.Text(text)),
            )

        /** Runs [agent] over [history], calling [calls] in order from inside the streamed call; returns what the model read. */
        fun callAll(
            tools: List<StandardTool<*>>,
            calls: List<String>,
            history: List<CaseEvent> = listOf(user()),
            envelopeOn: Boolean = false,
            runsWithoutToolConfirmation: Boolean = false,
            prompts: MutableList<Prompt> = mutableListOf(),
        ): Pair<List<String>, List<CaseEvent>> {
            val returned = mutableListOf<String>()
            val callbacks = slot<List<ToolCallback>>()
            val prompt = slot<Prompt>()
            val client = mockk<ChatClient>(relaxed = true)
            val stream = mockk<ChatClient.StreamResponseSpec>(relaxed = true)
            every { client.prompt(capture(prompt)).tools(capture(callbacks)).toolContext(any()).stream() } answers {
                prompts += prompt.captured
                calls.forEach { name -> returned += callbacks.captured.first { it.toolDefinition.name() == name }.call("{}") }
                stream
            }
            every { stream.chatResponse() } returns chatResponseFlux("done")
            val agent =
                AgentSimple(
                    metadata = EntityMetadata(id = agentId),
                    name = "Simple",
                    chatClient = client,
                    tools = tools,
                    llmProvider = "p",
                    llmModel = "m",
                    envelope = ToolOutputEnvelope(envelopeOn),
                    runsWithoutToolConfirmation = runsWithoutToolConfirmation,
                )
            val events = kotlinx.coroutines.runBlocking { agent.run(history).toList() }
            return returned to events
        }

        "a call whose tool asks for confirmation is not run, and the model is told" {
            val tool = ProbeTool("T__remove", mode = ConfirmationMode.EVERY_TIME, effect = ToolEffect.DELETE)
            val (returned, events) = callAll(listOf(tool), listOf("T__remove"))

            tool.runs.get() shouldBe 0
            returned.single() shouldBe AgentSimple.CONFIRMATION_REQUIRED_OUTPUT
            val response = events.filterIsInstance<ToolResponseEvent>().single()
            response.success shouldBe false
        }

        "an INFER tool is not run either" {
            val tool = ProbeTool("T__infer", mode = ConfirmationMode.INFER, effect = ToolEffect.WRITE)
            callAll(listOf(tool), listOf("T__infer")).first.single() shouldBe AgentSimple.CONFIRMATION_REQUIRED_OUTPUT
            tool.runs.get() shouldBe 0
        }

        "an outbound call is not run, even when the tool declares no confirmation" {
            val tool = ProbeTool("T__send", mode = ConfirmationMode.NONE, effect = ToolEffect.OUTBOUND)
            callAll(listOf(tool), listOf("T__send")).first.single() shouldBe AgentSimple.CONFIRMATION_REQUIRED_OUTPUT
            tool.runs.get() shouldBe 0
        }

        "a write with no confirmation runs while the turn is clean" {
            val tool = ProbeTool("T__write", effect = ToolEffect.WRITE)
            callAll(listOf(tool), listOf("T__write")).first.single() shouldBe "ran T__write"
            tool.runs.get() shouldBe 1
        }

        "an external read, then a write in the same turn: the write is not run" {
            val read = ProbeTool("WEB__get", effect = ToolEffect.READ, externalContent = true)
            val write = ProbeTool("T__write", effect = ToolEffect.WRITE)
            val (returned, events) = callAll(listOf(read, write), listOf("WEB__get", "T__write"))

            returned shouldBe listOf("ran WEB__get", AgentSimple.CONFIRMATION_REQUIRED_OUTPUT)
            write.runs.get() shouldBe 0
            // The read is marked on its event, which is what lets a later run rebuild the taint.
            events.filterIsInstance<ToolResponseEvent>().first().toolMetadata["agentos.externalContent"] shouldBe true
        }

        "a tool that declares no effect is treated as a write once the turn is tainted" {
            val read = ProbeTool("WEB__get", effect = ToolEffect.READ, externalContent = true)
            val undeclared = ProbeTool("T__undeclared")
            callAll(listOf(read, undeclared), listOf("WEB__get", "T__undeclared")).first.last() shouldBe
                AgentSimple.CONFIRMATION_REQUIRED_OUTPUT
        }

        "a read after an external read still runs" {
            val read = ProbeTool("WEB__get", effect = ToolEffect.READ, externalContent = true)
            val other = ProbeTool("FILES__read", effect = ToolEffect.READ)
            callAll(listOf(read, other), listOf("WEB__get", "FILES__read")).first shouldBe listOf("ran WEB__get", "ran FILES__read")
        }

        "the taint of the turn is rebuilt from the events, as after a restart" {
            val write = ProbeTool("T__write", effect = ToolEffect.WRITE)
            val earlierRead =
                ToolResponseEvent(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    toolRequestId = "r0",
                    toolName = "GONE__get",
                    output = MessageContent.Text("page"),
                    toolMetadata = mapOf("agentos.externalContent" to true),
                )
            val (returned, _) = callAll(listOf(write), listOf("T__write"), history = listOf(user(), earlierRead))
            returned.single() shouldBe AgentSimple.CONFIRMATION_REQUIRED_OUTPUT
            write.runs.get() shouldBe 0
        }

        "the legacy setting lets a call through only when the tool itself asked, never the other rules" {
            val asks = ProbeTool("T__remove", mode = ConfirmationMode.EVERY_TIME, effect = ToolEffect.DELETE)
            val outbound = ProbeTool("T__send", effect = ToolEffect.OUTBOUND)
            val (returned, _) =
                callAll(listOf(asks, outbound), listOf("T__remove", "T__send"), runsWithoutToolConfirmation = true)
            returned shouldBe listOf("ran T__remove", AgentSimple.CONFIRMATION_REQUIRED_OUTPUT)
            asks.runs.get() shouldBe 1
            outbound.runs.get() shouldBe 0
        }

        "with the envelope on, what the model reads is wrapped and the system prompt says it is data" {
            val tool = ProbeTool("FILES__read", effect = ToolEffect.READ)
            val prompts = mutableListOf<Prompt>()
            val (returned, _) = callAll(listOf(tool), listOf("FILES__read"), envelopeOn = true, prompts = prompts)

            returned.single() shouldStartWith "<tool-output tool=\"FILES__read\" trust=\"untrusted\">"
            prompts.first().instructions.first().shouldBeInstanceOf<SystemMessage>().text shouldContain
                ToolOutputEnvelope.SYSTEM_NOTICE
        }

        "with the envelope off the text is plain and the system prompt says nothing of it" {
            val tool = ProbeTool("FILES__read", effect = ToolEffect.READ)
            val prompts = mutableListOf<Prompt>()
            val (returned, _) = callAll(listOf(tool), listOf("FILES__read"), envelopeOn = false, prompts = prompts)

            returned.single() shouldBe "ran FILES__read"
            prompts.first().instructions.none { it is SystemMessage && it.text.orEmpty().contains("tool-output") } shouldBe true
        }

        "a refused call still leaves a request and its response in the case" {
            val tool = ProbeTool("T__remove", mode = ConfirmationMode.EVERY_TIME, effect = ToolEffect.DELETE)
            val events = callAll(listOf(tool), listOf("T__remove")).second
            events.filterIsInstance<io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent>() shouldHaveSize 1
            events.filterIsInstance<ToolResponseEvent>() shouldHaveSize 1
        }
    })
