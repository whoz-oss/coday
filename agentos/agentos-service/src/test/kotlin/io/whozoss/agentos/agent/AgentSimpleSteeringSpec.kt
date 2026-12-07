package io.whozoss.agentos.agent

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.whozoss.agentos.caseEvent.CaseEventNodeMapper
import io.whozoss.agentos.caseEvent.MessageContentSerializer
import io.whozoss.agentos.chat.UsageAccumulator
import io.whozoss.agentos.chat.UsageTrackingChatModel
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.caseEvent.TransientCaseEvent
import io.whozoss.agentos.sdk.caseEvent.WarnEvent
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.toList
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import reactor.core.publisher.Flux
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A message the user of the run sends while the agent works reaches the model without stopping anything (issue
 * #1785): after the tools of the current round, or instead of the end of the answer. Run through the real Spring AI
 * tool loop ([ChatClient] over [UsageTrackingChatModel]) over a scripted provider.
 */
class AgentSimpleSteeringSpec :
    StringSpec({
        timeout = 15_000

        val image = MessageContent.Image(content = "aGVsbG8=", mimeType = "image/jpeg", width = 10, height = 10)
        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val alice = Actor(UUID.randomUUID().toString(), "Alice", ActorRole.USER)

        fun toolNamed(
            toolName: String,
            onCall: (Int) -> ToolExecutionResult,
        ) = object : StandardTool<Nothing> {
            private val calls = AtomicInteger()
            override val name = toolName
            override val description = "Test tool"
            override val inputSchema = """{"type":"object","properties":{}}"""
            override val version = "1"
            override val paramType: Class<Nothing>? = null

            override suspend fun execute(
                input: Nothing?,
                context: ToolContext,
            ) = onCall(calls.incrementAndGet())
        }

        fun answer(text: String) = ChatResponse(listOf(Generation(AssistantMessage(text))))

        fun toolCalls(
            round: Int,
            toolName: String,
            text: String = "",
            count: Int = 1,
        ) = ChatResponse(
            listOf(
                Generation(
                    AssistantMessage
                        .builder()
                        .content(text)
                        .toolCalls((0 until count).map { AssistantMessage.ToolCall("call-$round-$it", "function", toolName, "{}") })
                        .build(),
                ),
            ),
        )

        fun steeringMessage(text: String) = SteeringMessage(UUID.randomUUID(), alice, listOf(MessageContent.Text(text)))

        class Run(
            val agent: AgentSimple,
            val input: MessageEvent,
            val events: List<CaseEvent>,
            /** The prompt of every provider request, in order. */
            val prompts: List<List<Message>>,
        )

        /**
         * Runs the agent over a scripted provider: [reply] answers the request of that index, and is the place where a
         * message arrives "while the model streams".
         */
        suspend fun run(
            inbox: SteeringInbox?,
            tools: List<StandardTool<*>> = emptyList(),
            shouldContinue: () -> Boolean = { true },
            reply: (index: Int) -> ChatResponse,
        ): Run {
            val prompts = CopyOnWriteArrayList<List<Message>>()
            val requests = AtomicInteger()
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.stream(any<Prompt>()) } answers {
                prompts.add(firstArg<Prompt>().instructions)
                Flux.just(reply(requests.getAndIncrement()))
            }
            val model = AiModel(aiProviderId = UUID.randomUUID(), apiModelName = "test")
            val tracked = UsageTrackingChatModel(raw, UsageAccumulator(), AiApiType.OpenAI, model, maxToolRounds = 30)
            val agent =
                AgentSimple(
                    name = "test",
                    chatClient = ChatClient.builder(tracked).build(),
                    tools = tools,
                    llmProvider = "test",
                    llmModel = "test",
                    steeringInbox = inbox,
                )
            val input =
                MessageEvent(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    actor = alice,
                    content = listOf(MessageContent.Text("Read the files")),
                )
            // The collector takes a moment per event, as the storing of a real run does: timestamps differ.
            return Run(agent, input, agent.run(listOf(input), shouldContinue).onEach { delay(2) }.toList(), prompts)
        }

        /** The events of the case log, as a reader sees them: what was done, what was said by whom. */
        fun List<CaseEvent>.log(): List<String> =
            mapNotNull { event ->
                when (event) {
                    is ToolRequestEvent -> "request"
                    is ToolResponseEvent -> "response"
                    is MessageEvent ->
                        "${event.actor.role.name.lowercase()}: ${(event.content.single() as MessageContent.Text).content}"
                    is AgentFinishedEvent -> "finished"
                    is WarnEvent -> "warn"
                    else -> null
                }
            }

        /** What a prompt holds, whatever the class: the kind and the text of each message. */
        fun List<Message>.shape(): List<String> =
            map { message ->
                when (message) {
                    is AssistantMessage -> "assistant${message.toolCalls.map { it.id() }}: ${message.text}"
                    is ToolResponseMessage -> "tool${message.responses.map { it.id() }}"
                    is UserMessage -> "user${if (message.media.isNotEmpty()) "+media" else ""}: ${message.text}"
                    else -> "${message.messageType}: ${message.text}"
                }
            }

        /** The message "Also check b" as the model reads it, and as the log of the case records it. */
        val inPrompt = """user: <user name="Alice">Also check b</user>"""
        val inLog = "user: Also check b"

        "a message sent during a round of two tool calls reaches the model after both ran, before its next request" {
            val inbox = SteeringInbox(UUID.fromString(alice.id))
            val sent = steeringMessage("Also check b")
            val tool =
                toolNamed("repo__readFile") { call ->
                    if (call == 1) inbox.offer(sent)
                    ToolExecutionResult.success("content $call")
                }

            val result =
                run(inbox, listOf(tool)) { index ->
                    if (index == 0) toolCalls(index, tool.name, text = "Let me look.", count = 2) else answer("Done, with b.")
                }

            // Two requests: the round, then the one rebuilt with the message. No third one, nothing stopped.
            result.prompts shouldHaveSize 2
            val (first, second) = result.prompts.map { it.shape() }
            second.take(first.size) shouldBe first
            second.drop(first.size) shouldBe
                listOf(
                    "assistant[call-0-0, call-0-1]: Let me look.",
                    "tool[call-0-0, call-0-1]",
                    inPrompt,
                )
            result.events.log() shouldBe
                listOf(
                    "request",
                    "response",
                    "request",
                    "response",
                    "agent: Let me look.",
                    inLog,
                    "agent: Done, with b.",
                    "finished",
                )
            // The message is the one of the client, in the running turn, and was stored after what came before it.
            val message = result.events.filterIsInstance<MessageEvent>().single { it.actor.role == ActorRole.USER }
            message.id shouldBe sent.id
            message.startsAgentTurn shouldBe false
            message.actor shouldBe alice
            val stored = result.events.filter { it is ToolRequestEvent || it is ToolResponseEvent || it is MessageEvent }
            stored.map { it.timestamp } shouldBe stored.map { it.timestamp }.sorted()
        }

        "a message waiting when the model ends its answer continues the run instead of finishing it" {
            val inbox = SteeringInbox(UUID.fromString(alice.id))

            val result =
                run(inbox) { index ->
                    if (index == 0) {
                        inbox.offer(steeringMessage("Also check b"))
                        answer("First answer.")
                    } else {
                        answer("Second answer.")
                    }
                }

            result.prompts shouldHaveSize 2
            val (first, second) = result.prompts.map { it.shape() }
            second shouldBe first + listOf("assistant[]: First answer.", inPrompt)
            result.events.log() shouldBe listOf("agent: First answer.", inLog, "agent: Second answer.", "finished")
            // The run is over: the inbox took nothing more.
            inbox.offer(steeringMessage("too late")) shouldBe false
        }

        "several messages are given together, in the order they were sent" {
            val inbox = SteeringInbox(UUID.fromString(alice.id))

            val result =
                run(inbox) { index ->
                    if (index == 0) {
                        listOf("one", "two", "three").forEach { inbox.offer(steeringMessage(it)) }
                        answer("First answer.")
                    } else {
                        answer("Second answer.")
                    }
                }

            result.prompts shouldHaveSize 2
            result.prompts[1].shape().takeLast(3) shouldBe
                listOf("one", "two", "three").map { """user: <user name="Alice">$it</user>""" }
            result.events.log() shouldBe
                listOf("agent: First answer.", "user: one", "user: two", "user: three", "agent: Second answer.", "finished")
        }

        "a message sent while the next round runs is given after that round" {
            val inbox = SteeringInbox(UUID.fromString(alice.id))
            val tool =
                toolNamed("repo__readFile") { call ->
                    if (call == 2) inbox.offer(steeringMessage("Also check b"))
                    ToolExecutionResult.success("content $call")
                }

            val result =
                run(inbox, listOf(tool)) { index ->
                    when (index) {
                        0 -> toolCalls(index, tool.name)
                        1 -> toolCalls(index, tool.name)
                        else -> answer("Done.")
                    }
                }

            // Round 1 ran, round 2 ran (and the message came), then the call was rebuilt with both rounds.
            result.prompts shouldHaveSize 3
            result.prompts[2].shape().takeLast(5) shouldBe
                listOf(
                    "assistant[call-0-0]: ",
                    "tool[call-0-0]",
                    "assistant[call-1-0]: ",
                    "tool[call-1-0]",
                    inPrompt,
                )
        }

        "a message is not taken after a stop: nothing is sent, the message is not recorded" {
            val inbox = SteeringInbox(UUID.fromString(alice.id))
            var stopped = false
            val tool =
                toolNamed("repo__readFile") {
                    stopped = true
                    inbox.offer(steeringMessage("Also check b"))
                    ToolExecutionResult.success("content")
                }

            val result = run(inbox, listOf(tool), shouldContinue = { !stopped }) { toolCalls(it, tool.name) }

            result.prompts shouldHaveSize 1
            result.events.log() shouldBe listOf("request", "response", "finished")
            inbox.claim() shouldBe true
        }

        "a message is not taken at the end of an answer that a stop cut short" {
            val inbox = SteeringInbox(UUID.fromString(alice.id))
            var stopped = false

            val result =
                run(inbox, shouldContinue = { !stopped }) {
                    stopped = true
                    inbox.offer(steeringMessage("Also check b"))
                    answer("First answer.")
                }

            result.prompts shouldHaveSize 1
            result.events.log().none { it == inLog } shouldBe true
        }

        "a tool that produced images restarts the call, and the call takes the message that waits" {
            val inbox = SteeringInbox(UUID.fromString(alice.id))
            val tool =
                toolNamed("repo__readImage") {
                    inbox.offer(steeringMessage("Also check b"))
                    ToolExecutionResult.successWithImages("Loaded image (attached).", listOf(image))
                }

            val result =
                run(inbox, listOf(tool)) { index ->
                    if (index == 0) toolCalls(index, tool.name, text = "Let me look.") else answer("A cat.")
                }

            result.prompts shouldHaveSize 2
            // The pixels come with the tool exchange, then the user's message.
            result.prompts[1].shape().takeLast(4) shouldBe
                listOf(
                    "assistant[call-0-0]: Let me look.",
                    "tool[call-0-0]",
                    "user+media: ${(result.prompts[1].filterIsInstance<UserMessage>().first { it.media.isNotEmpty() }).text}",
                    inPrompt,
                )
            result.events.log() shouldBe listOf("request", "response", "agent: Let me look.", inLog, "agent: A cat.", "finished")
        }

        "nothing differs when nobody sends a message: same requests, same events, with or without an inbox" {
            fun script(tool: StandardTool<*>): (Int) -> ChatResponse =
                { index -> if (index == 0) toolCalls(index, tool.name, text = "Let me look.", count = 2) else answer("Done.") }
            val tool = toolNamed("repo__readFile") { ToolExecutionResult.success("content") }
            val inbox = SteeringInbox(UUID.fromString(alice.id))

            val without = run(null, listOf(tool), reply = script(tool))
            val with = run(inbox, listOf(tool), reply = script(tool))

            with.prompts.map { it.shape() } shouldBe without.prompts.map { it.shape() }
            with.events.log() shouldBe without.events.log()
            // The run is over, so the inbox is closed.
            inbox.offer(steeringMessage("too late")) shouldBe false
        }

        "a steered turn is replayed as the model saw it once stored and read back, sorted as Neo4j sorts it" {
            val inbox = SteeringInbox(UUID.fromString(alice.id))
            val tool =
                toolNamed("repo__readFile") { call ->
                    if (call == 1) inbox.offer(steeringMessage("Also check b"))
                    ToolExecutionResult.success("content $call")
                }
            val result =
                run(inbox, listOf(tool)) { index ->
                    if (index == 0) toolCalls(index, tool.name, text = "Let me look.", count = 2) else answer("Done, with b.")
                }
            val nodeMapper = CaseEventNodeMapper(MessageContentSerializer(jacksonObjectMapper().registerKotlinModule()))

            val storedBack =
                (listOf(result.input) + result.events)
                    .filter { it !is TransientCaseEvent }
                    .map { nodeMapper.toDomain(nodeMapper.fromDomain(it)) }
                    .sortedWith(compareBy({ it.timestamp }, { it.id.toString() }))

            // Same conversation, whether it comes from memory or from the store; it starts with the last request of
            // the run, which is what the next turn asks the provider to read from its cache.
            val replayed = result.agent.convertEventsToMessages(storedBack).shape()
            replayed shouldBe result.agent.convertEventsToMessages(listOf(result.input) + result.events).shape()
            replayed.take(result.prompts.last().size) shouldBe result.prompts.last().shape()
            replayed.drop(result.prompts.last().size) shouldBe listOf("assistant[]: Done, with b.")
            val message = storedBack.filterIsInstance<MessageEvent>().single { it.actor.role == ActorRole.USER && !it.startsAgentTurn }
            message.id shouldBe result.events.filterIsInstance<MessageEvent>().single { !it.startsAgentTurn }.id
        }

        "a message taken back after the stream ended for it is too late: the run goes on with it and answers" {
            val real = SteeringInbox(UUID.fromString(alice.id))
            val inbox = spyk(real)
            val sent = steeringMessage("Also check b")
            var takenBack: Boolean? = null
            // The user's DELETE lands after the model ended the stream for the message, before the agent takes it.
            every { inbox.takeAll() } answers {
                takenBack = takenBack ?: inbox.remove(sent.id)
                callOriginal()
            }
            val tool =
                toolNamed("repo__readFile") {
                    inbox.offer(sent)
                    ToolExecutionResult.success("content")
                }

            val result =
                run(inbox, listOf(tool)) { index ->
                    if (index == 0) toolCalls(index, tool.name, text = "Let me look.") else answer("Done, with b.")
                }

            takenBack shouldBe false
            result.prompts shouldHaveSize 2
            result.prompts[1].shape().last() shouldBe inPrompt
            result.events.log() shouldBe
                listOf("request", "response", "agent: Let me look.", inLog, "agent: Done, with b.", "finished")
        }
    })
