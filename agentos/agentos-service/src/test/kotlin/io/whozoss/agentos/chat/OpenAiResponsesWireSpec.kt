package io.whozoss.agentos.chat

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.agent.ProviderErrorClassifier
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.ModelPricing
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import io.whozoss.agentos.sdk.caseEvent.ErrorEventCodes
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.retry.NonTransientAiException
import org.springframework.ai.retry.TransientAiException
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.definition.ToolDefinition
import org.springframework.web.reactive.function.client.WebClientResponseException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Wire-level spec of the Responses API adapter: the real [ChatClientProvider] and [ChatModelFactory], with the loopback
 * [ProviderStubServer] standing in for Requesty, for blocking calls (RestClient) and streams (WebClient). Asserts on
 * what AgentOS sends and on what it does with the answers, as [ProviderOptionsWireSpec] does for chat completions.
 *
 * The answers are the real streams recorded in `src/test/resources/openai-responses`, with the cache figures changed
 * where a test needs some.
 */
class OpenAiResponsesWireSpec :
    StringSpec({
        val stub = ProviderStubServer().also { it.start() }
        val mapper = ObjectMapper()
        val path = ProviderStubServer.RESPONSES_PATH

        afterSpec { stub.stop() }
        beforeTest { stub.reset() }

        val gpt = "openai/gpt-6.1-terra"
        val claude = "bedrock/claude-haiku-5-5"

        fun client(
            modelName: String,
            accumulator: UsageAccumulator? = null,
        ): ChatClient {
            val usageConfig = UsageConfigProperties(enabled = true)
            val factory =
                ChatModelFactory(
                    ObservationRegistry.NOOP,
                    AnthropicProperties(promptCachingEnabled = true),
                    usageConfig,
                    RequestyPromptCacheProperties(),
                    OpenAiResponsesProperties(),
                    isRequestyBaseUrl = { true },
                )
            val providerId = UUID.randomUUID()
            val provider =
                AiProvider(
                    metadata = EntityMetadata(id = providerId),
                    namespaceId = UUID.randomUUID(),
                    name = "requesty-stub",
                    apiType = AiApiType.OpenAI,
                    baseUrl = stub.baseUrl,
                    apiKey = "sk-test",
                    // The second one must not replace the key.
                    headers = mapOf("X-Gateway" to "stub", "Authorization" to "Bearer other"),
                )
            val model =
                AiModel(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    aiProviderId = providerId,
                    apiModelName = modelName,
                    temperature = 0.2,
                    maxCompletionTokens = 1024,
                    reasoningEffort = ReasoningEffort.HIGH,
                    // The estimate would be far from the cost the provider reports: the reported one must win.
                    pricing = ModelPricing(inputMTokens = 1_000_000.0, outputMTokens = 1_000_000.0),
                )
            return ChatClientProvider(factory, usageConfig = usageConfig).getChatClient(
                model,
                provider,
                caseId = "case-1",
                accumulator = accumulator,
                promptCacheTtl = PromptCacheTtl.STANDARD,
            )
        }

        class WeatherTool : ToolCallback {
            val inputs = CopyOnWriteArrayList<String>()

            override fun getToolDefinition(): ToolDefinition =
                ToolDefinition
                    .builder()
                    .name("get_weather")
                    .description("Return the weather of a city")
                    .inputSchema("""{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}""")
                    .build()

            override fun call(toolInput: String): String {
                inputs += toolInput
                return "sunny"
            }
        }

        /** Sends the question, with the tool, and returns the text of the answer. */
        fun ask(
            client: ChatClient,
            streaming: Boolean,
            tool: ToolCallback? = null,
        ): String {
            val request = client.prompt().system("You are a weather assistant.").user("What is the weather in Oslo?")
            tool?.let { request.toolCallbacks(it) }
            return if (streaming) {
                request
                    .stream()
                    .chatResponse()
                    .collectList()
                    .block(Duration.ofSeconds(20))!!
                    .flatMap { it.results }
                    .joinToString("") { it.output.text.orEmpty() }
            } else {
                request.call().content().orEmpty()
            }
        }

        /** What the provider answers: as a stream, and as the body of a blocking call. */
        class Reply(
            val sse: String,
            val json: String,
        )

        fun enqueue(
            streaming: Boolean,
            reply: Reply,
        ) {
            stub.streaming = streaming
            if (streaming) stub.enqueueSse(path, reply.sse) else stub.enqueueJson(path, reply.json)
        }

        fun recorded(
            name: String,
            cacheFigures: Pair<Int, Int>? = null,
        ): Reply {
            val sse =
                ResponsesFixtures.sse(name).let { original ->
                    cacheFigures?.let { (reads, writes) ->
                        original.replace(
                            "\"cached_tokens\":0,\"cache_write_tokens\":0",
                            "\"cached_tokens\":$reads,\"cache_write_tokens\":$writes",
                        )
                    } ?: original
                }
            return Reply(sse, ResponsesFixtures.events(sse).last().path("response").toString())
        }

        fun sse(vararg events: Pair<String, String>) = events.joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" }

        fun delta(text: String) = "response.output_text.delta" to """{"type":"response.output_text.delta","output_index":0,"delta":"$text"}"""

        fun completed(response: String) = "response.completed" to """{"type":"response.completed","response":$response}"""

        /** A final text answer, with the usage the provider would report for it. */
        fun answer(
            text: String,
            input: Int = 10,
            cost: Double? = null,
            cacheReads: Int = 0,
            cacheWrites: Int? = null,
        ): Reply {
            val details = """"cached_tokens":$cacheReads${cacheWrites?.let { ""","cache_write_tokens":$it""" }.orEmpty()}"""
            val usage =
                """{"input_tokens":$input,"input_tokens_details":{$details},"output_tokens":5,"total_tokens":${input + 5}${cost?.let { ""","cost":$it""" }.orEmpty()}}"""
            val response =
                """{"id":"resp_2","status":"completed","model":"m","output":[{"type":"message","role":"assistant","content":[{"type":"output_text","text":"$text"}]}],"usage":$usage}"""
            return Reply(sse(delta(text), completed(response)), response)
        }

        fun requests(): List<JsonNode> = stub.requestBodies(path).map(mapper::readTree)

        fun kinds(request: JsonNode): List<String> = request.get("input").map { it.path("type").asText(it.path("role").asText()) }

        val textOfFirstRound =
            ResponsesFixtures
                .completedResponse("gpt-reasoning-text-tool-call")
                .path("output")
                .get(1)
                .path("content")
                .get(0)
                .path("text")
                .asText()

        // ---------------------------------------------------------------------------------------------
        // What is sent
        // ---------------------------------------------------------------------------------------------

        listOf(false, true).forEach { streaming ->
            val mode = if (streaming) "streaming" else "blocking"

            "$mode: the POST goes to /v1/responses with the key, the headers of the provider and the case id" {
                stub.streaming = streaming

                ask(client(gpt), streaming) shouldBe "Done"

                stub.requestBodies(ProviderStubServer.OPENAI_PATH) shouldHaveSize 0
                val headers = stub.requestHeaders(path).single()
                headers["authorization"] shouldBe "Bearer sk-test"
                headers["x-gateway"] shouldBe "stub"
                headers["x-session-id"] shouldBe "case-1"
                headers["content-type"] shouldBe "application/json"
                val request = requests().single()
                request.get("model").asText() shouldBe gpt
                request.get("instructions").asText() shouldBe "You are a weather assistant."
                request.path("stream").asBoolean(false) shouldBe streaming
            }

            mapOf(claude to true, gpt to false).forEach { (modelName, autoCache) ->
                val expectation =
                    if (autoCache) "a Claude model asks Requesty for automatic caching" else "a GPT model sends no requesty field"

                "$mode: $expectation, and no cache_control" {
                    stub.streaming = streaming

                    ask(client(modelName), streaming) shouldBe "Done"

                    val body = stub.requestBodies(path).single()
                    body shouldNotContain "cache_control"
                    val requesty = mapper.readTree(body).get("requesty")
                    if (autoCache) requesty.get("auto_cache").asBoolean() shouldBe true else (requesty == null) shouldBe true
                }
            }
        }

        // ---------------------------------------------------------------------------------------------
        // Tool loop
        // ---------------------------------------------------------------------------------------------

        fun assertOptions(
            request: JsonNode,
            streaming: Boolean,
        ) {
            request.get("model").asText() shouldBe gpt
            request.get("reasoning").get("effort").asText() shouldBe "high"
            request.get("max_output_tokens").asInt() shouldBe 1024
            request.get("temperature").asDouble() shouldBe 0.2
            request.get("store").asBoolean() shouldBe false
            request.path("stream").asBoolean(false) shouldBe streaming
            request.get("tools").single().get("name").asText() shouldBe "get_weather"
        }

        // The AgentOS loop (a usage accumulator: UsageTrackingChatModel runs the tools) and Spring AI's own, inside the model.
        listOf(true, false).forEach { tracked ->
            listOf(false, true).forEach { streaming ->
                val name = "${if (tracked) "with" else "without"} an accumulator, ${if (streaming) "streaming" else "blocking"}"

                "tool loop $name: the tool runs once, the second request sends back what the model produced, the options stay" {
                    val accumulator = if (tracked) UsageAccumulator() else null
                    val tool = WeatherTool()
                    enqueue(streaming, recorded("gpt-reasoning-text-tool-call", cacheFigures = 60 to 40))
                    enqueue(streaming, answer("It is sunny in Oslo.", input = 700, cost = 0.0005, cacheReads = 400, cacheWrites = 30))

                    val text = ask(client(gpt, accumulator), streaming, tool)

                    // Text streamed before the tool call stays in the stream.
                    text shouldEndWith "It is sunny in Oslo."
                    if (!streaming) text shouldBe "It is sunny in Oslo."
                    tool.inputs.toList() shouldBe listOf("""{"city":"Oslo"}""")
                    val (first, second) = requests().also { it shouldHaveSize 2 }
                    assertOptions(first, streaming)
                    assertOptions(second, streaming)
                    kinds(first) shouldBe listOf("user")
                    kinds(second) shouldBe listOf("user", "reasoning", "assistant", "function_call", "function_call_output")
                    val input = second.get("input")
                    input[1].get("encrypted_content").asText() shouldBe "encrypted-reasoning"
                    input[1].has("id") shouldBe false
                    input[2].get("content").asText() shouldBe textOfFirstRound
                    input[3].get("call_id").asText() shouldBe "call_0oVJ8U4WTENlBfdqyYH3hpFr"
                    input[3].get("name").asText() shouldBe "get_weather"
                    input[3].get("arguments").asText() shouldBe """{"city":"Oslo"}"""
                    input[4].get("call_id").asText() shouldBe "call_0oVJ8U4WTENlBfdqyYH3hpFr"
                    input[4].get("output").asText() shouldBe "sunny"

                    accumulator?.let {
                        it.snapshot().calls shouldBe 2L
                        it.total.cacheReadTokens shouldBe 60L + 400L
                        it.total.cacheWriteTokens shouldBe 40L + 30L
                        it.total.estimatedCostUsd!! shouldBe (0.001 + 0.0005 plusOrMinus 1e-9)
                    }
                }
            }
        }

        // ---------------------------------------------------------------------------------------------
        // Reasoning refused by the provider
        // ---------------------------------------------------------------------------------------------

        val openAiRefusal =
            """{"error":{"origin":"provider","message":"The encrypted content gAAA...Iw== could not be verified. """ +
                """Reason: Encrypted content could not be decrypted or parsed."}}"""
        val claudeRefusal =
            """{"error":{"origin":"provider","message":"messages.1.content.0: Invalid `signature` in `thinking` block"}}"""

        class Refusal(
            val what: String,
            val modelName: String,
            val fixture: String,
            val body: String,
            val tracked: List<Boolean>,
        )

        listOf(
            Refusal("OpenAI refuses the encrypted content", gpt, "gpt-reasoning-text-tool-call", openAiRefusal, listOf(true, false)),
            Refusal("Claude refuses the signature", claude, "claude-reasoning-tool-call", claudeRefusal, listOf(false)),
        ).forEach { refusal ->
            refusal.tracked.forEach { tracked ->
                listOf(false, true).forEach { streaming ->
                    val name = "${if (tracked) "with" else "without"} an accumulator, ${if (streaming) "streaming" else "blocking"}"

                    "${refusal.what} ($name): the request is sent again without it and the run succeeds" {
                        val tool = WeatherTool()
                        enqueue(streaming, recorded(refusal.fixture))
                        stub.enqueueError(path, 400, refusal.body)
                        enqueue(streaming, answer("It is sunny in Oslo."))

                        val text = ask(client(refusal.modelName, if (tracked) UsageAccumulator() else null), streaming, tool)

                        text shouldEndWith "It is sunny in Oslo."
                        tool.inputs shouldHaveSize 1
                        val (first, refused, retried) = requests().also { it shouldHaveSize 3 }
                        kinds(first) shouldBe listOf("user")
                        kinds(refused)[1] shouldBe "reasoning"
                        retried.get("input").toList() shouldBe refused.get("input").filter { it.path("type").asText() != "reasoning" }
                    }
                }
            }
        }

        listOf(false, true).forEach { streaming ->
            "${if (streaming) "streaming" else "blocking"}: a 400 that is not about the reasoning is not sent again" {
                val tool = WeatherTool()
                enqueue(streaming, recorded("gpt-reasoning-text-tool-call"))
                stub.enqueueError(path, 400, """{"error":{"origin":"provider","message":"Unsupported value: 'temperature'"}}""")

                val failure = shouldThrow<RuntimeException> { ask(client(gpt, UsageAccumulator()), streaming, tool) }

                failure::class shouldBe if (streaming) WebClientResponseException.BadRequest::class else NonTransientAiException::class
                requests() shouldHaveSize 2
            }
        }

        // ---------------------------------------------------------------------------------------------
        // Errors
        // ---------------------------------------------------------------------------------------------

        val contextTooLarge =
            """{"error":{"origin":"provider","message":"Your input is 1100057 tokens, which exceeds the model's maximum """ +
                """of 1000000 tokens. Please reduce your input and try again."}}"""

        "streaming: an HTTP 400 for a too large input is a WebClientResponseException, classified as CONTEXT_TOO_LARGE" {
            stub.streaming = true
            stub.enqueueError(path, 400, contextTooLarge)

            val failure = shouldThrow<WebClientResponseException> { ask(client(gpt), streaming = true) }

            failure.statusCode.value() shouldBe 400
            failure.responseBodyAsString shouldBe contextTooLarge
            ProviderErrorClassifier.classify(failure).code shouldBe ErrorEventCodes.CONTEXT_TOO_LARGE
        }

        "blocking: an HTTP 400 for a too large input is classified as CONTEXT_TOO_LARGE" {
            stub.enqueueError(path, 400, contextTooLarge)

            val failure = shouldThrow<NonTransientAiException> { ask(client(gpt), streaming = false) }

            ProviderErrorClassifier.classify(failure).code shouldBe ErrorEventCodes.CONTEXT_TOO_LARGE
        }

        val failedInStream =
            """{"id":"resp_1","status":"failed","error":{"code":"context_length_exceeded","message":"Your input exceeds the context window."}}"""

        "streaming: a response.failed event inside a 200 stream becomes the same exception, and CONTEXT_TOO_LARGE" {
            enqueue(true, Reply(sse("response.failed" to """{"type":"response.failed","response":$failedInStream}"""), failedInStream))

            val failure = shouldThrow<WebClientResponseException> { ask(client(gpt), streaming = true) }

            failure.statusCode.value() shouldBe 400
            ProviderErrorClassifier.classify(failure).code shouldBe ErrorEventCodes.CONTEXT_TOO_LARGE
        }

        "blocking: a failed response inside a 200 body is classified as CONTEXT_TOO_LARGE" {
            enqueue(false, Reply("", failedInStream))

            val failure = shouldThrow<NonTransientAiException> { ask(client(gpt), streaming = false) }

            ProviderErrorClassifier.classify(failure).code shouldBe ErrorEventCodes.CONTEXT_TOO_LARGE
        }

        "streaming: a stream cut before its last event fails with a TransientAiException" {
            enqueue(true, Reply(sse(delta("Hel")), ""))

            shouldThrow<TransientAiException> { ask(client(gpt), streaming = true) }
        }

        // ---------------------------------------------------------------------------------------------
        // Streams
        // ---------------------------------------------------------------------------------------------

        "streaming: an event larger than 256 KB is read" {
            val text = "x".repeat(300_000)
            val response = """{"id":"resp_1","status":"completed","model":"m","output":[],"usage":{"input_tokens":10,"output_tokens":5,"total_tokens":15}}"""
            enqueue(true, Reply(sse(delta(text), completed(response)), ""))

            ask(client(gpt), streaming = true) shouldBe text
        }

        listOf(false, true).forEach { tracked ->
            "streaming ${if (tracked) "with" else "without"} an accumulator: cancelling after the first chunk does not fail" {
                enqueue(true, recorded("gpt-reasoning-text-tool-call"))

                val chunks =
                    client(gpt, if (tracked) UsageAccumulator() else null)
                        .prompt()
                        .user("What is the weather in Oslo?")
                        .stream()
                        .chatResponse()
                        .take(1)
                        .collectList()
                        .block(Duration.ofSeconds(20))!!

                chunks.single().result.output.text shouldBe "Sal"
            }
        }
    })
