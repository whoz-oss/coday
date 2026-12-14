package io.whozoss.agentos.chat

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.agent.AgentSimple
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.actor.Actor
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.ModelApi
import io.whozoss.agentos.sdk.aiProvider.ModelPricing
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.caseEvent.ErrorEvent
import io.whozoss.agentos.sdk.caseEvent.ErrorEventCodes
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.util.ProviderCallException
import kotlinx.coroutines.flow.toList
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.definition.ToolDefinition
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.time.Duration
import java.util.UUID

/**
 * The Responses API as AgentOS uses it through Spring AI: what is sent to `/v1/responses`, what a run gets out of the
 * answer, and what the user reads when it fails. The answers are streams recorded from a GPT and a Gemini model through
 * Requesty (`src/test/resources/openai-responses`, encrypted reasoning replaced), or short hand-written ones.
 */
class OpenAiResponsesWireSpec :
    StringSpec({
        val stub = ProviderStubServer().also { it.start() }
        val path = ProviderStubServer.RESPONSES_PATH
        val mapper = ObjectMapper()
        afterSpec { stub.stop() }
        beforeTest { stub.reset() }

        val providerId = UUID.randomUUID()
        val provider =
            AiProvider(
                namespaceId = UUID.randomUUID(),
                name = "stub",
                apiType = AiApiType.OpenAI,
                baseUrl = stub.baseUrl,
                apiKey = "sk-test",
            )

        fun client(
            model: AiModel = AiModel(aiProviderId = providerId, apiModelName = "openai/gpt-5"),
            accumulator: UsageAccumulator? = null,
        ): ChatClient {
            val usageConfig = UsageConfigProperties(enabled = true)
            val factory =
                ChatModelFactory(
                    ObservationRegistry.NOOP,
                    AnthropicProperties(promptCachingEnabled = true),
                    usageConfig,
                    isRequestyBaseUrl = { true },
                )
            return ChatClientProvider(factory, usageConfig = usageConfig).getChatClient(model, provider, accumulator = accumulator)
        }

        class WeatherTool : ToolCallback {
            val inputs = mutableListOf<String>()

            override fun getToolDefinition(): ToolDefinition =
                ToolDefinition
                    .builder()
                    .name("get_weather")
                    .description("Return the weather of a city")
                    .inputSchema("""{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}""")
                    .build()

            override fun call(toolInput: String): String = "sunny".also { inputs += toolInput }
        }

        fun ask(
            client: ChatClient,
            streaming: Boolean,
            tool: ToolCallback = WeatherTool(),
        ): String {
            val request = client.prompt("What is the weather?").system("Be brief.").tools(tool)
            return if (streaming) {
                request
                    .stream()
                    .content()
                    .collectList()
                    .block(Duration.ofSeconds(20))!!
                    .joinToString("")
            } else {
                request.call().content().orEmpty()
            }
        }

        fun recorded(name: String): String =
            checkNotNull(javaClass.getResourceAsStream("/openai-responses/$name.sse")).use { it.readAllBytes().toString(Charsets.UTF_8) }

        fun sse(vararg events: String) = events.joinToString("") { "data: $it\n\n" }

        /** The next answer: the stream [sse], or for a blocking call the response its last event holds. */
        fun enqueue(
            streaming: Boolean,
            sse: String,
        ) {
            if (streaming) {
                stub.enqueueSse(path, sse)
            } else {
                val last = sse.lines().last { it.startsWith("data:") && "[DONE]" !in it }
                stub.enqueueJson(path, mapper.readTree(last.removePrefix("data:")).get("response").toString())
            }
        }

        fun requests(): List<JsonNode> = stub.requestBodies(path).map { mapper.readTree(it) }

        fun JsonNode.input(): List<JsonNode> = get("input").toList()

        fun List<JsonNode>.kinds() = map { if (it.path("role").asString("") == "user") "user" else it.get("type").asString() }

        listOf(false, true).forEach { streaming ->
            val mode = if (streaming) "streaming" else "blocking"

            "$mode: the request carries the settings of the model, asks to store nothing and to get the reasoning back" {
                stub.streaming = streaming
                val model =
                    AiModel(
                        aiProviderId = providerId,
                        apiModelName = "openai/gpt-5",
                        maxCompletionTokens = 1024,
                        reasoningEffort = ReasoningEffort.HIGH,
                    )

                ask(client(model), streaming) shouldBe "Done"

                val body = requests().single()
                body.get("model").asString() shouldBe "openai/gpt-5"
                body.get("instructions").asString() shouldBe "Be brief."
                body.input().map { it.path("role").asString() to it.path("content").asString() } shouldBe
                    listOf("user" to "What is the weather?")
                body.get("max_output_tokens").asInt() shouldBe 1024
                body.get("reasoning").get("effort").asString() shouldBe "high"
                body.get("store").asBoolean() shouldBe false
                body.get("include").single().asString() shouldBe "reasoning.encrypted_content"
                body
                    .get("tools")
                    .single()
                    .get("strict")
                    .asBoolean() shouldBe false
                // Reasoning models refuse a temperature: it is sent only when the model has one.
                body.has("temperature") shouldBe false
            }

            "$mode, GPT: the tool runs, and its result goes back after the reasoning, the text and the call" {
                val tool = WeatherTool()
                stub.streaming = streaming
                enqueue(streaming, recorded("gpt-reasoning-text-tool-call"))

                val text = ask(client(accumulator = UsageAccumulator()), streaming, tool)

                text shouldEndWith "Done"
                if (streaming) text shouldContain "Salzburg and Oslo"
                tool.inputs shouldBe listOf("""{"city":"Oslo"}""")
                val input = requests().last().input()
                input.kinds() shouldBe listOf("user", "reasoning", "message", "function_call", "function_call_output")
                input[1].get("encrypted_content").asString() shouldBe "encrypted-reasoning"
                input[4].get("call_id") shouldBe input[3].get("call_id")
                input[4].get("output").asString() shouldContain "sunny"
                // Requesty gives blank ids and refuses them back.
                input.filter { it.has("id") } shouldHaveSize 0
            }

            "$mode, Gemini: the two calls of one answer run, and both results go back after the reasoning" {
                val tool = WeatherTool()
                stub.streaming = streaming
                enqueue(streaming, recorded("gemini-two-tool-calls"))

                ask(client(accumulator = UsageAccumulator()), streaming, tool)

                tool.inputs shouldBe listOf("""{"city":"Paris"}""", """{"city":"Oslo"}""")
                requests().last().input().kinds() shouldBe
                    listOf("user", "reasoning", "function_call", "function_call", "function_call_output", "function_call_output")
            }

            "$mode: the cached and the written tokens are counted once, and the reported cost replaces the estimate" {
                fun answer(cost: String) =
                    sse(
                        """{"type":"response.completed","response":{"id":"r","object":"response","created_at":1,"status":"completed","model":"m",""" +
                            """"output":[{"id":"m","type":"message","role":"assistant","status":"completed",""" +
                            """"content":[{"type":"output_text","text":"Done","annotations":[]}]}],""" +
                            """"usage":{"input_tokens":1000,"input_tokens_details":{"cached_tokens":300,"cache_write_tokens":200},""" +
                            """"output_tokens":10,"total_tokens":1010$cost}}}""",
                    )
                val pricing = ModelPricing(inputMTokens = 3.0, outputMTokens = 15.0, cacheRead = 0.3, cacheWrite = 3.75)
                val model = AiModel(aiProviderId = providerId, apiModelName = "openai/gpt-5", pricing = pricing)
                val estimate = (500 * 3.0 + 10 * 15.0 + 300 * 0.3 + 200 * 3.75) / 1_000_000

                listOf("" to estimate, ""","cost":0.0123""" to 0.0123).forEach { (cost, expected) ->
                    val accumulator = UsageAccumulator()
                    enqueue(streaming, answer(cost))

                    ask(client(model, accumulator), streaming)

                    val usage = accumulator.total
                    listOf(usage.inputTokens, usage.cacheReadTokens, usage.cacheWriteTokens, usage.outputTokens) shouldBe
                        listOf(500L, 300L, 200L, 10L)
                    usage.estimatedCostUsd!! shouldBe (expected plusOrMinus 1e-12)
                }
            }

            listOf(
                "The encrypted content gAAA...Iw== could not be verified. Reason: Encrypted content could not be decrypted or parsed.",
                "messages.1.content.0: Invalid `signature` in `thinking` block",
            ).forEach { refusal ->
                "$mode: reasoning refused with '${refusal.take(30)}' is left out of a second attempt and of the next rounds" {
                    val toolCall = recorded("gpt-reasoning-text-tool-call")
                    stub.streaming = streaming
                    enqueue(streaming, toolCall)
                    stub.enqueueJson(path, mapper.writeValueAsString(mapOf("error" to mapOf("message" to refusal))), 400)
                    enqueue(streaming, toolCall)

                    ask(client(accumulator = UsageAccumulator()), streaming) shouldEndWith "Done"

                    val inputs = requests().map { it.input() }
                    inputs.map { input -> input.kinds().count { it == "reasoning" } } shouldBe listOf(0, 1, 0, 0)
                    inputs[2] shouldBe inputs[1].filter { it.path("type").asString("") != "reasoning" }
                }
            }

            "$mode: a 400 about something else is not sent again" {
                enqueue(streaming, recorded("gpt-reasoning-text-tool-call"))
                stub.enqueueJson(path, """{"error":{"message":"Unsupported value: 'temperature'"}}""", 400)

                shouldThrow<ProviderCallException> { ask(client(accumulator = UsageAccumulator()), streaming) }

                requests() shouldHaveSize 2
            }
        }

        // -------------------------------------------------------------------------
        // What the user reads when a call fails
        // -------------------------------------------------------------------------

        suspend fun errorOf(
            api: ModelApi = ModelApi.RESPONSES,
            exposeBody: Boolean = true,
        ): ErrorEvent =
            AgentSimple(
                name = "dev",
                chatClient = client(AiModel(aiProviderId = providerId, apiModelName = "m", api = api)),
                tools = emptyList(),
                llmProvider = "stub",
                llmModel = "m",
                exposeProviderResponseBody = exposeBody,
            ).run(
                listOf(
                    MessageEvent(
                        namespaceId = provider.namespaceId!!,
                        caseId = UUID.randomUUID(),
                        actor = Actor("user", "User", ActorRole.USER),
                        content = listOf(MessageContent.Text("Hello")),
                    ),
                ),
            ) { true }
                .toList()
                .filterIsInstance<ErrorEvent>()
                .single()

        val hint = "change the API of the model"

        listOf(
            Triple(404, """{"detail":"Not Found"}""", true),
            Triple(405, "", true),
            Triple(400, """{"error":{"message":"This model is only supported in v1/chat/completions"}}""", true),
            Triple(400, """{"error":{"message":"Unknown parameter: 'include'"}}""", false),
            Triple(401, """{"error":{"message":"Invalid key"}}""", false),
        ).forEach { (status, body, wrongApi) ->
            "$status $body: the message names the URL${if (wrongApi) ", the API and where to change it" else " only"}" {
                ModelApi.entries.forEach { api ->
                    val target =
                        when (api) {
                            ModelApi.RESPONSES -> path
                            ModelApi.MESSAGES -> ProviderStubServer.ANTHROPIC_PATH
                            ModelApi.CHAT_COMPLETIONS -> ProviderStubServer.OPENAI_PATH
                        }
                    stub.enqueueJson(target, body, status)

                    val error = errorOf(api)

                    error.message shouldContain "$status from POST ${stub.baseUrl}$target"
                    error.httpStatus shouldBe status
                    error.errorCode shouldBe ErrorEventCodes.PROVIDER_CLIENT_ERROR
                    withClue(error.message) { (hint in error.message) shouldBe wrongApi }
                    if (wrongApi) error.message shouldContain "called through the $api API"
                }
            }
        }

        val partial = """{"type":"response.output_text.delta","output_index":0,"content_index":0,"item_id":"","delta":"Hel"}"""
        listOf(
            Triple(
                "a failed response",
                """{"type":"response.failed","response":{"id":"r","object":"response","created_at":1,"status":"failed","model":"m","output":[],"error":{"code":"context_length_exceeded","message":"Your input exceeds the context window."}}}""",
                "Your input exceeds the context window." to ErrorEventCodes.CONTEXT_TOO_LARGE,
            ),
            Triple(
                "an error event",
                """{"type":"error","code":"server_error","message":"The model is overloaded.","param":null}""",
                "The model is overloaded." to ErrorEventCodes.PROVIDER_SERVER_ERROR,
            ),
            Triple(
                "an error object of a router",
                """{"error":{"message":"All upstreams are overloaded."}}""",
                "All upstreams are overloaded." to ErrorEventCodes.PROVIDER_SERVER_ERROR,
            ),
        ).forEach { (what, event, expected) ->
            val (text, code) = expected
            "$what inside a 200 stream is an error with its reason, hidden when provider bodies are" {
                listOf(true, false).forEach { exposeBody ->
                    stub.enqueueSse(path, sse(partial, event))

                    val error = errorOf(exposeBody = exposeBody)

                    error.message shouldContain "Error inside the answer from POST ${stub.baseUrl}$path"
                    if (exposeBody) error.message shouldContain text else error.message shouldNotContain text
                    error.errorCode shouldBe code
                }
            }
        }

        "an overloaded provider and a cut answer are errors the user can read" {
            stub.enqueueJson(path, """{"error":{"message":"Overloaded"}}""", 503)
            errorOf().run {
                message shouldContain "503 from POST"
                message shouldContain "Overloaded"
                errorCode shouldBe ErrorEventCodes.PROVIDER_SERVER_ERROR
            }

            stub.enqueueSse(path, sse(partial))
            errorOf().message shouldContain "The provider stopped before the end of the answer"
        }
    })
