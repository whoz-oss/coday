package io.whozoss.agentos.chat

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.ModelApi
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.messages.part.OpaquePayload
import org.springframework.ai.chat.messages.part.ReasoningPart
import org.springframework.ai.chat.prompt.Prompt
import java.net.InetAddress
import java.net.ServerSocket
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration.Companion.seconds

/**
 * Stop on every API called through a provider SDK: cancelling the stream must close the connection at once, so that the
 * provider stops generating. The server is a bare socket: it answers the start of a stream, or nothing, then stays
 * silent and waits for the client to close.
 */
class ProviderStopWireSpec :
    StringSpec({
        /** Writes the next of [answers], raw, to each request, and counts the requests and the connections closed. */
        class SilentServer(
            vararg answers: String,
        ) : AutoCloseable {
            private val pending = ConcurrentLinkedQueue(answers.toList())
            private val socket = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
            val requests = AtomicInteger()
            val closed = AtomicInteger()
            val baseUrl = "http://127.0.0.1:${socket.localPort}"

            init {
                thread(isDaemon = true) {
                    while (!socket.isClosed) {
                        val connection = runCatching { socket.accept() }.getOrNull() ?: break
                        thread(isDaemon = true) {
                            connection.use {
                                val buffer = ByteArray(8_192)
                                runCatching {
                                    it.getInputStream().read(buffer)
                                    requests.incrementAndGet()
                                    pending.poll()?.let { answer -> it.getOutputStream().write(answer.toByteArray()) }
                                    while (it.getInputStream().read(buffer) >= 0) Unit
                                }
                                closed.incrementAndGet()
                            }
                        }
                    }
                }
            }

            override fun close() = socket.close()
        }

        fun sse(vararg events: String) = events.joinToString("") { "data: $it\n\n" }

        fun startOfStream(events: String) =
            "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n" +
                "${events.length.toString(16)}\r\n$events\r\n"

        data class Target(
            val name: String,
            val apiType: AiApiType,
            val api: ModelApi?,
            val firstEvents: String,
        )

        val chatChunk =
            sse(
                """{"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"role":"assistant","content":"Hel"},"finish_reason":null}]}""",
            )
        val targets =
            listOf(
                Target(
                    "Responses",
                    AiApiType.OpenAI,
                    ModelApi.RESPONSES,
                    sse("""{"type":"response.output_text.delta","output_index":0,"content_index":0,"item_id":"","delta":"Hel"}"""),
                ),
                Target("chat completions", AiApiType.OpenAI, ModelApi.CHAT_COMPLETIONS, chatChunk),
                Target("vLLM", AiApiType.vLLM, null, chatChunk),
                Target(
                    "Anthropic",
                    AiApiType.Anthropic,
                    null,
                    listOf(
                        "message_start" to
                            """{"type":"message_start","message":{"id":"msg","type":"message","role":"assistant","model":"m","content":[],"stop_reason":null,"stop_sequence":null,"usage":{"input_tokens":1,"output_tokens":1}}}""",
                        "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                        "content_block_delta" to
                            """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hel"}}""",
                    ).joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" },
                ),
            )

        targets.forEach { target ->
            listOf(true, false).forEach { answering ->
                "${target.name}: Stop ${if (answering) "in the middle of the answer" else "before the answer"} closes the connection" {
                    val answers = if (answering) arrayOf(startOfStream(target.firstEvents)) else emptyArray()
                    SilentServer(*answers).use { server ->
                        val provider =
                            AiProvider(
                                namespaceId = UUID.randomUUID(),
                                name = "silent",
                                apiType = target.apiType,
                                baseUrl = server.baseUrl,
                                apiKey = "sk-test",
                            )
                        val accumulator = UsageAccumulator()
                        val firstChunk = CountDownLatch(1)
                        val run =
                            ChatClientProvider(ChatModelFactory(ObservationRegistry.NOOP, AnthropicProperties(false)))
                                .getChatClient(
                                    AiModel(aiProviderId = provider.id, apiModelName = "m", api = target.api),
                                    provider,
                                    accumulator = accumulator,
                                ).prompt("Hello")
                                .stream()
                                .content()
                                .subscribe({ firstChunk.countDown() }, {})
                        if (answering) firstChunk.await(10, TimeUnit.SECONDS) shouldBe true
                        eventually(10.seconds) { server.requests.get() shouldBe 1 }

                        // On its own thread: without the fix, closing the stream blocks on the provider's next byte.
                        thread(isDaemon = true) { run.dispose() }

                        eventually(1.seconds) { server.closed.get() shouldBe 1 }
                        // Long enough for the SDK to try again: it takes the closed connection for a network failure.
                        Thread.sleep(1_500)
                        withClue("requests received") { server.requests.get() shouldBe 1 }
                        withClue("a stopped run is not a failed one") { accumulator.failed shouldBe false }
                    }
                }
            }
        }

        "Responses: Stop during the second attempt, without the refused reasoning, closes that one" {
            val refusal = """{"error":{"message":"The encrypted content could not be verified."}}"""
            val badRequest =
                "HTTP/1.1 400 Bad Request\r\nContent-Type: application/json\r\nConnection: close\r\n" +
                    "Content-Length: ${refusal.length}\r\n\r\n$refusal"
            SilentServer(badRequest).use { server ->
                val reasoning =
                    ReasoningPart(null, null, OpaquePayload("openai.responses", "encrypted_content", "enc"), mapOf("itemId" to "rs_1"))
                val history = AssistantMessage.builder().part(reasoning).content("Hi").build()
                val run =
                    ChatModelFactory(ObservationRegistry.NOOP, AnthropicProperties(false))
                        .createChatModel(AiApiType.OpenAI, server.baseUrl, "sk-test", "m", api = ModelApi.RESPONSES)
                        .stream(Prompt(listOf(UserMessage("Hello"), history, UserMessage("Go on"))))
                        .subscribe({}, {})
                eventually(10.seconds) { server.requests.get() shouldBe 2 }

                thread(isDaemon = true) { run.dispose() }

                eventually(1.seconds) { server.closed.get() shouldBe 2 }
            }
        }
    })
