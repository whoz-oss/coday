package io.whozoss.agentos.chat

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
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
 * Wire-level spec of the Messages API adapter: the real [ChatClientProvider] and [ChatModelFactory], with the loopback
 * [ProviderStubServer] standing in for Requesty, for blocking calls (RestClient) and streams (WebClient), as
 * [OpenAiResponsesWireSpec] does for the Responses API. Asserts on what AgentOS sends and on what it does with the
 * answers.
 *
 * The answers are the real streams recorded in `src/test/resources/anthropic-messages`, with the cache figures changed
 * where a test needs some.
 */
class AnthropicMessagesWireSpec :
    StringSpec({
        val stub = ProviderStubServer().also { it.start() }
        val mapper = ObjectMapper()
        val path = ProviderStubServer.ANTHROPIC_PATH

        afterSpec { stub.stop() }
        beforeTest { stub.reset() }

        val claude = "policy/claude-haiku"
        val fixture = "opus-thinking-text-tool-call"

        fun client(
            accumulator: UsageAccumulator? = null,
            ttl: PromptCacheTtl = PromptCacheTtl.STANDARD,
            maxCompletionTokens: Int? = 1024,
            effort: ReasoningEffort? = ReasoningEffort.HIGH,
            modelName: String = claude,
        ): ChatClient {
            val usageConfig = UsageConfigProperties(enabled = true)
            val factory =
                ChatModelFactory(
                    ObservationRegistry.NOOP,
                    AnthropicProperties(promptCachingEnabled = true),
                    usageConfig,
                    RequestyPromptCacheProperties(),
                    OpenAiResponsesProperties(),
                    RequestyMessagesProperties(),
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
                    maxCompletionTokens = maxCompletionTokens,
                    reasoningEffort = effort,
                    // The estimate would be far from the cost the provider reports: the reported one must win.
                    pricing = ModelPricing(inputMTokens = 1_000_000.0, outputMTokens = 1_000_000.0),
                )
            return ChatClientProvider(factory, usageConfig = usageConfig).getChatClient(
                model,
                provider,
                caseId = "case-1",
                accumulator = accumulator,
                promptCacheTtl = ttl,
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
            val request = client.prompt().system("You are a weather assistant.").user("What is the weather in Paris?")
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

        /** The recorded stream, with the cache figures [cacheFigures] (reads, writes) where a test needs some. */
        fun recorded(
            name: String,
            cacheFigures: Pair<Int, Int>? = null,
        ): Reply {
            val sse =
                MessagesFixtures.sse(name).let { original ->
                    cacheFigures?.let { (reads, writes) ->
                        original.replace(
                            "\"cache_creation_input_tokens\":0,\"cache_read_input_tokens\":0",
                            "\"cache_creation_input_tokens\":$writes,\"cache_read_input_tokens\":$reads",
                        )
                    } ?: original
                }
            return Reply(sse, MessagesFixtures.blockingBody(sse).toString())
        }

        fun sse(vararg events: Pair<String, String>) = events.joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" }

        /** A final text answer, with the usage the provider would report for it. */
        fun answer(
            text: String,
            input: Int = 10,
            cost: Double? = null,
            cacheReads: Int = 0,
            cacheWrites: Int = 0,
        ): Reply {
            val usage =
                """"input_tokens":$input,"cache_creation_input_tokens":$cacheWrites,"cache_read_input_tokens":$cacheReads,"output_tokens":5""" +
                    cost?.let { ""","cost":$it""" }.orEmpty()
            val body =
                """{"id":"msg_2","type":"message","role":"assistant","model":"m","content":[{"type":"text","text":"$text"}],""" +
                    """"stop_reason":"end_turn","usage":{$usage}}"""
            val events =
                sse(
                    "message_start" to """{"type":"message_start","message":{"id":"msg_2","model":"m","content":[],"usage":{$usage}}}""",
                    "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                    "content_block_delta" to """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"$text"}}""",
                    "content_block_stop" to """{"type":"content_block_stop","index":0}""",
                    "message_delta" to """{"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{$usage}}""",
                    "message_stop" to """{"type":"message_stop"}""",
                )
            return Reply(events, body)
        }

        fun requests(): List<JsonNode> = stub.requestBodies(path).map(mapper::readTree)

        /** The kinds of the blocks of each message of a request, as `role:type,type`. */
        fun shape(request: JsonNode): List<String> =
            request.get("messages").map { message -> message.get("role").asText() + ":" + message.get("content").joinToString(",") { it.get("type").asText() } }

        val textOfFirstRound = "19 × 21 = 399 is larger than 17 × 23 = 391, and next I'll call get_weather for Paris."

        // ---------------------------------------------------------------------------------------------
        // What is sent
        // ---------------------------------------------------------------------------------------------

        listOf(false, true).forEach { streaming ->
            val mode = if (streaming) "streaming" else "blocking"

            "$mode: the POST goes to /v1/messages with the key, the version, the headers of the provider and the case id" {
                stub.streaming = streaming

                ask(client(), streaming) shouldBe "Done"

                stub.requestBodies(ProviderStubServer.OPENAI_PATH) shouldHaveSize 0
                stub.requestBodies(ProviderStubServer.RESPONSES_PATH) shouldHaveSize 0
                val headers = stub.requestHeaders(path).single()
                headers["authorization"] shouldBe "Bearer sk-test"
                headers["anthropic-version"] shouldBe "2023-06-01"
                headers["x-gateway"] shouldBe "stub"
                headers["x-session-id"] shouldBe "case-1"
                headers["content-type"] shouldBe "application/json"
                val request = requests().single()
                request.get("model").asText() shouldBe claude
                request.get("system")[0].get("text").asText() shouldBe "You are a weather assistant."
                request.path("stream").asBoolean(false) shouldBe streaming
                request.get("max_tokens").asInt() shouldBe 1024
                request.get("temperature").asDouble() shouldBe 0.2
                request.get("thinking") shouldBe mapper.readTree("""{"type":"adaptive","display":"omitted"}""")
                request.get("output_config") shouldBe mapper.readTree("""{"effort":"high"}""")
                request.has("tool_choice") shouldBe false
            }

            "$mode: without a limit on the model max_tokens is the default one, which the API requires" {
                stub.streaming = streaming

                ask(client(maxCompletionTokens = null), streaming) shouldBe "Done"

                requests().single().get("max_tokens").asInt() shouldBe MessagesRequestMapper.DEFAULT_MAX_TOKENS
            }

            "$mode: the effort none disables the thinking, and no effort sends no thinking setting" {
                stub.streaming = streaming

                ask(client(effort = ReasoningEffort.NONE), streaming)
                ask(client(effort = null), streaming)

                val (none, unset) = requests().also { it shouldHaveSize 2 }
                none.get("thinking") shouldBe mapper.readTree("""{"type":"disabled"}""")
                none.has("output_config") shouldBe false
                unset.has("thinking") shouldBe false
                unset.has("output_config") shouldBe false
            }

            PromptCacheTtl.entries.forEach { ttl ->
                "$mode, $ttl prompt cache: the markers are on the system block and the last block, and the router's own caching is off" {
                    stub.streaming = streaming
                    val lifetime = if (ttl == PromptCacheTtl.EXTENDED) """{"type":"ephemeral","ttl":"1h"}""" else """{"type":"ephemeral"}"""

                    ask(client(ttl = ttl), streaming) shouldBe "Done"

                    val body = stub.requestBodies(path).single()
                    val request = mapper.readTree(body)
                    request.get("system")[0].get("cache_control") shouldBe mapper.readTree(lifetime)
                    request.get("messages").last().get("content").last().get("cache_control") shouldBe mapper.readTree(lifetime)
                    request.get("requesty") shouldBe mapper.readTree("""{"auto_cache":false}""")
                    body.split("cache_control").size - 1 shouldBe 2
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
            request.get("model").asText() shouldBe claude
            request.get("max_tokens").asInt() shouldBe 1024
            request.get("temperature").asDouble() shouldBe 0.2
            request.get("thinking").get("type").asText() shouldBe "adaptive"
            request.get("output_config").get("effort").asText() shouldBe "high"
            request.path("stream").asBoolean(false) shouldBe streaming
            request.get("tools").single().get("name").asText() shouldBe "get_weather"
            request.get("tools").single().get("input_schema").get("required").single().asText() shouldBe "city"
        }

        // The AgentOS loop (a usage accumulator: UsageTrackingChatModel runs the tools) and the one inside the model.
        listOf(true, false).forEach { tracked ->
            listOf(false, true).forEach { streaming ->
                val name = "${if (tracked) "with" else "without"} an accumulator, ${if (streaming) "streaming" else "blocking"}"

                "tool loop $name: the tool runs once, the second request sends back the thinking and the call, the options stay" {
                    val accumulator = if (tracked) UsageAccumulator() else null
                    val tool = WeatherTool()
                    enqueue(streaming, recorded(fixture, cacheFigures = 60 to 40))
                    enqueue(streaming, answer("It is sunny in Paris.", input = 700, cost = 0.0005, cacheReads = 400, cacheWrites = 30))

                    val text = ask(client(accumulator), streaming, tool)

                    // Text streamed before the tool call stays in the stream.
                    text shouldEndWith "It is sunny in Paris."
                    if (!streaming) text shouldBe "It is sunny in Paris."
                    // A stream gives the arguments as the model wrote them, a blocking answer gives an object.
                    tool.inputs.toList() shouldBe listOf(if (streaming) """{"city": "Paris"}""" else """{"city":"Paris"}""")
                    val (first, second) = requests().also { it shouldHaveSize 2 }
                    assertOptions(first, streaming)
                    assertOptions(second, streaming)
                    shape(first) shouldBe listOf("user:text")
                    shape(second) shouldBe listOf("user:text", "assistant:thinking,text,tool_use", "user:tool_result")
                    val assistant = second.get("messages")[1].get("content")
                    assistant[0].get("signature").asText() shouldBe "sig-1"
                    assistant[0].get("thinking").asText().startsWith("Checking 17×23=391") shouldBe true
                    assistant[1].get("text").asText() shouldBe textOfFirstRound
                    assistant[2].get("id").asText() shouldBe "toolu_bdrk_01Ga2Av1eqhWbJbfz1DsgQCD"
                    assistant[2].get("name").asText() shouldBe "get_weather"
                    assistant[2].get("input") shouldBe mapper.readTree("""{"city":"Paris"}""")
                    val result = second.get("messages")[2].get("content")[0]
                    result.get("tool_use_id").asText() shouldBe "toolu_bdrk_01Ga2Av1eqhWbJbfz1DsgQCD"
                    result.get("content").asText() shouldBe "sunny"
                    // The marker moved from the question to the newest block, and only the newest one has it.
                    first.get("messages")[0].get("content")[0].has("cache_control") shouldBe true
                    second.get("messages")[0].get("content")[0].has("cache_control") shouldBe false
                    result.has("cache_control") shouldBe true

                    accumulator?.let {
                        it.snapshot().calls shouldBe 2L
                        it.total.inputTokens shouldBe 413L + 700L
                        it.total.cacheReadTokens shouldBe 60L + 400L
                        it.total.cacheWriteTokens shouldBe 40L + 30L
                        it.total.estimatedCostUsd!! shouldBe (0.004232 + 0.0005 plusOrMinus 1e-9)
                    }
                }
            }
        }

        // ---------------------------------------------------------------------------------------------
        // Thinking refused by the provider
        // ---------------------------------------------------------------------------------------------

        val claudeRefusal =
            """{"error":{"origin":"provider","message":"messages.1.content.0: Invalid `signature` in `thinking` block"}}"""
        // The Anthropic error is a JSON string inside the JSON of the router: its quotes, and perhaps more, are escaped.
        val claudeRefusalInJson =
            """{"error":{"origin":"provider","message":"{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",""" +
                """\"message\":\"messages.1.content.0: Invalid \`signature\` in \`thinking\` block\"}}"}}"""
        val gptRefusal =
            """{"error":{"origin":"provider","message":"The encrypted content gAAA...Iw== could not be verified. """ +
                """Reason: Encrypted content could not be decrypted or parsed."}}"""

        mapOf(
            "Claude refuses the signature" to claudeRefusal,
            "Claude refuses the signature, in an error inside the error" to claudeRefusalInJson,
            "A policy that fell back to GPT refuses the encrypted content" to gptRefusal,
        ).forEach { (what, refusal) ->
            listOf(true, false).forEach { tracked ->
                listOf(false, true).forEach { streaming ->
                    val name = "${if (tracked) "with" else "without"} an accumulator, ${if (streaming) "streaming" else "blocking"}"

                    "$what ($name): the request is sent again without the thinking and the run succeeds" {
                        val tool = WeatherTool()
                        enqueue(streaming, recorded(fixture))
                        stub.enqueueError(path, 400, refusal)
                        enqueue(streaming, answer("It is sunny in Paris."))

                        val text = ask(client(if (tracked) UsageAccumulator() else null), streaming, tool)

                        text shouldEndWith "It is sunny in Paris."
                        tool.inputs shouldHaveSize 1
                        val (first, refused, retried) = requests().also { it shouldHaveSize 3 }
                        shape(first) shouldBe listOf("user:text")
                        shape(refused) shouldBe listOf("user:text", "assistant:thinking,text,tool_use", "user:tool_result")
                        shape(retried) shouldBe listOf("user:text", "assistant:text,tool_use", "user:tool_result")
                        retried.get("messages")[1].get("content").toList() shouldBe
                            refused.get("messages")[1].get("content").filter { it.get("type").asText() != "thinking" }
                    }
                }
            }
        }

        listOf(false, true).forEach { streaming ->
            "${if (streaming) "streaming" else "blocking"}: a 400 that is not about the thinking is not sent again" {
                val tool = WeatherTool()
                enqueue(streaming, recorded(fixture))
                stub.enqueueError(path, 400, """{"error":{"origin":"provider","message":"temperature is not supported with thinking"}}""")

                val failure = shouldThrow<RuntimeException> { ask(client(UsageAccumulator()), streaming, tool) }

                failure::class shouldBe if (streaming) WebClientResponseException.BadRequest::class else NonTransientAiException::class
                requests() shouldHaveSize 2
            }
        }

        // ---------------------------------------------------------------------------------------------
        // Errors
        // ---------------------------------------------------------------------------------------------

        val contextTooLarge =
            """{"error":{"origin":"provider","message":"{\"type\":\"error\",\"error\":{\"type\":\"invalid_request_error\",""" +
                """\"message\":\"prompt is too long: 213000 tokens > 200000 maximum\"}}"}}"""

        "streaming: an HTTP 400 for a too large prompt is a WebClientResponseException, classified as CONTEXT_TOO_LARGE" {
            stub.streaming = true
            stub.enqueueError(path, 400, contextTooLarge)

            val failure = shouldThrow<WebClientResponseException> { ask(client(), streaming = true) }

            failure.statusCode.value() shouldBe 400
            failure.responseBodyAsString shouldBe contextTooLarge
            ProviderErrorClassifier.classify(failure).code shouldBe ErrorEventCodes.CONTEXT_TOO_LARGE
        }

        "blocking: an HTTP 400 for a too large prompt is classified as CONTEXT_TOO_LARGE" {
            stub.enqueueError(path, 400, contextTooLarge)

            val failure = shouldThrow<NonTransientAiException> { ask(client(), streaming = false) }

            ProviderErrorClassifier.classify(failure).code shouldBe ErrorEventCodes.CONTEXT_TOO_LARGE
        }

        fun errorEvent(
            type: String,
            message: String,
        ) = """{"type":"error","error":{"type":"$type","message":"$message"}}"""

        "streaming: an error event inside a 200 stream becomes an HTTP error of the same kind, and CONTEXT_TOO_LARGE for a prompt too long" {
            val event = errorEvent("invalid_request_error", "prompt is too long: 213000 tokens > 200000 maximum")
            enqueue(true, Reply(sse("error" to event), ""))

            val failure = shouldThrow<WebClientResponseException> { ask(client(), streaming = true) }

            failure.statusCode.value() shouldBe 400
            ProviderErrorClassifier.classify(failure).code shouldBe ErrorEventCodes.CONTEXT_TOO_LARGE
        }

        "streaming: an overloaded error event after some text is an HTTP 529, a server error" {
            val start = """{"type":"message_start","message":{"id":"msg_1","model":"m","content":[],"usage":{"input_tokens":10}}}"""
            val block = """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}"""
            val text = """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hel"}}"""
            enqueue(true, Reply(sse("message_start" to start, "content_block_start" to block, "content_block_delta" to text, "error" to errorEvent("overloaded_error", "Overloaded")), ""))

            val failure = shouldThrow<WebClientResponseException> { ask(client(), streaming = true) }

            failure.statusCode.value() shouldBe 529
            ProviderErrorClassifier.classify(failure).code shouldBe ErrorEventCodes.PROVIDER_SERVER_ERROR
        }

        "blocking: an error given in a 200 body is classified as CONTEXT_TOO_LARGE for a prompt too long" {
            enqueue(false, Reply("", errorEvent("invalid_request_error", "prompt is too long: 213000 tokens > 200000 maximum")))

            val failure = shouldThrow<NonTransientAiException> { ask(client(), streaming = false) }

            ProviderErrorClassifier.classify(failure).code shouldBe ErrorEventCodes.CONTEXT_TOO_LARGE
        }

        "streaming: a stream cut before message_stop fails with a TransientAiException" {
            val text = """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Hel"}}"""
            val block = """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}"""
            enqueue(true, Reply(sse("content_block_start" to block, "content_block_delta" to text), ""))

            shouldThrow<TransientAiException> { ask(client(), streaming = true) }
        }
    })
