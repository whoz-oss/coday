package io.whozoss.agentos.chat

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.agent.ProviderErrorClassifier
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.ModelApi
import io.whozoss.agentos.sdk.aiProvider.ModelPricing
import io.whozoss.agentos.sdk.aiProvider.ReasoningEffort
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import io.whozoss.agentos.sdk.caseEvent.ErrorEventCodes
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.util.unwrapToProviderAiException
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.definition.ToolDefinition
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * What AgentOS sends to Anthropic's Messages API, and what it does with the answers: the real [ChatClientProvider] and
 * [ChatModelFactory], with the loopback [ProviderStubServer] standing in for Requesty or another host. The tool rounds
 * are streams recorded from Requesty, with placeholders for the signatures, in `src/test/resources/anthropic-messages`.
 */
class MessagesWireSpec :
    StringSpec({
        timeout = 60_000

        val stub = ProviderStubServer().also { it.start() }
        val path = ProviderStubServer.ANTHROPIC_PATH
        val mapper = ObjectMapper()

        afterSpec { stub.stop() }
        beforeTest { stub.reset() }

        fun client(
            accumulator: UsageAccumulator? = UsageAccumulator(),
            ttl: PromptCacheTtl = PromptCacheTtl.STANDARD,
            effort: ReasoningEffort? = ReasoningEffort.HIGH,
            maxCompletionTokens: Int? = null,
            requesty: Boolean = true,
            api: ModelApi? = null,
            baseUrl: String = stub.baseUrl,
        ): ChatClient {
            val usageConfig = UsageConfigProperties(enabled = true)
            val factory =
                ChatModelFactory(
                    ObservationRegistry.NOOP,
                    AnthropicProperties(promptCachingEnabled = true),
                    usageConfig,
                    isRequestyBaseUrl = { requesty },
                )
            val providerId = UUID.randomUUID()
            return ChatClientProvider(factory, usageConfig = usageConfig).getChatClient(
                AiModel(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    aiProviderId = providerId,
                    apiModelName = "policy/claude-opus",
                    temperature = 0.2,
                    maxCompletionTokens = maxCompletionTokens,
                    reasoningEffort = effort,
                    api = api,
                    // Far from the cost the provider reports, which must win.
                    pricing = ModelPricing(inputMTokens = 1_000_000.0, outputMTokens = 1_000_000.0),
                ),
                AiProvider(
                    metadata = EntityMetadata(id = providerId),
                    namespaceId = UUID.randomUUID(),
                    name = "stub",
                    apiType = AiApiType.OpenAI,
                    baseUrl = baseUrl,
                    apiKey = "sk-test",
                    headers = mapOf("X-Gateway" to "stub", "authorization" to "Bearer other", "X-Api-Key" to "other"),
                ),
                caseId = "case-1",
                accumulator = accumulator,
                promptCacheTtl = ttl,
            )
        }

        val weatherTool =
            object : ToolCallback {
                override fun getToolDefinition(): ToolDefinition =
                    ToolDefinition
                        .builder()
                        .name("get_weather")
                        .description("Return the weather of a city")
                        .inputSchema(
                            """{"type":"object","properties":{"city":{"${'$'}ref":"#/${'$'}defs/City"}},"required":["city"],""" +
                                """"${'$'}defs":{"City":{"type":"string"}},"additionalProperties":false,"anyOf":[{"required":["city"]}]}""",
                        ).build()

                override fun call(toolInput: String): String = "sunny"
            }

        val question = listOf(SystemMessage("You are a weather assistant."), UserMessage("What is the weather in Paris?"))

        fun ChatClient.stream(prompt: Prompt = Prompt(question)): List<ChatResponse> =
            prompt(prompt)
                .tools(weatherTool)
                .stream()
                .chatResponse()
                .collectList()
                .block(Duration.ofSeconds(30))!!

        fun List<ChatResponse>.text() = joinToString("") { it.result?.output?.text.orEmpty() }

        fun fixture(name: String) =
            checkNotNull(javaClass.getResourceAsStream("/anthropic-messages/$name.sse")).use { it.readAllBytes().toString(Charsets.UTF_8) }

        val toolRound = fixture("opus-thinking-text-tool-call")
        val textAnswer = fixture("haiku-redacted-thinking")

        fun requests(): List<JsonNode> = stub.requestBodies(path).map(mapper::readTree)

        /** The kinds of the blocks of each message of a request, as `role:type,type`. */
        fun JsonNode.shape(): List<String> =
            path("messages").values().map { message ->
                val content = message.path("content")
                val kinds = if (content.isString) "text" else content.values().joinToString(",") { it.path("type").asString() }
                message.path("role").asString() + ":" + kinds
            }

        listOf(
            "Requesty, Auto" to client(maxCompletionTokens = 1024, ttl = PromptCacheTtl.EXTENDED, baseUrl = "${stub.baseUrl}/v1"),
            "another host, the Messages API chosen" to
                client(maxCompletionTokens = 1024, ttl = PromptCacheTtl.EXTENDED, requesty = false, api = ModelApi.MESSAGES),
        ).forEach { (host, client) ->
            "$host: the request carries the key, the settings of the model and the tool with its definitions" {
                stub.streaming = true

                client.stream().text() shouldBe "Done"

                val headers = stub.requestHeaders(path).single()
                headers["authorization"] shouldBe "Bearer sk-test"
                headers["x-api-key"] shouldBe null
                headers["anthropic-version"] shouldBe "2023-06-01"
                headers["x-gateway"] shouldBe "stub"
                headers["x-session-id"] shouldBe null
                val marker = """"cache_control":{"type":"ephemeral","ttl":"1h"}"""
                val requesty =
                    if (host.startsWith("Requesty")) ""","requesty":{"auto_cache":false,"trace_id":"case-1","extra":{"case_id":"case-1"}}""" else ""
                requests().single() shouldBe
                    mapper.readTree(
                        """{"model":"policy/claude-opus","max_tokens":1024,"stream":true,
                            "thinking":{"type":"adaptive","display":"omitted"},"output_config":{"effort":"high"},
                            "system":[{"type":"text","text":"You are a weather assistant.",$marker}],
                            "messages":[{"role":"user","content":[{"type":"text","text":"What is the weather in Paris?",$marker}]}],
                            "tools":[{"name":"get_weather","description":"Return the weather of a city",$marker,"input_schema":
                                {"type":"object","properties":{"city":{"${'$'}ref":"#/${'$'}defs/City"}},"required":["city"],
                                "${'$'}defs":{"City":{"type":"string"}},"additionalProperties":false}}]$requesty}""",
                    )
            }
        }

        "a blocking call without a limit on the model asks for the default one, and the effort decides of the thinking" {
            listOf(ReasoningEffort.NONE, null).forEach { effort ->
                client(effort = effort, accumulator = null).prompt(Prompt(question)).call().content() shouldBe "Done"
            }

            val (none, unset) = requests()
            none.path("max_tokens").asInt() shouldBe 64_000
            none.path("thinking") shouldBe mapper.readTree("""{"type":"disabled"}""")
            (none.has("output_config") || unset.has("output_config") || unset.has("thinking")) shouldBe false
        }

        "a tool round: the thinking goes back first, the markers stay within four, the figures are Requesty's" {
            val cached = """"cache_creation_input_tokens":40,"cache_read_input_tokens":60"""
            stub.enqueueSse(path, toolRound.replace(""""cache_creation_input_tokens":0,"cache_read_input_tokens":0""", cached))
            stub.enqueueSse(path, textAnswer)
            val accumulator = UsageAccumulator()

            client(accumulator).stream().text() shouldEndWith "What can I help you with?"

            val second = requests().also { it.size shouldBe 2 }.last()
            second.shape() shouldBe listOf("user:text", "assistant:thinking,text,tool_use", "user:tool_result")
            val (thinking, _, call) = second.path("messages")[1].path("content").values().toList()
            thinking.path("signature").asString() shouldBe "sig-1"
            thinking.path("thinking").asString().startsWith("Checking 17×23=391") shouldBe true
            call.path("input") shouldBe mapper.readTree("""{"city":"Paris"}""")
            val result = second.path("messages")[2].path("content")[0]
            result.path("tool_use_id") shouldBe call.path("id")
            result.path("cache_control") shouldBe mapper.readTree("""{"type":"ephemeral","ttl":"5m"}""")
            second.toString().split("\"cache_control\"").size - 1 shouldBe 4

            accumulator.snapshot().calls shouldBe 2L
            accumulator.total.inputTokens shouldBe 413L + 88L
            accumulator.total.cacheReadTokens shouldBe 60L
            accumulator.total.cacheWriteTokens shouldBe 40L
            accumulator.total.outputTokens shouldBe 129L + 158L
            accumulator.total.estimatedCostUsd!! shouldBe (0.004232 + 0.0000878 plusOrMinus 1e-9)
        }

        "a tool call cut by the token limit does not end the run, and tells that it was cut" {
            stub.enqueueSse(path, fixture("haiku-truncated-tool-input").replace("write_file", "get_weather"))
            stub.enqueueSse(path, textAnswer)

            val finishReasons = client().stream().mapNotNull { it.result?.metadata?.finishReason?.takeIf(String::isNotEmpty) }

            finishReasons shouldBe listOf("max_tokens", "end_turn")
            requests().last().shape() shouldBe listOf("user:text", "assistant:text,tool_use", "user:tool_result")
        }

        "a blank text is not sent back, which the API would refuse" {
            stub.streaming = true
            stub.enqueueSse(path, toolRound.replace(Regex(""""text_delta","text":"[^"]*""""), """"text_delta","text":"\\n""""))

            client().stream(Prompt(question + AssistantMessage("\n") + UserMessage("Well?"))).text() shouldEndWith "Done"

            requests().last().shape() shouldBe listOf("user:text", "user:text", "assistant:thinking,tool_use", "user:tool_result")
        }

        val refusal = "messages.1.content.0: Invalid `signature` in `thinking` block. The block is bound to a different conversation."
        mapOf(
            "Anthropic's" to """{"type":"error","error":{"type":"invalid_request_error","message":"$refusal"}}""",
            "Requesty's" to """{"error":{"origin":"provider","message":"$refusal"}}""",
            "another" to """{"type":"error","error":{"type":"invalid_request_error","message":"messages.1.content.0: `thinking` or `redacted_thinking` blocks in the latest assistant message cannot be modified."}}""",
            "the one inside Requesty's" to """{"error":{"origin":"provider","message":"{\"error\":{\"message\":\"${refusal.replace("`", "\\\\`")}\"}}"}}""",
        ).forEach { (whose, body) ->
            "thinking refused in an error of the form of $whose: the request is sent once more, without it" {
                stub.streaming = true
                stub.enqueueSse(path, toolRound)
                stub.enqueueJson(path, body, 400)

                client().stream().text() shouldEndWith "Done"

                requests().map { it.shape().getOrNull(1) } shouldBe listOf(null, "assistant:thinking,text,tool_use", "assistant:text,tool_use")
            }
        }

        fun error(
            type: String,
            message: String,
        ) = """{"type":"error","error":{"type":"$type","message":"$message"}}"""

        "an HTTP error is classified, and is not sent again" {
            listOf(
                Triple(400, error("invalid_request_error", "prompt is too long: 213000 tokens > 200000 maximum"), ErrorEventCodes.CONTEXT_TOO_LARGE),
                Triple(401, error("authentication_error", "bad key"), ErrorEventCodes.PROVIDER_CLIENT_ERROR),
            ).forEach { (status, body, code) ->
                stub.reset()
                stub.enqueueJson(path, body, status)

                val failure = shouldThrow<RuntimeException> { client().stream() }

                withClue(body) { ProviderErrorClassifier.classify(failure.unwrapToProviderAiException(exposeBody = true)!!).code shouldBe code }
                requests().size shouldBe 1
            }
        }

        val cut = textAnswer.substringBefore("event: message_delta")
        mapOf(
            "an error inside" to cut + "event: error\ndata: ${error("overloaded_error", "Overloaded")}\n\n",
            "a cut" to cut,
        ).forEach { (what, sse) ->
            "$what the stream fails the run as a server error" {
                stub.enqueueSse(path, sse)

                val failure = shouldThrow<RuntimeException> { client().stream() }

                val cause = failure.unwrapToProviderAiException() ?: failure
                ProviderErrorClassifier.classify(cause).code shouldBe ErrorEventCodes.PROVIDER_SERVER_ERROR
            }
        }

        "Stop closes the connection of an answer that has gone silent" {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
                val closed =
                    CompletableFuture.supplyAsync {
                        server.accept().use { socket ->
                            val sse = cut.toByteArray()
                            socket.getOutputStream().run {
                                write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nTransfer-Encoding: chunked\r\n\r\n".toByteArray())
                                write("${sse.size.toString(16)}\r\n".toByteArray() + sse + "\r\n".toByteArray())
                                flush()
                            }
                            // The end of the stream, or its reset, is the client leaving.
                            runCatching { while (socket.getInputStream().read() >= 0) Unit }
                        }
                    }
                val lastText = CountDownLatch(1)
                val answer =
                    client(baseUrl = "http://127.0.0.1:${server.localPort}")
                        .prompt(Prompt(question))
                        .stream()
                        .chatResponse()
                        .subscribe { if (it.result?.output?.text.orEmpty().endsWith("with?")) lastText.countDown() }
                lastText.await(10, TimeUnit.SECONDS) shouldBe true
                // The client is now waiting for bytes that do not come.
                Thread.sleep(200)

                // Without the cancelled call, it would block until the next byte.
                CompletableFuture.runAsync(answer::dispose)

                closed.get(5, TimeUnit.SECONDS)
            }
        }
    })
