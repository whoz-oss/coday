package io.whozoss.agentos.chat

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.micrometer.observation.ObservationRegistry
import io.whozoss.agentos.config.UsageConfigProperties
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.ModelPricing
import io.whozoss.agentos.sdk.usage.LlmUsage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.Prompt
import java.time.Duration
import java.util.UUID

/**
 * [CostCalculator] on the usage the real Spring AI 2 adapters build from a provider response, not on hand-made
 * [org.springframework.ai.chat.metadata.Usage] objects: each test sends one request through a model built by
 * [ChatModelFactory] to the loopback [ProviderStubServer], which answers with cache counts, and checks the accounted
 * tokens and cost. This is what proves the assumptions [CostCalculator] documents (Anthropic `input_tokens` excludes
 * the cache, OpenAI `prompt_tokens` includes the cached tokens), for blocking and streaming calls.
 */
class CostCalculatorWireSpec :
    StringSpec({
        val stub = ProviderStubServer().also { it.start() }
        afterSpec { stub.stop() }
        beforeTest { stub.reset() }

        val pricing = ModelPricing(inputMTokens = 3.0, outputMTokens = 15.0, cacheRead = 0.3, cacheWrite = 3.75)
        val model = AiModel(aiProviderId = UUID.randomUUID(), apiModelName = "m", pricing = pricing)

        fun chatModel(apiType: AiApiType) =
            ChatModelFactory(
                ObservationRegistry.NOOP,
                AnthropicProperties(promptCachingEnabled = false),
                UsageConfigProperties(enabled = true),
                RequestyPromptCacheProperties(),
                isRequestyBaseUrl = { false },
            ).createChatModel(
                apiType = apiType,
                baseUrl = stub.baseUrl,
                apiKey = "sk-test",
                modelName = "m",
                maxCompletionTokens = 1024,
            )

        /** The usage of the last response of one call, the one [UsageTrackingChatModel] records. */
        fun accounted(
            apiType: AiApiType,
            streaming: Boolean,
        ): LlmUsage {
            val prompt = Prompt(listOf(UserMessage("Hello")))
            val responses: List<ChatResponse> =
                if (streaming) {
                    chatModel(apiType).stream(prompt).collectList().block(Duration.ofSeconds(30))!!
                } else {
                    listOf(chatModel(apiType).call(prompt))
                }
            return responses
                .map { CostCalculator.extract(it, apiType, model) }
                .lastOrNull { it != LlmUsage.ZERO }
                .shouldNotBeNull()
        }

        fun cost(
            input: Long,
            output: Long,
            read: Long,
            write: Long,
        ) = (input * 3.0 + output * 15.0 + read * 0.3 + write * 3.75) / 1_000_000.0

        listOf(false, true).forEach { streaming ->
            val mode = if (streaming) "stream" else "call"

            "$mode, Anthropic: input_tokens is billed as input, cache reads and writes at their own price" {
                // input_tokens (40) already excludes the 2000 cache reads and the 500 cache writes.
                val usage = """"input_tokens":40,"cache_read_input_tokens":2000,"cache_creation_input_tokens":500"""
                if (streaming) {
                    stub.enqueueSse(
                        ProviderStubServer.ANTHROPIC_PATH,
                        listOf(
                            "message_start" to
                                """{"type":"message_start","message":{"id":"msg","type":"message","role":"assistant","model":"m","content":[],"stop_reason":null,"stop_sequence":null,"usage":{$usage,"output_tokens":1}}}""",
                            "content_block_start" to """{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}}""",
                            "content_block_delta" to
                                """{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Done"}}""",
                            "content_block_stop" to """{"type":"content_block_stop","index":0}""",
                            "message_delta" to
                                """{"type":"message_delta","delta":{"stop_reason":"end_turn","stop_sequence":null},"usage":{$usage,"output_tokens":10}}""",
                            "message_stop" to """{"type":"message_stop"}""",
                        ).joinToString("") { (event, data) -> "event: $event\ndata: $data\n\n" },
                    )
                } else {
                    stub.anthropicJson =
                        """{"id":"msg","type":"message","role":"assistant","model":"m","content":[{"type":"text","text":"Done"}],"stop_reason":"end_turn","stop_sequence":null,"usage":{$usage,"output_tokens":10}}"""
                }

                val accounted = accounted(AiApiType.Anthropic, streaming)

                withClue(accounted) {
                    accounted.inputTokens shouldBe 40L
                    accounted.cacheReadTokens shouldBe 2000L
                    accounted.cacheWriteTokens shouldBe 500L
                    accounted.outputTokens shouldBe 10L
                    accounted.estimatedCostUsd.shouldNotBeNull() shouldBe (cost(40, 10, 2000, 500) plusOrMinus 1e-12)
                }
            }

            "$mode, OpenAI: the cached tokens are taken out of prompt_tokens and billed as cache reads" {
                // prompt_tokens (1000) includes the 300 cached tokens.
                val usage =
                    """"usage":{"prompt_tokens":1000,"completion_tokens":10,"total_tokens":1010,"prompt_tokens_details":{"cached_tokens":300}}"""
                if (streaming) {
                    stub.enqueueSse(
                        ProviderStubServer.OPENAI_PATH,
                        listOf(
                            """{"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{"role":"assistant","content":"Done"},"finish_reason":null}]}""",
                            """{"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}""",
                            """{"id":"c","object":"chat.completion.chunk","created":1,"model":"m","choices":[],$usage}""",
                            "[DONE]",
                        ).joinToString("") { "data: $it\n\n" },
                    )
                } else {
                    stub.openAiJson =
                        """{"id":"c","object":"chat.completion","created":1,"model":"m","choices":[{"index":0,"message":{"role":"assistant","content":"Done"},"finish_reason":"stop"}],$usage}"""
                }

                val accounted = accounted(AiApiType.OpenAI, streaming)

                withClue(accounted) {
                    accounted.inputTokens shouldBe 700L
                    accounted.cacheReadTokens shouldBe 300L
                    accounted.cacheWriteTokens shouldBe 0L
                    accounted.outputTokens shouldBe 10L
                    accounted.estimatedCostUsd.shouldNotBeNull() shouldBe (cost(700, 10, 300, 0) plusOrMinus 1e-12)
                }
            }
        }
    })
