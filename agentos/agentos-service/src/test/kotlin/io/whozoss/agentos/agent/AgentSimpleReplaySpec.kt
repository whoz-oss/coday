package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.chat.UsageAccumulator
import io.whozoss.agentos.chat.UsageTrackingChatModel
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.caseEvent.AgentFinishedEvent
import io.whozoss.agentos.sdk.caseEvent.AgentSelectedEvent
import io.whozoss.agentos.sdk.caseEvent.AnswerEvent
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.sdk.caseEvent.QuestionEvent
import io.whozoss.agentos.sdk.caseEvent.TextChunkEvent
import io.whozoss.agentos.sdk.caseEvent.ToolRequestEvent
import io.whozoss.agentos.sdk.caseEvent.ToolResponseEvent
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import kotlinx.coroutines.flow.toList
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

/**
 * How [AgentSimple] replays a past turn: as the model saw it during that turn, so that the next request repeats the
 * prefix the provider cached.
 */
class AgentSimpleReplaySpec :
    StringSpec({
        timeout = 10_000

        val namespaceId = UUID.randomUUID()
        val caseId = UUID.randomUUID()
        val agentId = UUID.randomUUID()

        val tool =
            object : StandardTool<Nothing> {
                override val name = "testTool"
                override val description = "Does nothing"
                override val inputSchema = """{"type":"object","properties":{"n":{"type":"integer"}}}"""
                override val version = "1"
                override val paramType: Class<Nothing>? = null

                override suspend fun execute(
                    input: Nothing?,
                    context: ToolContext,
                ) = ToolExecutionResult.success("done")
            }

        fun response(
            text: String,
            vararg calls: AssistantMessage.ToolCall,
        ) = ChatResponse(listOf(Generation(AssistantMessage.builder().content(text).toolCalls(calls.toList()).build())))

        fun call(
            id: String,
            args: String,
        ) = AssistantMessage.ToolCall(id, "function", tool.name, args)

        fun userMessage(text: String) =
            MessageEvent(
                namespaceId = namespaceId,
                caseId = caseId,
                actor = Actor("user", "User", ActorRole.USER),
                content = listOf(MessageContent.Text(text)),
            )

        fun agentMessage(text: String) =
            MessageEvent(
                namespaceId = namespaceId,
                caseId = caseId,
                actor = Actor(agentId.toString(), "test", ActorRole.AGENT),
                content = listOf(MessageContent.Text(text)),
            )

        fun request(
            id: String,
            roundId: String? = null,
            roundText: String? = null,
            providerCallId: String? = null,
        ) = ToolRequestEvent(
            namespaceId = namespaceId,
            caseId = caseId,
            toolRequestId = id,
            toolName = tool.name,
            args = "{}",
            roundId = roundId,
            roundText = roundText,
            providerCallId = providerCallId,
            agentId = agentId,
        )

        fun toolResponse(id: String) =
            ToolResponseEvent(
                namespaceId = namespaceId,
                caseId = caseId,
                toolRequestId = id,
                toolName = tool.name,
                output = MessageContent.Text("done"),
            )

        /** What a provider receives for a message: its role, text, tool calls and tool results. */
        fun shape(message: Message): String =
            when (message) {
                is AssistantMessage -> {
                    "assistant text=${message.text} calls=" +
                        message.toolCalls.map { "${it.id()} ${it.name()} ${it.arguments()}" }
                }

                is ToolResponseMessage -> {
                    "tool " + message.responses.map { "${it.id()} ${it.name()} ${it.responseData()}" }
                }

                is UserMessage -> "user ${message.text}"
                else -> "${message.messageType} ${message.text}"
            }

        /** An agent over the tracked model, which owns the tool loop; [requests] records every prompt it receives. */
        fun agent(
            requests: MutableList<Prompt>,
            tools: List<StandardTool<*>> = listOf(tool),
            id: UUID = agentId,
            name: String = "test",
            reply: (Int) -> ChatResponse,
        ): AgentSimple {
            val raw = mockk<ChatModel>()
            every { raw.options } returns ToolCallingChatOptions.builder().build()
            every { raw.stream(any<Prompt>()) } answers {
                val prompt = firstArg<Prompt>()
                requests += prompt
                Flux.just(reply(requests.size - 1))
            }
            val model = AiModel(aiProviderId = UUID.randomUUID(), apiModelName = "test")
            val tracked = UsageTrackingChatModel(raw, UsageAccumulator(), AiApiType.OpenAI, model, maxToolRounds = 10)
            return AgentSimple(
                metadata = EntityMetadata(id = id),
                name = name,
                // As in production (ChatClientProvider): the tracked model owns the tool loop, the advisor must not run it.
                chatClient = tracked.chatClient(),
                tools = tools,
                llmProvider = "test",
                llmModel = "test",
            )
        }

        fun replayAgent() = agent(CopyOnWriteArrayList()) { error("no call expected") }

        /** The text of the single agent message of a run. */
        fun List<CaseEvent>.answer() = (filterIsInstance<MessageEvent>().single().content.single() as MessageContent.Text).content

        "the next turn starts with the exact conversation the model saw during the previous one" {
            val requests = CopyOnWriteArrayList<Prompt>()
            val firstTurn = userMessage("Run the tools")
            val run =
                agent(requests) { index ->
                    when (index) {
                        0 -> response("Let me look.", call("toolu_a", """{"n":1}"""), call("toolu_b", """{"n":2}"""))
                        1 -> response("", call("toolu_c", """{"n":3}"""))
                        2 -> response("Done.")
                        else -> response("Next done.")
                    }
                }.run(listOf(firstTurn)) { true }.toList()
            val stored = run.filter { it is ToolRequestEvent || it is ToolResponseEvent || it is MessageEvent }
            val livePrompt = requests[2].instructions

            val nextTurn = listOf(firstTurn) + stored + userMessage("Go on")
            val replayed = replayAgent().convertEventsToMessages(nextTurn)

            replayed.map(::shape) shouldBe
                livePrompt.map(::shape) + "assistant text=Done. calls=[]" + "user <user name=\"User\">Go on</user>"
        }

        "a tool with images cuts the call short without repeating the text the model wrote before it" {
            val imageTool =
                object : StandardTool<Nothing> {
                    override val name = "FILES__readAsImage"
                    override val description = "Loads an image"
                    override val inputSchema = """{"type":"object","properties":{}}"""
                    override val version = "1"
                    override val paramType: Class<Nothing>? = null

                    override suspend fun execute(
                        input: Nothing?,
                        context: ToolContext,
                    ) = ToolExecutionResult.successWithImages(
                        "Loaded image (attached).",
                        listOf(MessageContent.Image(content = "aGVsbG8=", mimeType = "image/jpeg", width = 10, height = 10)),
                    )
                }
            val requests = CopyOnWriteArrayList<Prompt>()
            val firstTurn = userMessage("Look at it")
            val run =
                agent(requests, listOf(imageTool)) { index ->
                    if (index == 0) {
                        response("Let me look.", AssistantMessage.ToolCall("toolu_img", "function", imageTool.name, "{}"))
                    } else {
                        response("A cat.")
                    }
                }.run(listOf(firstTurn)) { true }.toList()
            val continued = requests[1].instructions

            // The continued call has the text once, with the tool call, and ends on the images.
            continued.map(::shape).count { it.contains("Let me look.") } shouldBe 1
            (continued.last() is UserMessage) shouldBe true
            // The case still shows what the model wrote before the tool, then its answer.
            run.filterIsInstance<MessageEvent>().map { (it.content.single() as MessageContent.Text).content } shouldBe
                listOf("Let me look.", "A cat.")

            val stored = run.filter { it is ToolRequestEvent || it is ToolResponseEvent || it is MessageEvent }
            val replayed = replayAgent().convertEventsToMessages(listOf(firstTurn) + stored + userMessage("And now?"))
            replayed.map(::shape) shouldBe
                continued.map(::shape) + "assistant text=A cat. calls=[]" + "user <user name=\"User\">And now?</user>"
        }

        "the stored final message and the streamed chunks keep the texts of the model responses a paragraph apart" {
            val requests = CopyOnWriteArrayList<Prompt>()
            val run =
                agent(requests) { index ->
                    if (index == 0) response("Let me look.", call("toolu_a", "{}")) else response("Done.")
                }.run(listOf(userMessage("Run the tools"))) { true }.toList()

            run.answer() shouldBe "Let me look.\n\nDone."
            // The live text is the stored one: the separator is part of the first chunk after the tool call.
            run.filterIsInstance<TextChunkEvent>().map { it.chunk } shouldBe listOf("Let me look.", "\n\nDone.")
        }

        "no separator is added after a text that already ends on a line break" {
            val run =
                agent(CopyOnWriteArrayList()) { index ->
                    if (index == 0) response("Let me look.\n", call("toolu_a", "{}")) else response("Done.")
                }.run(listOf(userMessage("Run the tools"))) { true }.toList()

            run.answer() shouldBe "Let me look.\nDone."
        }

        "no separator is added around a model response that wrote no text" {
            val run =
                agent(CopyOnWriteArrayList()) { index ->
                    when (index) {
                        0 -> response("", call("toolu_a", "{}"))
                        1 -> response("Let me look.", call("toolu_b", "{}"))
                        else -> response("Done.")
                    }
                }.run(listOf(userMessage("Run the tools"))) { true }.toList()

            run.filterIsInstance<TextChunkEvent>().map { it.chunk } shouldBe listOf("Let me look.", "\n\nDone.")
            run.answer() shouldBe "Let me look.\n\nDone."
        }

        "a message stored with its texts separated is replayed without the texts of the tool calls nor the separator" {
            val events =
                listOf(
                    userMessage("Go"),
                    request("r1", roundId = "round-1", roundText = "Let me look.", providerCallId = "toolu_a"),
                    toolResponse("r1"),
                    agentMessage("Let me look.\n\nDone."),
                )

            val replayed = replayAgent().convertEventsToMessages(events)

            replayed.map(::shape) shouldBe
                listOf(
                    "user <user name=\"User\">Go</user>",
                    "assistant text=Let me look. calls=[toolu_a testTool {}]",
                    "tool [toolu_a testTool done]",
                    "assistant text=Done. calls=[]",
                )
        }

        "a message stored before the texts were separated is still replayed without the texts of the tool calls" {
            val events =
                listOf(
                    userMessage("Go"),
                    request("r1", roundId = "round-1", roundText = "Let me look.", providerCallId = "toolu_a"),
                    toolResponse("r1"),
                    agentMessage("Let me look.Done."),
                )

            val replayed = replayAgent().convertEventsToMessages(events)

            replayed.last().let(::shape) shouldBe "assistant text=Done. calls=[]"
            replayed.map(::shape).count { it.contains("Let me look.") } shouldBe 1
        }

        "an agent message made only of the separated response texts is left out" {
            val events =
                listOf(
                    userMessage("Go"),
                    request("r1", roundId = "round-1", roundText = "First.", providerCallId = "toolu_a"),
                    toolResponse("r1"),
                    request("r2", roundId = "round-2", roundText = "Second.", providerCallId = "toolu_b"),
                    toolResponse("r2"),
                    agentMessage("First.\n\nSecond."),
                )

            val replayed = replayAgent().convertEventsToMessages(events)

            replayed.map(::shape) shouldBe
                listOf(
                    "user <user name=\"User\">Go</user>",
                    "assistant text=First. calls=[toolu_a testTool {}]",
                    "tool [toolu_a testTool done]",
                    "assistant text=Second. calls=[toolu_b testTool {}]",
                    "tool [toolu_b testTool done]",
                )
        }

        "a message stored before a question is not replayed twice when the tool requests carry its text" {
            val draft = "Here is the ticket draft."
            val question =
                QuestionEvent(
                    namespaceId = namespaceId,
                    caseId = caseId,
                    agentId = agentId,
                    agentName = "test",
                    question = "Create it?",
                )
            val events =
                listOf(
                    userMessage("Draft the ticket"),
                    request("r1", roundId = "round-1", roundText = draft, providerCallId = "toolu_a"),
                    toolResponse("r1"),
                    agentMessage(draft),
                    AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "test"),
                    question,
                    AnswerEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        questionId = question.id,
                        actor = Actor("user", "User", ActorRole.USER),
                        answer = "Yes",
                    ),
                )

            val replayed = replayAgent().convertEventsToMessages(events)

            replayed.map(::shape).count { it.contains(draft) } shouldBe 1
            replayed shouldHaveSize 5
            shape(replayed[1]) shouldBe "assistant text=$draft calls=[toolu_a testTool {}]"
            shape(replayed.last()) shouldBe "user Yes"
        }

        "without the round text on the tool requests, the stored message is replayed after the tool exchange" {
            val draft = "Here is the ticket draft."
            val events =
                listOf(
                    userMessage("Draft the ticket"),
                    request("r1"),
                    toolResponse("r1"),
                    agentMessage(draft),
                    AgentFinishedEvent(namespaceId = namespaceId, caseId = caseId, agentId = agentId, agentName = "test"),
                    QuestionEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        agentId = agentId,
                        agentName = "test",
                        question = "Create it?",
                    ),
                )

            val replayed = replayAgent().convertEventsToMessages(events)

            // The text is kept once; the question's assistant message follows it directly.
            replayed.map(::shape).count { it.contains(draft) } shouldBe 1
            replayed shouldHaveSize 5
            (replayed[3] is AssistantMessage && replayed[4] is AssistantMessage) shouldBe true
        }

        "an agent message made only of the replayed response texts is left out" {
            // The message a tool with images stores after cutting the call short: it repeats the response's text.
            val events =
                listOf(
                    userMessage("Take a screenshot"),
                    request("r1", roundId = "round-1", roundText = "Let me look.", providerCallId = "toolu_a"),
                    toolResponse("r1"),
                    agentMessage("Let me look."),
                )

            val replayed = replayAgent().convertEventsToMessages(events)

            replayed.map(::shape) shouldBe
                listOf(
                    "user <user name=\"User\">Take a screenshot</user>",
                    "assistant text=Let me look. calls=[toolu_a testTool {}]",
                    "tool [toolu_a testTool done]",
                )
        }

        "an agent message that does not start with the replayed texts is replayed whole" {
            val events =
                listOf(
                    userMessage("Go"),
                    request("r1", roundId = "round-1", roundText = "Let me <look>.", providerCallId = "toolu_a"),
                    toolResponse("r1"),
                    agentMessage("Let me .Done."),
                )

            val replayed = replayAgent().convertEventsToMessages(events)

            replayed.last().let(::shape) shouldBe "assistant text=Let me .Done. calls=[]"
        }

        "calls recorded without their response are grouped up to the next message, under their own ids" {
            val events =
                listOf(
                    userMessage("Go"),
                    request("r1"),
                    toolResponse("r1"),
                    request("r2"),
                    toolResponse("r2"),
                    agentMessage("Done."),
                )

            val replayed = replayAgent().convertEventsToMessages(events)

            replayed shouldHaveSize 4
            (replayed[1] as AssistantMessage).toolCalls.map { it.id() } shouldBe listOf("r1", "r2")
            // Spring AI 2.1: a message made only of tool calls has an empty text, no longer null.
            (replayed[1] as AssistantMessage).text shouldBe ""
            replayed.last().let(::shape) shouldBe "assistant text=Done. calls=[]"
        }

        "a provider id given to two calls is replaced by each call's own id" {
            val events =
                listOf(
                    userMessage("Go"),
                    request("r1", roundId = "round-1", providerCallId = "call_0"),
                    toolResponse("r1"),
                    request("r2", roundId = "round-2", providerCallId = "call_0"),
                    toolResponse("r2"),
                )

            val replayed = replayAgent().convertEventsToMessages(events)

            val responseIds = replayed.filterIsInstance<ToolResponseMessage>().flatMap { it.responses }.map { it.id() }
            val callIds = replayed.filterIsInstance<AssistantMessage>().flatMap { it.toolCalls }.map { it.id() }
            responseIds shouldBe listOf("r1", "r2")
            callIds shouldBe listOf("r1", "r2")
        }

        "a provider id some provider would refuse is replayed under the call's own id" {
            val claudeId = "toolu_01A09q90qw90lq917835lq9"
            val events =
                listOf(
                    userMessage("Go"),
                    // Kimi: Anthropic refuses the dot and the colon.
                    request("r1", roundId = "round-1", providerCallId = "functions.testTool:0"),
                    toolResponse("r1"),
                    // DeepSeek: OpenAI refuses more than 40 characters.
                    request("r2", roundId = "round-2", providerCallId = "call_0_2b4a85ee-b04a-40ad-a16b-a405caf6e65b"),
                    toolResponse("r2"),
                    request("r3", roundId = "round-3", providerCallId = claudeId),
                    toolResponse("r3"),
                )

            val replayed = replayAgent().convertEventsToMessages(events)

            val responseIds = replayed.filterIsInstance<ToolResponseMessage>().flatMap { it.responses }.map { it.id() }
            val callIds = replayed.filterIsInstance<AssistantMessage>().flatMap { it.toolCalls }.map { it.id() }
            responseIds shouldBe listOf("r1", "r2", claudeId)
            callIds shouldBe listOf("r1", "r2", claudeId)
        }

        "another agent's response text is not replayed as this agent's own words" {
            val otherAgentId = UUID.randomUUID()
            val firstTurn = userMessage("@A look it up")
            val runA =
                agent(CopyOnWriteArrayList(), id = otherAgentId, name = "A") { index ->
                    if (index == 0) response("Let me look.", call("toolu_a", """{"n":1}""")) else response("Done.")
                }.run(listOf(firstTurn)) { true }.toList()
            val storedA = runA.filter { it is ToolRequestEvent || it is ToolResponseEvent || it is MessageEvent }

            val nextTurn = listOf(firstTurn) + storedA + userMessage("@B what now?")
            val replayed = replayAgent().convertEventsToMessages(nextTurn)

            // A's words come once, in its own message, not as this agent's text before A's calls.
            replayed.map(::shape) shouldBe
                listOf(
                    "user <user name=\"User\">@A look it up</user>",
                    "assistant text= calls=[toolu_a testTool {\"n\":1}]",
                    "tool [toolu_a testTool done]",
                    "user <agent name=\"A\">Let me look.\n\nDone.</agent>",
                    "user <user name=\"User\">@B what now?</user>",
                )
        }

        "after another agent hands over without a message, this agent's own text is replayed once" {
            val redirectTool =
                object : StandardTool<Nothing> {
                    override val name = "REDIRECT__redirect"
                    override val description = "Hands the case to another agent"
                    override val inputSchema = """{"type":"object","properties":{}}"""
                    override val version = "1"
                    override val paramType: Class<Nothing>? = null

                    override suspend fun execute(
                        input: Nothing?,
                        context: ToolContext,
                    ): ToolExecutionResult = throw AgentInterrupt.Redirect("test")
                }
            val firstTurn = userMessage("@A hand it over")
            val runA =
                agent(CopyOnWriteArrayList(), listOf(redirectTool), id = UUID.randomUUID(), name = "A") { index ->
                    if (index == 0) {
                        val redirect = AssistantMessage.ToolCall("toolu_r", "function", redirectTool.name, "{}")
                        response("", redirect)
                    } else {
                        error("A is not called again after its redirect")
                    }
                }.run(listOf(firstTurn)) { true }.toList()
            runA.filterIsInstance<MessageEvent>() shouldHaveSize 0
            runA.filterIsInstance<AgentSelectedEvent>().single().agentName shouldBe "test"

            // This agent runs in the same turn, on the case as A left it.
            val caseAfterA: List<CaseEvent> = listOf(firstTurn) + runA
            val requests = CopyOnWriteArrayList<Prompt>()
            val run =
                agent(requests) { index ->
                    if (index == 0) response("I'll check.", call("toolu_b", """{"n":2}""")) else response("Done.")
                }.run(caseAfterA) { true }.toList()
            val livePrompt = requests[1].instructions

            val replayed = replayAgent().convertEventsToMessages(caseAfterA + run + userMessage("Go on"))

            replayed.map(::shape) shouldBe
                livePrompt.map(::shape) + "assistant text=Done. calls=[]" + "user <user name=\"User\">Go on</user>"
        }

        "a run that ended without a message does not leave its texts to the next run's message" {
            val events =
                listOf(
                    userMessage("Go"),
                    request("r1", roundId = "round-1", roundText = "Let me look.", providerCallId = "toolu_a"),
                    toolResponse("r1"),
                    // The run stopped there (a provider error), and a new run of the same agent followed.
                    AgentFinishedEvent(
                        namespaceId = namespaceId,
                        caseId = caseId,
                        agentId = agentId,
                        agentName = "test",
                    ),
                    request("r2", roundId = "round-2", roundText = "Again.", providerCallId = "toolu_b"),
                    toolResponse("r2"),
                    agentMessage("Again.\n\nDone."),
                )

            val replayed = replayAgent().convertEventsToMessages(events)

            replayed.map(::shape) shouldBe
                listOf(
                    "user <user name=\"User\">Go</user>",
                    "assistant text=Let me look. calls=[toolu_a testTool {}]",
                    "tool [toolu_a testTool done]",
                    "assistant text=Again. calls=[toolu_b testTool {}]",
                    "tool [toolu_b testTool done]",
                    "assistant text=Done. calls=[]",
                )
        }
    })
