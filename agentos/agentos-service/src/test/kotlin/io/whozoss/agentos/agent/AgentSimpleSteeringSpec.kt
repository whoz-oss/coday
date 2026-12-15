package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.chat.UsageAccumulator
import io.whozoss.agentos.chat.UsageTrackingChatModel
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.TransientCaseEvent
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import reactor.core.publisher.Flux
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/** The messages of the user to a running agent, where a round does not simply go on. The rest is on the wire, in [AgentSimpleThinkingWireSpec]. */
class AgentSimpleSteeringSpec :
    StringSpec({
        timeout = 10_000

        var inbox = SteeringInbox(UUID.randomUUID())

        fun message(
            text: String,
            startsAgentTurn: Boolean = true,
        ) = MessageEvent(
            namespaceId = inbox.userId,
            caseId = inbox.userId,
            actor = Actor("user", "Ann", ActorRole.USER),
            content = listOf(MessageContent.Text(text)),
            startsAgentTurn = startsAgentTurn,
        )

        fun steer(text: String) = inbox.offer(message(text, startsAgentTurn = false))

        fun tool(
            toolName: String,
            run: suspend () -> ToolExecutionResult,
        ) = object : StandardTool<Nothing> {
            override val name = toolName
            override val description = "A tool"
            override val inputSchema = """{"type":"object","properties":{}}"""
            override val version = "1"
            override val paramType: Class<Nothing>? = null

            override suspend fun execute(
                input: Nothing?,
                context: ToolContext,
            ) = run()
        }

        /** Told when the run has come to where a test stops it. */
        val waiting = Channel<Unit>(Channel.UNLIMITED)
        val tools =
            listOf(
                tool("read") { ToolExecutionResult.success("text") },
                tool("image") {
                    val image = MessageContent.Image(content = "aGVsbG8=", mimeType = "image/png", width = 1, height = 1)
                    ToolExecutionResult.successWithImages("image", listOf(image))
                },
                tool("redirect") { throw AgentInterrupt.Redirect("other") },
                tool("question") { throw AgentInterrupt.AwaitAnswer("Which one?") },
                tool("slow") {
                    waiting.send(Unit)
                    awaitCancellation()
                },
            )

        fun answer(
            text: String,
            vararg calls: String,
        ): Flux<ChatResponse> {
            val toolCalls = calls.map { AssistantMessage.ToolCall(UUID.randomUUID().toString(), "function", it, "{}") }
            return Flux.just(ChatResponse(listOf(Generation(AssistantMessage.builder().content(text).toolCalls(toolCalls).build()))))
        }

        /** An agent whose model gives [answers], one per request, and the conversation of each request. */
        fun agent(answers: List<() -> Flux<ChatResponse>>): Pair<AgentSimple, List<List<Message>>> {
            val requests = CopyOnWriteArrayList<List<Message>>()
            val raw = mockk<ChatModel>()
            every { raw.options } returns ToolCallingChatOptions.builder().build()
            every { raw.stream(any<Prompt>()) } answers {
                requests.add(firstArg<Prompt>().instructions)
                answers[requests.size - 1]()
            }
            val model = AiModel(aiProviderId = UUID.randomUUID(), apiModelName = "test")
            val tracked = UsageTrackingChatModel(raw, UsageAccumulator(), AiApiType.OpenAI, model, maxToolRounds = 2)
            return AgentSimple(
                name = "test",
                chatClient = tracked.chatClient(),
                tools = tools,
                llmProvider = "test",
                llmModel = "test",
                steeringInbox = inbox,
            ) to requests
        }

        fun CaseEvent.summary() =
            when (this) {
                is MessageEvent -> "${actor.role}: ${(content.single() as MessageContent.Text).content}"
                else -> this::class.simpleName!!.removeSuffix("Event")
            }

        fun List<Message>.summaries() =
            map { message ->
                when {
                    message is AssistantMessage -> "assistant[${message.toolCalls.size}]: ${message.text}"
                    message is UserMessage && message.media.isNotEmpty() -> "images"
                    else -> "${message.messageType.value}: ${message.text.orEmpty()}"
                }
            }

        class Case(
            val name: String,
            val answers: List<() -> Flux<ChatResponse>>,
            val log: List<String>,
            /** What the user sent before the run started. */
            val before: String? = null,
            /** How many messages the run leaves to the next agent of the turn. */
            val waiting: Int = 0,
        )

        val steered = { text: String, call: String -> { steer("Also b").let { answer(text, call) } } }
        val round = listOf("ToolRequest", "ToolResponse")
        listOf(
            Case(
                "a round with images gives the message after the images",
                listOf(steered("Look.", "image"), { answer("A cat.") }),
                round + listOf("AGENT: Look.", "USER: Also b", "AGENT: A cat.", "AgentFinished"),
            ),
            Case(
                "a round with images after a steered round stores only its own text",
                listOf(steered("One.", "read"), { answer("Two.", "image") }, { answer("End.") }),
                round + listOf("AGENT: One.", "USER: Also b") + round + listOf("AGENT: Two.", "AGENT: End.", "AgentFinished"),
            ),
            Case(
                "a blank text before the message is not stored",
                listOf(steered("\n\n", "read"), { answer("End.") }),
                round + listOf("USER: Also b", "AGENT: End.", "AgentFinished"),
            ),
            Case(
                "the conversation tags the model made up do not change what the next turn repeats",
                listOf(steered("<agent name=\"test\">One.</agent>", "read"), { answer("End.") }),
                round + listOf("AGENT: One.", "USER: Also b", "AGENT: End.", "AgentFinished"),
            ),
            Case(
                "two messages keep their order",
                listOf({ steer("Also a").let { steer("Also b") }.let { answer("", "read", "read") } }, { answer("End.") }),
                round + round + listOf("USER: Also a", "USER: Also b", "AGENT: End.", "AgentFinished"),
            ),
            Case(
                "a message waiting at the tool round limit follows the summary, and opens new rounds",
                listOf({ answer("", "read") }, { answer("", "read") }, { answer("", "read") }, { steer("Also b").let { answer("Summary.") } }) +
                    listOf({ answer("", "read") }, { answer("End.") }),
                round + round + listOf("AGENT: Summary.", "USER: Also b") + round + listOf("AGENT: End.", "AgentFinished"),
            ),
            Case(
                "a message sent before the run is in its first request",
                listOf({ answer("End.") }),
                listOf("USER: Also a", "AGENT: End.", "AgentFinished"),
                before = "Also a",
            ),
            Case(
                "a redirect leaves the message to the next agent",
                listOf(steered("Over.", "redirect")),
                round + listOf("AGENT: Over.", "AgentFinished", "AgentSelected"),
                waiting = 1,
            ),
            Case(
                "a question to the user drops the message",
                listOf(steered("Hm.", "question")),
                round + listOf("AGENT: Hm.", "AgentFinished", "Question"),
            ),
            Case(
                "an error drops the message",
                listOf({ answer("", "read") }, { steer("Also b").let { Flux.error(IllegalStateException("down")) } }),
                round + listOf("Warn", "AgentFinished"),
            ),
        ).forEach { case ->
            case.name {
                inbox = SteeringInbox(UUID.randomUUID())
                case.before?.let { steer(it) }
                val (agent, requests) = agent(case.answers)
                val start = message("Go")

                val durable = agent.run(listOf(start)) { true }.toList().filter { it !is TransientCaseEvent }

                durable.map { it.summary() } shouldBe case.log
                // The log, sorted as it is when it is read again, gives the conversation the model saw.
                val replayed = agent.convertEventsToMessages((listOf(start) + durable).sortedBy { it.timestamp }).summaries()
                val seen = requests.last().summaries()
                if (case.log.last() == "AgentFinished" && "Warn" !in case.log) replayed.take(seen.size) shouldBe seen
                inbox.close().size shouldBe case.waiting
            }
        }

        "the tool events still queued when the answer ends come before the message, in the log and in the next request" {
            inbox = SteeringInbox(UUID.randomUUID())
            val (agent, requests) =
                agent(listOf({ answer("", *Array(6) { "read" }) }, { steer("Also b").let { answer("Done.") } }, { answer("End.") }))
            val start = message("Go")

            // A slow store lets the answer overtake the tool events.
            val durable = mutableListOf<CaseEvent>()
            withContext(Dispatchers.IO) {
                agent.run(listOf(start)) { true }.collect { if (it !is TransientCaseEvent) durable += it.also { Thread.sleep(5) } }
            }

            durable.map { it.summary() } shouldBe List(6) { round }.flatten() + listOf("AGENT: Done.", "USER: Also b", "AGENT: End.", "AgentFinished")
            agent.convertEventsToMessages(listOf(start) + durable).summaries().take(requests.last().size) shouldBe requests.last().summaries()
        }

        fun streaming(text: String) = answer(text).doOnNext { waiting.trySend(Unit) }.concatWith(Flux.never())

        listOf<Triple<String, List<() -> Flux<ChatResponse>>, Boolean>>(
            Triple("while a tool runs leaves the message untaken", listOf(steered("", "slow")), false),
            Triple("while the answer streams leaves the message untaken", listOf({ steer("Also b").let { streaming("Wor") } }), false),
            Triple("once the agent has the message keeps it in the log", listOf(steered("", "read"), { streaming("Wor") }), true),
        ).forEach { (name, answers, taken) ->
            "a stop $name, ends the run and sends nothing more" {
                inbox = SteeringInbox(UUID.randomUUID())
                val (agent, requests) = agent(answers)
                val events = CopyOnWriteArrayList<CaseEvent>()

                val run = launch(Dispatchers.IO) { agent.run(listOf(message("Go"))) { true }.collect { events += it } }
                waiting.receive()
                run.cancelAndJoin()

                requests.size shouldBe answers.size
                events.any { it is MessageEvent } shouldBe taken
                inbox.take().isEmpty() shouldBe taken
            }
        }
    })
