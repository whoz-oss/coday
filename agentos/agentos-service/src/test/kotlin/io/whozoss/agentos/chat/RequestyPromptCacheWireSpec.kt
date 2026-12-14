package io.whozoss.agentos.chat

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.AiProvider
import io.whozoss.agentos.sdk.aiProvider.ModelApi
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.openai.OpenAiChatModel
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.definition.ToolDefinition
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.node.ObjectNode
import java.time.Duration
import java.util.UUID

/**
 * Wire-level spec of [RequestyPromptCache] hooked into the real [ChatModelFactory] + [ChatClientProvider] chain:
 * what actually leaves AgentOS for an OpenAI-compatible provider, for blocking and streaming calls (the path agent
 * turns use), both through the OkHttp transport of the OpenAI SDK behind Spring AI 2.
 *
 * The loopback [ProviderStubServer] stands in for Requesty through the internal [ChatModelFactory] constructor;
 * the "not Requesty" cases keep the production host matching, which never matches 127.0.0.1.
 *
 * "Unchanged" is checked byte for byte against the construction path that existed before the setting: a plain
 * `OpenAiChatModel` built from its options alone, with no HTTP hook of ours.
 */
class RequestyPromptCacheWireSpec :
    StringSpec({
        val stub = ProviderStubServer().also { it.start() }
        val mapper = ObjectMapper()

        afterSpec { stub.stop() }
        beforeTest { stub.reset() }

        val claude = "anthropic/claude-sonnet-4-5"

        fun chatClient(
            ttl: PromptCacheTtl,
            requesty: Boolean,
            usageTracking: Boolean = true,
            modelName: String = claude,
            modelPattern: String = RequestyPromptCacheProperties.DEFAULT_MODEL_PATTERN,
            caseId: String? = "case-1",
        ): ChatClient {
            val usageConfig = UsageConfigProperties(enabled = usageTracking)
            val factory =
                ChatModelFactory(
                    ObservationRegistry.NOOP,
                    AnthropicProperties(promptCachingEnabled = true),
                    usageConfig,
                    RequestyPromptCacheProperties(modelPattern),
                    isRequestyBaseUrl = { baseUrl -> requesty || RequestyPromptCache.isRequesty(baseUrl) },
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
                )
            val model =
                AiModel(
                    metadata = EntityMetadata(id = UUID.randomUUID()),
                    aiProviderId = providerId,
                    apiModelName = modelName,
                    temperature = 0.7,
                    maxCompletionTokens = 1024,
                    api = ModelApi.CHAT_COMPLETIONS,
                )
            return ChatClientProvider(factory, usageConfig = usageConfig).getChatClient(
                model,
                provider,
                caseId = caseId,
                accumulator = if (usageTracking) UsageAccumulator() else null,
                promptCacheTtl = ttl,
            )
        }

        fun originalChatClient(modelName: String = claude): ChatClient {
            val options =
                OpenAiChatOptions
                    .builder()
                    // The OpenAI SDK behind Spring AI 2 expects the base URL to end with /v1, like ChatModelFactory sends it.
                    .baseUrl(ChatModelFactory.toOpenAiSdkBaseUrl(stub.baseUrl))
                    .apiKey("sk-test")
                    // The timeout is part of the headers the SDK sends (x-stainless-timeout): the reference must carry
                    // the one ChatModelFactory configures, or the framing comparison would differ for that reason only.
                    .timeout(AiProviderProperties().requestTimeout)
                    .temperature(0.7)
                    .model(modelName)
                    .maxCompletionTokens(1024)
                    .build()
            val model = OpenAiChatModel.builder().options(options).build()
            return ChatClient.builder(model).build()
        }

        val weatherTool =
            object : ToolCallback {
                override fun getToolDefinition(): ToolDefinition =
                    ToolDefinition
                        .builder()
                        .name("get_weather")
                        .description("Return the weather of a city")
                        .inputSchema("""{"type":"object","properties":{"city":{"type":"string"}},"required":["city"]}""")
                        .build()

                override fun call(toolInput: String): String = "sunny"
            }

        // A conversation in the middle of a tool round: the last message is a tool result, and the assistant
        // message before it only carries a tool call.
        fun prompt() =
            Prompt(
                listOf(
                    SystemMessage("You are a meticulous assistant."),
                    UserMessage("What is the weather in Paris?"),
                    AssistantMessage
                        .builder()
                        .content("")
                        .toolCalls(
                            listOf(
                                AssistantMessage.ToolCall(
                                    "call-1",
                                    "function",
                                    "get_weather",
                                    """{"city":"Paris"}""",
                                ),
                            ),
                        ).build(),
                    ToolResponseMessage
                        .builder()
                        .responses(listOf(ToolResponseMessage.ToolResponse("call-1", "get_weather", "sunny")))
                        .build(),
                ),
            )

        /** What the stub received: the raw body and the headers (names lowercased). */
        data class Sent(
            val body: String,
            val headers: Map<String, String>,
        ) {
            /** The headers that frame and authenticate the request; the host differs per connection only by port. */
            val framing: Map<String, String> get() = headers - "host"
        }

        /** The single chat completions request the stub received, its framing and authentication checked. */
        fun received(): Sent {
            val bodies = stub.requestBodies(ProviderStubServer.OPENAI_PATH)
            withClue("expected exactly one POST ${ProviderStubServer.OPENAI_PATH} to reach the stub") { bodies shouldHaveSize 1 }
            val sent = Sent(bodies.single(), stub.requestHeaders(ProviderStubServer.OPENAI_PATH).single())
            withClue("headers sent were: ${sent.headers}") {
                sent.headers["authorization"] shouldBe "Bearer sk-test"
                // A Content-Length, when sent, must match the body actually sent; otherwise the body is chunked.
                sent.headers["content-length"]?.let {
                    it shouldBe
                        sent.body
                            .toByteArray(Charsets.UTF_8)
                            .size
                            .toString()
                }
                    ?: (sent.headers["transfer-encoding"] shouldBe "chunked")
            }
            return sent
        }

        /** Sends the prompt blocking or streaming and returns what the stub received. */
        fun send(
            client: ChatClient,
            streaming: Boolean,
            prompt: Prompt = prompt(),
        ): Sent {
            stub.reset()
            stub.streaming = streaming
            val request = client.prompt(prompt).tools(weatherTool)
            val answer =
                if (streaming) {
                    request
                        .stream()
                        .chatResponse()
                        .collectList()
                        .block(Duration.ofSeconds(30))!!
                        .flatMap { it.results }
                        .joinToString("") { it.output.text.orEmpty() }
                } else {
                    request.call().content()
                }
            answer shouldBe "Done"
            return received()
        }

        fun JsonNode.message(role: String): JsonNode = get("messages").single { it.get("role").asString() == role }

        fun JsonNode.cacheControlCount(): Int = (if (has("cache_control")) 1 else 0) + values().sumOf { it.cacheControlCount() }

        fun assertMarkers(
            body: String,
            marker: String,
            model: String = claude,
        ) {
            val request = mapper.readTree(body)
            withClue("requesty.auto_cache must be false, body was: $body") {
                request.get("requesty")?.get("auto_cache")?.asBoolean() shouldBe false
            }
            val expected = mapper.readTree(marker)
            withClue("the system message must carry the cache_control $marker, body was: $body") {
                (
                    request
                        .message("system")
                        .get("content")
                        .last()
                        .get("cache_control") == expected
                ) shouldBe true
            }
            withClue("the last message (tool result) must carry the cache_control $marker, body was: $body") {
                val tool = request.message("tool")
                tool.get("tool_call_id").asString() shouldBe "call-1"
                (tool.get("content").last().get("cache_control") == expected) shouldBe true
            }
            withClue("the assistant tool-call message must not be touched, body was: $body") {
                request.message("assistant").cacheControlCount() shouldBe 0
            }
            request.cacheControlCount() shouldBe 2
            // The options Spring AI set are still there.
            request.get("model").asString() shouldBe model
            request.get("max_completion_tokens").asInt() shouldBe 1024
            request.get("tools").size() shouldBe 1
        }

        fun assertOneHourMarkers(
            body: String,
            model: String = claude,
        ) = assertMarkers(body, """{"type":"ephemeral","ttl":"1h"}""", model)

        listOf(false, true).forEach { streaming ->
            val mode = if (streaming) "streaming" else "blocking"

            "$mode, Requesty with 1h: the body carries 1h markers and turns automatic caching off" {
                val sent = send(chatClient(PromptCacheTtl.EXTENDED, requesty = true), streaming)

                assertOneHourMarkers(sent.body)
                (mapper.readTree(sent.body).get("stream")?.asBoolean() ?: false) shouldBe streaming
                // The rewritten body is sent with its own, exact length (checked in send).
                sent.headers["content-length"] shouldBe
                    sent.body
                        .toByteArray(Charsets.UTF_8)
                        .size
                        .toString()
            }

            "$mode, Requesty with 1h and usage tracking disabled: the body carries 1h markers" {
                assertOneHourMarkers(
                    send(
                        chatClient(PromptCacheTtl.EXTENDED, requesty = true, usageTracking = false),
                        streaming,
                    ).body,
                )
            }

            "$mode, Requesty with 5m: the body carries 5-minute markers and turns automatic caching off" {
                // Requesty's automatic caching never caches the first request of a run: the markers are explicit.
                val sent =
                    send(chatClient(PromptCacheTtl.STANDARD, requesty = true, usageTracking = false), streaming)

                assertMarkers(sent.body, """{"type":"ephemeral"}""")
                sent.headers["content-length"] shouldBe
                    sent.body
                        .toByteArray(Charsets.UTF_8)
                        .size
                        .toString()
            }

            "$mode, another provider with 1h: the body is byte-for-byte the one sent before the setting existed" {
                val baseline = send(originalChatClient(), streaming)
                val otherProvider =
                    send(chatClient(PromptCacheTtl.EXTENDED, requesty = false, usageTracking = false), streaming)

                otherProvider.body shouldBe baseline.body
                otherProvider.framing shouldBe baseline.framing
                otherProvider.body.contains("cache_control") shouldBe false
            }

            "$mode, a policy added by a custom model pattern on Requesty with 1h: the body carries 1h markers" {
                val policy = "policy/sonnet-with-fallback"
                val sent =
                    send(
                        chatClient(
                            PromptCacheTtl.EXTENDED,
                            requesty = true,
                            modelName = policy,
                            modelPattern = "(?i)claude|^policy/sonnet-with-fallback$",
                        ),
                        streaming,
                    )

                assertOneHourMarkers(sent.body, model = policy)
            }

            "$mode, a non-Claude model on Requesty with 1h: no cache marker, only the case id, tags and extra.TOOL are added" {
                val gpt = "openai/gpt-5"
                val baseline = send(originalChatClient(gpt), streaming)
                val otherModel =
                    send(
                        chatClient(PromptCacheTtl.EXTENDED, requesty = true, usageTracking = false, modelName = gpt),
                        streaming,
                    )

                otherModel.body.contains("cache_control") shouldBe false
                otherModel.body.contains("auto_cache") shouldBe false
                // Same request as before the setting, plus the metadata of the case and of the tool round it follows.
                val expected = mapper.readTree(baseline.body) as ObjectNode
                expected.set(
                    "requesty",
                    mapper.readTree(
                        """{"trace_id":"case-1","tags":["tool:get_weather"],"extra":{"case_id":"case-1","TOOL":"get_weather"}}""",
                    ),
                )
                (mapper.readTree(otherModel.body) == expected) shouldBe true
            }

            "$mode, a non-Claude model on Requesty without case id, first request of a run: the body is byte-for-byte the one sent before" {
                val gpt = "openai/gpt-5"
                val firstRequest = Prompt(listOf(SystemMessage("System"), UserMessage("What is the weather in Paris?")))
                val baseline = send(originalChatClient(gpt), streaming, firstRequest)
                val otherModel =
                    send(
                        chatClient(
                            PromptCacheTtl.EXTENDED,
                            requesty = true,
                            usageTracking = false,
                            modelName = gpt,
                            caseId = null,
                        ),
                        streaming,
                        firstRequest,
                    )

                otherModel.body shouldBe baseline.body
                otherModel.framing shouldBe baseline.framing
                otherModel.body.contains("requesty") shouldBe false
            }

            "$mode, a non-Claude model on Requesty, first request of a run: only the case metadata is added, no TOOL and no tag" {
                val gpt = "openai/gpt-5"
                val firstRequest = Prompt(listOf(SystemMessage("System"), UserMessage("What is the weather in Paris?")))
                val baseline = send(originalChatClient(gpt), streaming, firstRequest)
                val otherModel =
                    send(
                        chatClient(PromptCacheTtl.EXTENDED, requesty = true, usageTracking = false, modelName = gpt),
                        streaming,
                        firstRequest,
                    )

                val expected = mapper.readTree(baseline.body) as ObjectNode
                expected.set("requesty", mapper.readTree("""{"trace_id":"case-1","extra":{"case_id":"case-1"}}"""))
                (mapper.readTree(otherModel.body) == expected) shouldBe true
                otherModel.body.contains("cache_control") shouldBe false
            }

            "$mode, Requesty with 1h after a tool call: the body carries the case id, the tags and extra.TOOL next to the cache options" {
                val sent = send(chatClient(PromptCacheTtl.EXTENDED, requesty = true), streaming)

                assertOneHourMarkers(sent.body)
                (
                    mapper.readTree(sent.body).get("requesty") ==
                        mapper.readTree(
                            """{"auto_cache":false,"trace_id":"case-1","tags":["tool:get_weather"],
                            "extra":{"case_id":"case-1","TOOL":"get_weather"}}""",
                        )
                ) shouldBe true
            }

            "$mode, Requesty with 1h without case id after a tool call: the tool is there as tag and extra.TOOL, no case id" {
                val sent = send(chatClient(PromptCacheTtl.EXTENDED, requesty = true, caseId = null), streaming)

                (
                    mapper.readTree(sent.body).get("requesty") ==
                        mapper.readTree("""{"auto_cache":false,"tags":["tool:get_weather"],"extra":{"TOOL":"get_weather"}}""")
                ) shouldBe true
            }

            "$mode, Requesty, first request of a run: the cache markers and the case id are there but no TOOL and no tag" {
                val firstRequest = Prompt(listOf(SystemMessage("System"), UserMessage("What is the weather in Paris?")))
                val sent = send(chatClient(PromptCacheTtl.EXTENDED, requesty = true), streaming, firstRequest)

                (
                    mapper.readTree(sent.body).get("requesty") ==
                        mapper.readTree("""{"auto_cache":false,"trace_id":"case-1","extra":{"case_id":"case-1"}}""")
                ) shouldBe true
            }

            "$mode, another provider after a tool call: no requesty metadata" {
                val sent = send(chatClient(PromptCacheTtl.EXTENDED, requesty = false, usageTracking = false), streaming)

                sent.body.contains("requesty") shouldBe false
                sent.body.contains("case-1") shouldBe false
            }

            "$mode, Requesty with 1h and a body above the rewrite cap: the body is byte-for-byte the one sent before" {
                val huge =
                    Prompt(
                        listOf(
                            SystemMessage("System"),
                            UserMessage("a".repeat(RequestyRequestRewriter.MAX_REWRITE_BYTES.toInt())),
                        ),
                    )
                val baseline = send(originalChatClient(), streaming, huge)
                val oneHour =
                    send(chatClient(PromptCacheTtl.EXTENDED, requesty = true, usageTracking = false), streaming, huge)

                (oneHour.body == baseline.body) shouldBe true
                oneHour.body.contains("cache_control") shouldBe false
            }
        }
    })
