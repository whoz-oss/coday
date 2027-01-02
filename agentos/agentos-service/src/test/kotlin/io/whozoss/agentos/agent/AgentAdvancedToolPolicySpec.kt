package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.IntentionGeneratedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.PendingConfirmationEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.ConfirmationMode
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolEffect
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.toolPolicy.ConfirmationPolicy
import io.whozoss.agentos.toolPolicy.ConfirmationSettings
import kotlinx.coroutines.flow.toList
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.prompt.Prompt
import reactor.core.publisher.Flux
import tools.jackson.databind.ObjectMapper
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** The confirmation policy in AgentAdvanced: what the tool declares, what it does, and what the turn has read. */
class AgentAdvancedToolPolicySpec :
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
            override val inputSchema = "{}"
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

        fun intention(tool: String) =
            IntentionGeneratedEvent(
                namespaceId = namespaceId,
                caseId = caseId,
                agentId = agentId,
                intention = "call $tool",
                toolName = tool,
            )

        fun run(
            tools: List<StandardTool<*>>,
            sequence: List<String>,
            history: List<CaseEvent> = listOf(user()),
            settings: ConfirmationSettings = ConfirmationSettings(),
            envelope: ToolOutputEnvelope = ToolOutputEnvelope.DISABLED,
        ): List<CaseEvent> {
            val client = mockk<ChatClient>(relaxed = true)
            val streamSpec = mockk<ChatClient.StreamResponseSpec>(relaxed = true)
            every { client.prompt(any<Prompt>()).stream() } returns streamSpec
            every { streamSpec.chatResponse() } returns Flux.empty()
            every { client.prompt(any<Prompt>()).call().content() } returns "{}"
            val manager = mockk<ConfirmationManager>(relaxed = true)
            every { manager.formulateQuestion(any(), any(), any(), any(), any(), any()) } returns "Do you confirm?"
            val generator = mockk<AgentIntentionGenerator>()
            every { generator.generate(any(), any(), any(), any(), any(), any()) } returnsMany
                (sequence + "Answer").map { intention(it) }
            val context =
                AgentAdvancedContext(
                    chatClient = client,
                    tools = tools,
                    instructions = null,
                    agentId = agentId,
                    confirmationManager = manager,
                    envelope = envelope,
                )
            val agent =
                AgentAdvanced(
                    metadata = EntityMetadata(id = agentId),
                    name = "Advanced",
                    context = context,
                    intentionGenerator = generator,
                    objectMapper = ObjectMapper(),
                    maxIterations = 10,
                    llmProvider = "p",
                    llmModel = "m",
                    toolPolicy = ConfirmationPolicy(settings),
                    caseEventsProvider = { history },
                )
            return kotlinx.coroutines.runBlocking { agent.run(history).toList() }
        }

        "an untainted write with no confirmation runs" {
            val write = ProbeTool("T__write", effect = ToolEffect.WRITE)
            val events = run(listOf(write), listOf("T__write"))

            write.runs.get() shouldBe 1
            events.filterIsInstance<PendingConfirmationEvent>() shouldHaveSize 0
        }

        "an external read, then a write in the same turn, asks for confirmation and does not run" {
            val read = ProbeTool("WEB__get", effect = ToolEffect.READ, externalContent = true)
            val write = ProbeTool("T__write", effect = ToolEffect.WRITE)
            val events = run(listOf(read, write), listOf("WEB__get", "T__write"))

            read.runs.get() shouldBe 1
            write.runs.get() shouldBe 0
            events.filterIsInstance<PendingConfirmationEvent>().single().toolName shouldBe "T__write"
            // The external read is marked, so the taint can be rebuilt from the log alone.
            events.filterIsInstance<ToolResponseEvent>().single().toolMetadata["agentos.externalContent"] shouldBe true
        }

        "an external read, then a read, runs both" {
            val read = ProbeTool("WEB__get", effect = ToolEffect.READ, externalContent = true)
            val other = ProbeTool("FILES__read", effect = ToolEffect.READ)
            run(listOf(read, other), listOf("WEB__get", "FILES__read"))

            other.runs.get() shouldBe 1
        }

        "an outbound call always asks, even on a clean turn and with no confirmation declared" {
            val send = ProbeTool("MAIL__send", effect = ToolEffect.OUTBOUND)
            val events = run(listOf(send), listOf("MAIL__send"))

            send.runs.get() shouldBe 0
            events.filterIsInstance<PendingConfirmationEvent>().single().toolName shouldBe "MAIL__send"
        }

        "a tool with no declared effect runs on a clean turn and asks on a tainted one" {
            val undeclared = ProbeTool("T__undeclared")
            run(listOf(undeclared), listOf("T__undeclared"))
            undeclared.runs.get() shouldBe 1

            val read = ProbeTool("WEB__get", effect = ToolEffect.READ, externalContent = true)
            val second = ProbeTool("T__undeclared")
            run(listOf(read, second), listOf("WEB__get", "T__undeclared"))
            second.runs.get() shouldBe 0
        }

        "the taint is rebuilt from the events of the turn, as after a restart" {
            val write = ProbeTool("T__write", effect = ToolEffect.WRITE)
            val earlier =
                ToolResponseEvent(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    toolRequestId = "r0",
                    toolName = "GONE__get",
                    output = MessageContent.Text("page"),
                    toolMetadata = mapOf("agentos.externalContent" to true),
                )
            val events = run(listOf(write), listOf("T__write"), history = listOf(user(), earlier))

            write.runs.get() shouldBe 0
            events.filterIsInstance<PendingConfirmationEvent>() shouldHaveSize 1
        }

        "a read of an earlier turn does not taint the next one" {
            val write = ProbeTool("T__write", effect = ToolEffect.WRITE)
            val earlier =
                ToolResponseEvent(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    toolRequestId = "r0",
                    toolName = "WEB__get",
                    output = MessageContent.Text("page"),
                    toolMetadata = mapOf("agentos.externalContent" to true),
                )
            run(listOf(write), listOf("T__write"), history = listOf(user("first"), earlier, user("second")))

            write.runs.get() shouldBe 1
        }

        "with the rules switched off a tainted write and an outbound call run as the tool declared" {
            val off = ConfirmationSettings(afterExternalRead = false, outboundAlways = false)
            val read = ProbeTool("WEB__get", effect = ToolEffect.READ, externalContent = true)
            val write = ProbeTool("T__write", effect = ToolEffect.WRITE)
            val send = ProbeTool("MAIL__send", effect = ToolEffect.OUTBOUND)
            run(listOf(read, write, send), listOf("WEB__get", "T__write", "MAIL__send"), settings = off)

            write.runs.get() shouldBe 1
            send.runs.get() shouldBe 1
        }

        "a tool that asks for confirmation still asks when the rules are off" {
            val off = ConfirmationSettings(afterExternalRead = false, outboundAlways = false)
            val remove = ProbeTool("T__remove", mode = ConfirmationMode.EVERY_TIME, effect = ToolEffect.DELETE)
            run(listOf(remove), listOf("T__remove"), settings = off)

            remove.runs.get() shouldBe 0
        }

        "the tool output reaches the model inside the envelope, with the notice first in the system prompt" {
            val context =
                AgentAdvancedContext(
                    chatClient = mockk(relaxed = true),
                    tools = listOf(ProbeTool("FILES__read", effect = ToolEffect.READ)),
                    instructions = "be useful",
                    agentId = agentId,
                    confirmationManager = mockk(relaxed = true),
                    systemPrompt = "## Context",
                    envelope = ToolOutputEnvelope.ENABLED,
                )
            val system = context.buildMessages(listOf(user())).first().let { it as SystemMessage }.text.orEmpty()

            system shouldContain ToolOutputEnvelope.SYSTEM_NOTICE
            system.indexOf(ToolOutputEnvelope.SYSTEM_NOTICE) shouldBe 0
            system shouldContain "## Context"
        }

        "the same system prompt is built twice, so the provider cache keeps hitting" {
            val context =
                AgentAdvancedContext(
                    chatClient = mockk(relaxed = true),
                    tools = listOf(ProbeTool("FILES__read", effect = ToolEffect.READ)),
                    instructions = null,
                    agentId = agentId,
                    confirmationManager = mockk(relaxed = true),
                    envelope = ToolOutputEnvelope.ENABLED,
                )
            context.buildMessages(listOf(user())).first().text shouldBe context.buildMessages(listOf(user())).first().text
        }
    })
