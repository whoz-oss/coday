package io.whozoss.agentos.chat

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.agent.SteeringInbox
import io.whozoss.agentos.agent.SteeringMessage
import io.whozoss.agentos.agent.ToolCallRounds
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.definition.ToolDefinition
import reactor.core.publisher.Flux
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * A streamed call ends after the tools of its round when the user of the run has a message waiting (issue #1785):
 * the agent rebuilds the conversation with it. Run through a real [ChatClient] over a scripted provider.
 */
class UsageTrackingChatModelSteeringSpec :
    StringSpec({
        timeout = 15_000

        val model = AiModel(aiProviderId = UUID.randomUUID(), apiModelName = "test")
        val user = Actor(UUID.randomUUID().toString(), "User", ActorRole.USER)

        fun message() = SteeringMessage(UUID.randomUUID(), user, listOf(MessageContent.Text("Also check b")))

        fun answer(text: String) = ChatResponse(listOf(Generation(AssistantMessage(text))))

        fun toolCalls(
            round: Int,
            count: Int,
        ) = ChatResponse(
            listOf(
                Generation(
                    AssistantMessage
                        .builder()
                        .content("")
                        .toolCalls((0 until count).map { AssistantMessage.ToolCall("call-$round-$it", "function", "testTool", "{}") })
                        .build(),
                ),
            ),
        )

        fun tool(onCall: (Int) -> Unit): ToolCallback {
            val calls = AtomicInteger()
            return object : ToolCallback {
                override fun getToolDefinition(): ToolDefinition =
                    ToolDefinition
                        .builder()
                        .name("testTool")
                        .description("Test tool")
                        .inputSchema("""{"type":"object","properties":{}}""")
                        .build()

                override fun call(input: String): String {
                    onCall(calls.incrementAndGet())
                    return "result"
                }
            }
        }

        class Streamed(
            /** The number of requests that reached the provider. */
            val requests: Int,
            val texts: List<String>,
        )

        /** Streams one call through the tracking model; the provider answers [replies] in turn, then "Done". */
        fun stream(
            inbox: SteeringInbox?,
            vararg replies: ChatResponse,
            tool: ToolCallback,
            maxToolRounds: Int = 30,
        ): Streamed {
            val requests = AtomicInteger()
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.stream(any<Prompt>()) } answers { Flux.just(replies.getOrNull(requests.getAndIncrement()) ?: answer("Done")) }
            val tracked = UsageTrackingChatModel(raw, UsageAccumulator(), AiApiType.OpenAI, model, maxToolRounds = maxToolRounds)
            val context =
                listOfNotNull(
                    ToolCallRounds.TOOL_CONTEXT_KEY to "test",
                    inbox?.let { SteeringInbox.TOOL_CONTEXT_KEY to it },
                ).toMap()
            val texts = CopyOnWriteArrayList<String>()
            ChatClient
                .builder(tracked)
                .build()
                .prompt("go")
                .toolCallbacks(tool)
                .toolContext(context)
                .stream()
                .chatResponse()
                .doOnNext { response -> response.result?.output?.text?.takeIf { it.isNotEmpty() }?.let { texts += it } }
                .blockLast()
            return Streamed(requests.get(), texts)
        }

        "when a message waits after the tools of a round, the stream ends without sending the next request" {
            val inbox = SteeringInbox(UUID.randomUUID())

            val streamed = stream(inbox, replies = arrayOf(toolCalls(0, 1)), tool = tool { inbox.offer(message()) })

            streamed.requests shouldBe 1
            streamed.texts shouldHaveSize 0
            inbox.claim() shouldBe true
        }

        "the message the stream ended for is claimed: the user can no longer take it back" {
            val inbox = SteeringInbox(UUID.randomUUID())
            val sent = message()

            stream(inbox, replies = arrayOf(toolCalls(0, 1)), tool = tool { inbox.offer(sent) })

            inbox.remove(sent.id) shouldBe false
            inbox.takeAll().single() shouldBe sent
        }

        "every tool call of the round has run when the stream ends, even if the message came with the first one" {
            val inbox = SteeringInbox(UUID.randomUUID())
            val ran = AtomicInteger()

            val streamed =
                stream(inbox, replies = arrayOf(toolCalls(0, 3)), tool = tool { call ->
                    ran.incrementAndGet()
                    if (call == 1) inbox.offer(message())
                })

            ran.get() shouldBe 3
            streamed.requests shouldBe 1
        }

        "a message that arrived before the tools ran is just as good" {
            val inbox = SteeringInbox(UUID.randomUUID()).also { it.offer(message()) }

            val streamed = stream(inbox, replies = arrayOf(toolCalls(0, 1)), tool = tool { })

            streamed.requests shouldBe 1
        }

        "without a waiting message the call goes on with the next request, as before" {
            val inbox = SteeringInbox(UUID.randomUUID())

            val streamed = stream(inbox, replies = arrayOf(toolCalls(0, 2), answer("All read.")), tool = tool { })

            streamed.requests shouldBe 2
            streamed.texts shouldBe listOf("All read.")
        }

        "without a steering inbox in the tool context the call goes on, as before" {
            val streamed = stream(null, replies = arrayOf(toolCalls(0, 1), answer("All read.")), tool = tool { })

            streamed.requests shouldBe 2
            streamed.texts shouldBe listOf("All read.")
        }

        "a waiting message does not cut a response that asks for no tool: its text is streamed whole" {
            val inbox = SteeringInbox(UUID.randomUUID()).also { it.offer(message()) }

            val streamed = stream(inbox, replies = arrayOf(answer("Here it is.")), tool = tool { })

            streamed.requests shouldBe 1
            streamed.texts shouldBe listOf("Here it is.")
            inbox.claim() shouldBe true
        }

        "the summary at the tool round limit is requested whatever waits" {
            val inbox = SteeringInbox(UUID.randomUUID()).also { it.offer(message()) }

            val streamed = stream(inbox, replies = arrayOf(toolCalls(0, 1), answer("Summary.")), tool = tool { }, maxToolRounds = 0)

            streamed.requests shouldBe 2
            streamed.texts shouldBe listOf("Summary.")
        }
    })
