package io.whozoss.agentos.chat

import io.kotest.assertions.nondeterministic.eventually
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.agent.AgentInterrupt
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.aiProvider.ModelPricing
import io.whozoss.agentos.sdk.usage.LlmUsage
import io.whozoss.agentos.usage.CostRunStopped
import org.springframework.ai.anthropic.AnthropicChatOptions
import org.springframework.ai.anthropic.api.AnthropicApi
import org.springframework.ai.anthropic.api.AnthropicCacheOptions
import org.springframework.ai.anthropic.api.AnthropicCacheStrategy
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.SystemMessage
import org.springframework.ai.chat.messages.ToolResponseMessage
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.metadata.ChatResponseMetadata
import org.springframework.ai.chat.metadata.DefaultUsage
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.ToolCallingChatOptions
import org.springframework.ai.openai.api.OpenAiApi
import org.springframework.ai.tool.ToolCallback
import org.springframework.ai.tool.definition.ToolDefinition
import reactor.core.publisher.Flux
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

class UsageTrackingChatModelSpec :
    StringSpec({
        val model =
            AiModel(
                aiProviderId = UUID.randomUUID(),
                apiModelName = "test",
                pricing = ModelPricing(inputMTokens = 1_000_000.0, outputMTokens = 1_000_000.0),
            )

        fun response(
            tool: Boolean = false,
            withUsage: Boolean = true,
            text: String = if (tool) "" else "Done",
        ): ChatResponse {
            val message =
                AssistantMessage
                    .builder()
                    .content(text)
                    .toolCalls(if (tool) listOf(AssistantMessage.ToolCall("call-1", "function", "testTool", "{}")) else emptyList())
                    .build()
            val metadata = ChatResponseMetadata.builder()
            if (withUsage) metadata.usage(DefaultUsage(10, 5, 15, OpenAiApi.Usage(5, 10, 15, null, null)))
            return ChatResponse(listOf(Generation(message)), metadata.build())
        }

        fun toolCallback(action: () -> String): ToolCallback =
            object : ToolCallback {
                override fun getToolDefinition(): ToolDefinition =
                    ToolDefinition
                        .builder()
                        .name("testTool")
                        .description("Test tool")
                        .inputSchema("{\"type\":\"object\",\"properties\":{}}")
                        .build()

                override fun call(input: String): String = action()
            }

        "real ChatClient content terminal counts a synchronous response" {
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.call(any<Prompt>()) } returns response()
            val accumulator = UsageAccumulator()
            val client = ChatClient.builder(UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model)).build()
            client.prompt("Hello").call().content() shouldBe "Done"
            accumulator.total.totalTokens shouldBe 15L
            accumulator.total.estimatedCostUsd shouldBe 15.0
        }

        "the context figures of the accumulator come from the last call and the model's context window" {
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.call(any<Prompt>()) } returns response()
            val accumulator = UsageAccumulator()
            val windowed = model.copy(contextWindow = 200_000L)
            UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, windowed).call(Prompt("Hello"))
            accumulator.lastContextTokens shouldBe 15L
            accumulator.lastContextWindow shouldBe 200_000L
        }

        "a model without context window leaves the accumulator window unknown" {
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.call(any<Prompt>()) } returns response()
            val accumulator = UsageAccumulator()
            UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model).call(Prompt("Hello"))
            accumulator.lastContextTokens shouldBe 15L
            accumulator.lastContextWindow shouldBe null
        }

        "the cost split of a priced call adds up to the estimate" {
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.call(any<Prompt>()) } returns response()
            val accumulator = UsageAccumulator()
            UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model).call(Prompt("Hello"))
            // 10 input tokens and 5 output tokens at 1 per token.
            accumulator.pricedCostSplit() shouldBe CostSplit(10.0, 5.0, 0.0)
            accumulator.snapshot().knownCost shouldBe 15.0
        }

        "with a provider-reported cost the split keeps the estimate's proportions and adds up to the provider cost" {
            val reported = ProviderReportedCost()
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.call(any<Prompt>()) } answers {
                reported.report(30.0)
                response()
            }
            val accumulator = UsageAccumulator()
            UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model, providerCost = reported).call(Prompt("Hello"))
            accumulator.snapshot().knownCost shouldBe 30.0
            val split = accumulator.pricedCostSplit()
            split.input shouldBe (20.0 plusOrMinus 1e-9)
            split.output shouldBe (10.0 plusOrMinus 1e-9)
            split.cache shouldBe 0.0
            split.total shouldBe (30.0 plusOrMinus 1e-9)
        }

        "cache writes the provider reported outside the standard usage are counted as such, not as input" {
            val reported = ProviderReportedCost()
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.call(any<Prompt>()) } answers {
                // Requesty's caching_tokens: 6 of the 10 prompt tokens were written to the cache.
                reported.reportCacheWrites(6)
                response()
            }
            val accumulator = UsageAccumulator()
            val priced =
                model.copy(pricing = ModelPricing(inputMTokens = 1_000_000.0, outputMTokens = 1_000_000.0, cacheWrite = 2_000_000.0))
            UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, priced, providerCost = reported).call(Prompt("Hello"))

            accumulator.total.inputTokens shouldBe 4L
            accumulator.total.cacheWriteTokens shouldBe 6L
            accumulator.lastContextTokens shouldBe 15L
            // 4 input at 1, 6 written at 2, 5 output at 1.
            accumulator.total.estimatedCostUsd shouldBe (21.0 plusOrMinus 1e-9)
            accumulator.pricedCostSplit() shouldBe CostSplit(4.0, 5.0, 12.0)
        }

        "reported cache writes are ignored when the standard usage already counts them" {
            val reported = ProviderReportedCost()
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            val accumulator = UsageAccumulator()
            val anthropic = AnthropicApi.Usage(4, 5, 3, 0)
            every { raw.call(any<Prompt>()) } answers {
                reported.reportCacheWrites(6)
                ChatResponse(
                    listOf(Generation(AssistantMessage("Done"))),
                    ChatResponseMetadata.builder().usage(DefaultUsage(7, 5, 12, anthropic)).build(),
                )
            }
            UsageTrackingChatModel(raw, accumulator, AiApiType.Anthropic, model, providerCost = reported).call(Prompt("Hello"))

            accumulator.total.inputTokens shouldBe 4L
            accumulator.total.cacheWriteTokens shouldBe 3L
        }

        "a provider-reported cost without pricing is a known cost with no attribution" {
            val reported = ProviderReportedCost()
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.call(any<Prompt>()) } answers {
                reported.report(7.0)
                response()
            }
            val accumulator = UsageAccumulator()
            UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model.copy(pricing = null), providerCost = reported)
                .call(Prompt("Hello"))
            accumulator.snapshot().knownCost shouldBe 7.0
            accumulator.snapshot().unknownCalls shouldBe 0L
            accumulator.pricedCostSplit() shouldBe CostSplit.ZERO
        }

        "the cost split of a streamed call is recorded with the last usage" {
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.stream(any<Prompt>()) } returns Flux.just(response(), response(withUsage = false))
            val accumulator = UsageAccumulator()
            UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model).stream(Prompt("Hello")).blockLast(Duration.ofSeconds(2))
            accumulator.pricedCostSplit() shouldBe CostSplit(10.0, 5.0, 0.0)
        }

        "tool rounds each account native usage and wait before executing the tool" {
            val toolsExecuted = AtomicInteger()
            val requests = AtomicInteger()
            val callback =
                toolCallback {
                    toolsExecuted.incrementAndGet()
                    "ok"
                }
            val raw = mockk<ChatModel>()
            val options = ToolCallingChatOptions.builder().toolCallbacks(callback).build()
            every { raw.defaultOptions } returns options
            every { raw.stream(any<Prompt>()) } answers {
                val prompt = firstArg<Prompt>()
                (prompt.options as ToolCallingChatOptions).internalToolExecutionEnabled shouldBe false
                Flux.just(response(tool = requests.getAndIncrement() == 0))
            }
            val accumulator = UsageAccumulator()
            val permission = CompletableFuture<Void>()
            accumulator.beforeCall =
                { if (accumulator.hasData && !permission.isDone) permission else CompletableFuture.completedFuture(null) }
            val tracked = UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model)
            val result = tracked.stream(Prompt(listOf(UserMessage("Hello")), options)).collectList().toFuture()
            eventually(2.seconds) { accumulator.total.totalTokens shouldBe 15L }
            toolsExecuted.get() shouldBe 0
            requests.get() shouldBe 1
            result.isDone shouldBe false
            permission.complete(null)
            result
                .get(3, java.util.concurrent.TimeUnit.SECONDS)
                .last()
                .result.output.text shouldBe "Done"
            toolsExecuted.get() shouldBe 1
            requests.get() shouldBe 2
            accumulator.total.totalTokens shouldBe 30L
            accumulator.total.estimatedCostUsd shouldBe 30.0
        }

        "empty trailing chunk does not erase the native usage" {
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.stream(any<Prompt>()) } returns Flux.just(response(), response(withUsage = false))
            val accumulator = UsageAccumulator()
            UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model).stream(Prompt("Hello")).blockLast(Duration.ofSeconds(2))
            accumulator.total.totalTokens shouldBe 15L
            accumulator.total.estimatedCostUsd shouldBe 15.0
        }

        "stream error retains received usage and marks the invocation failed" {
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.stream(any<Prompt>()) } returns
                Flux.concat(Flux.just(response()), Flux.error(IllegalStateException("provider failure")))
            val accumulator = UsageAccumulator()
            shouldThrow<IllegalStateException> {
                UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model).stream(Prompt("Hello")).blockLast(Duration.ofSeconds(2))
            }
            accumulator.total.totalTokens shouldBe 15L
            accumulator.failed shouldBe true
        }

        listOf(false, true).forEach { streaming ->
            "unknown tool in ${if (streaming) "stream" else "call"} retains usage and marks the invocation failed" {
                val raw = mockk<ChatModel>()
                every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
                every { raw.call(any<Prompt>()) } returns response(tool = true)
                every { raw.stream(any<Prompt>()) } returns Flux.just(response(tool = true))
                val accumulator = UsageAccumulator()
                val tracked = UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model)

                shouldThrow<IllegalStateException> {
                    if (streaming) {
                        tracked.stream(Prompt("Hello")).blockLast(Duration.ofSeconds(2))
                    } else {
                        tracked.call(Prompt("Hello"))
                    }
                }

                accumulator.total.totalTokens shouldBe 15L
                accumulator.total.estimatedCostUsd shouldBe 15.0
                accumulator.snapshot().calls shouldBe 1L
                accumulator.failed shouldBe true
            }
        }

        "wrapped tool interruption retains synchronous usage without marking a failure" {
            val interruption = CompletionException(AgentInterrupt.AwaitAnswer("Continue?"))
            val options = ToolCallingChatOptions.builder().toolCallbacks(toolCallback { throw interruption }).build()
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns options
            every { raw.call(any<Prompt>()) } returns response(tool = true)
            val accumulator = UsageAccumulator()

            shouldThrow<CompletionException> {
                UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model).call(Prompt("Hello"))
            } shouldBe interruption

            accumulator.total.totalTokens shouldBe 15L
            accumulator.snapshot().calls shouldBe 1L
            accumulator.failed shouldBe false
        }

        "wrapped cost stop before a streaming tool retains usage without marking a failure" {
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.stream(any<Prompt>()) } returns Flux.just(response(tool = true))
            val accumulator = UsageAccumulator()
            accumulator.beforeCall = {
                if (accumulator.hasData) {
                    CompletableFuture.failedFuture(CompletionException(CostRunStopped()))
                } else {
                    CompletableFuture.completedFuture(null)
                }
            }

            shouldThrow<CostRunStopped> {
                UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model).stream(Prompt("Hello")).blockLast(Duration.ofSeconds(2))
            }

            accumulator.total.totalTokens shouldBe 15L
            accumulator.snapshot().calls shouldBe 1L
            accumulator.failed shouldBe false
        }

        "wrapped stream cancellation retains received usage without marking a failure" {
            val cancellation = CompletionException(CancellationException("cancelled"))
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.stream(any<Prompt>()) } returns Flux.concat(Flux.just(response()), Flux.error(cancellation))
            val accumulator = UsageAccumulator()

            shouldThrow<CompletionException> {
                UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model).stream(Prompt("Hello")).blockLast(Duration.ofSeconds(2))
            } shouldBe cancellation

            accumulator.total.totalTokens shouldBe 15L
            accumulator.snapshot().calls shouldBe 1L
            accumulator.failed shouldBe false
        }

        "recoverable tool error returned to the model does not fail the invocation" {
            val toolsExecuted = AtomicInteger()
            val callback =
                toolCallback {
                    toolsExecuted.incrementAndGet()
                    "Error executing tool: boom"
                }
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().toolCallbacks(callback).build()
            val requests = AtomicInteger()
            every { raw.stream(any<Prompt>()) } answers { Flux.just(response(tool = requests.getAndIncrement() == 0)) }
            val accumulator = UsageAccumulator()

            UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model)
                .stream(Prompt("Hello"))
                .blockLast(Duration.ofSeconds(2))
                ?.result
                ?.output
                ?.text shouldBe "Done"

            toolsExecuted.get() shouldBe 1
            requests.get() shouldBe 2
            accumulator.total.totalTokens shouldBe 30L
            accumulator.snapshot().calls shouldBe 2L
            accumulator.failed shouldBe false
        }

        "cancellation records the last usage exactly once" {
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.stream(any<Prompt>()) } returns Flux.concat(Flux.just(response()), Flux.never())
            val accumulator = UsageAccumulator()
            UsageTrackingChatModel(
                raw,
                accumulator,
                AiApiType.OpenAI,
                model,
            ).stream(Prompt("Hello")).take(1).blockLast(Duration.ofSeconds(2))
            accumulator.total.totalTokens shouldBe 15L
            accumulator.snapshot().calls shouldBe 1L
        }

        "mixed priced and unknown calls retain separate analytical facts" {
            val accumulator = UsageAccumulator()
            accumulator.record(LlmUsage(totalTokens = 10, estimatedCostUsd = 12.0))
            accumulator.record(LlmUsage(totalTokens = 20, estimatedCostUsd = null))
            accumulator.total.estimatedCostUsd shouldBe null
            accumulator.recordGroups().map { it.estimatedCostUsd } shouldBe listOf(12.0, null)
            accumulator.recordGroups().sumOf { it.totalTokens } shouldBe 30L
        }

        listOf(false, true).forEach { streaming ->
            val mode = if (streaming) "stream" else "call"

            /** [reply] gets the request index, and whether that request is the summary asked at the limit. */
            fun limitedRun(
                maxToolRounds: Int = 2,
                reply: (index: Int, summaryRequested: Boolean) -> ChatResponse,
            ): LoopingRun {
                val toolsExecuted = AtomicInteger()
                val options = ToolCallingChatOptions.builder().toolCallbacks(toolCallback { "ok".also { toolsExecuted.incrementAndGet() } }).build()
                val prompts = CopyOnWriteArrayList<Prompt>()
                fun answer(prompt: Prompt): ChatResponse {
                    val index = prompts.size
                    prompts.add(prompt)
                    val messages = prompt.instructions
                    val summaryRequested = messages.last() is UserMessage && messages.getOrNull(messages.size - 2) is ToolResponseMessage
                    return reply(index, summaryRequested)
                }
                val raw = mockk<ChatModel>()
                every { raw.defaultOptions } returns options
                every { raw.call(any<Prompt>()) } answers { answer(firstArg()) }
                every { raw.stream(any<Prompt>()) } answers { Flux.just(answer(firstArg())) }
                val accumulator = UsageAccumulator()
                val tracked = UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model, maxToolRounds = maxToolRounds)
                val prompt = Prompt(listOf(UserMessage("Hello")), options)
                val responses =
                    if (streaming) {
                        tracked.stream(prompt).collectList().block(Duration.ofSeconds(3))!!
                    } else {
                        listOf(tracked.call(prompt))
                    }
                return LoopingRun(responses, prompts, toolsExecuted.get(), accumulator)
            }

            fun LoopingRun.text() = responses.joinToString("") { it.result?.output?.text.orEmpty() }

            fun LoopingRun.limitMarker() = responses.last().metadata.get<Int>(UsageTrackingChatModel.MAX_ITERATIONS_REACHED)

            "$mode: tool calls requested past the limit are dropped and the model is asked to summarize" {
                val result = limitedRun { _, summaryRequested -> if (summaryRequested) response(text = "Summary") else response(tool = true) }

                result.text() shouldBe "Summary"
                result.limitMarker() shouldBe 2
                result.toolsExecuted shouldBe 2
                // The third request still asked for tools: the summary request replaces them.
                result.prompts.size shouldBe 4
                (result.prompts[3].instructions.last() as UserMessage).text shouldContain "Do not call any tool"
                result.prompts[3].instructions.dropLast(1) shouldBe result.prompts[2].instructions
                result.accumulator.snapshot().calls shouldBe 4L
                result.accumulator.failed shouldBe false
                if (!streaming) result.responses.single().metadata.usage.totalTokens shouldBe 15
            }

            "$mode: an answer right after the last allowed tool round completes the run normally" {
                val result = limitedRun { index, _ -> if (index < 2) response(tool = true) else response(text = "Finished") }

                result.text() shouldBe "Finished"
                result.limitMarker() shouldBe null
                result.toolsExecuted shouldBe 2
                result.prompts.size shouldBe 3
                result.prompts.none { (it.instructions.last() as? UserMessage)?.text?.contains("Do not call") == true } shouldBe true
            }

            "$mode: a summary that only calls a tool gets the fallback text" {
                val result = limitedRun { _, _ -> response(tool = true) }

                result.text() shouldBe "I reached the maximum number of tool rounds (2) before finishing. Ask me to continue."
                result.limitMarker() shouldBe 2
                result.toolsExecuted shouldBe 2
                result.accumulator.failed shouldBe false
            }

            "$mode: a summary that announces a tool call ends with the fallback text" {
                val result =
                    limitedRun { _, summaryRequested ->
                        if (summaryRequested) response(tool = true, text = "Let me check one more file.") else response(tool = true)
                    }

                result.text() shouldBe
                    "Let me check one more file.\n\nI reached the maximum number of tool rounds (2) before finishing. Ask me to continue."
                result.toolsExecuted shouldBe 2
            }

            "$mode: with a zero limit, an answer without tool calls is left untouched" {
                val result = limitedRun(maxToolRounds = 0) { _, _ -> response() }

                result.text() shouldBe "Done"
                result.limitMarker() shouldBe null
                result.prompts.single().instructions.single().text shouldBe "Hello"
            }
        }

        "a run that answers before the limit carries no limit marker" {
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
            every { raw.stream(any<Prompt>()) } returns Flux.just(response())
            val responses =
                UsageTrackingChatModel(raw, UsageAccumulator(), AiApiType.OpenAI, model, maxToolRounds = 2)
                    .stream(Prompt("Hello"))
                    .collectList()
                    .block(Duration.ofSeconds(2))!!
            responses.single().result.output.text shouldBe "Done"
            responses.single().metadata.containsKey(UsageTrackingChatModel.MAX_ITERATIONS_REACHED) shouldBe false
        }

        // -----------------------------------------------------------------------------------------
        // Convenience methods (call/stream with String or vararg Message): Kotlin `by delegate` does not
        // forward Java interface default methods, so they must reach the provider only through the
        // tracked call(prompt)/stream(prompt), never through the raw delegate's same-named methods.
        // -----------------------------------------------------------------------------------------

        fun Flux<String?>?.text() = this!!.collectList().block(Duration.ofSeconds(2))!!.joinToString("") { it.orEmpty() }

        val systemAndUser = listOf<Message>(SystemMessage("Be brief"), UserMessage("Hello"))
        val convenienceCalls =
            listOf(
                ConvenienceCall("call(String)", streaming = false, messages = listOf(UserMessage("Hello")), invoke = { it.call("Hello")!! }) {
                    verify(exactly = 0) { it.call(any<String>()) }
                },
                ConvenienceCall("call(vararg Message)", streaming = false, messages = systemAndUser, invoke = { it.call(*systemAndUser.toTypedArray())!! }) {
                    verify(exactly = 0) { it.call(*anyVararg<Message>()) }
                },
                ConvenienceCall("stream(String)", streaming = true, messages = listOf(UserMessage("Hello")), invoke = { it.stream("Hello").text() }) {
                    verify(exactly = 0) { it.stream(any<String>()) }
                },
                ConvenienceCall("stream(vararg Message)", streaming = true, messages = systemAndUser, invoke = { it.stream(*systemAndUser.toTypedArray()).text() }) {
                    verify(exactly = 0) { it.stream(*anyVararg<Message>()) }
                },
            )

        convenienceCalls.forEach { convenience ->
            "${convenience.name} goes through the tracked prompt call: answer, usage, external tool execution, given messages" {
                val raw = mockk<ChatModel>()
                every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
                val received = slot<Prompt>()
                every { raw.call(capture(received)) } returns response()
                every { raw.stream(capture(received)) } returns Flux.just(response())
                val accumulator = UsageAccumulator()
                val tracked = UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model)

                convenience.invoke(tracked) shouldBe "Done"

                accumulator.total.totalTokens shouldBe 15L
                accumulator.snapshot().calls shouldBe 1L
                verify(exactly = if (convenience.streaming) 0 else 1) { raw.call(any<Prompt>()) }
                verify(exactly = if (convenience.streaming) 1 else 0) { raw.stream(any<Prompt>()) }
                (received.captured.options as ToolCallingChatOptions).internalToolExecutionEnabled shouldBe false
                received.captured.instructions.map { it.messageType to it.text } shouldBe
                    convenience.messages.map { it.messageType to it.text }
                convenience.verifyNeverOnDelegate(raw)
            }

            "${convenience.name} honours the cost gate: CostRunStopped is thrown and the raw model is never called" {
                val raw = mockk<ChatModel>()
                every { raw.defaultOptions } returns ToolCallingChatOptions.builder().build()
                every { raw.call(any<Prompt>()) } returns response()
                every { raw.stream(any<Prompt>()) } returns Flux.just(response())
                val accumulator = UsageAccumulator()
                accumulator.beforeCall = { CompletableFuture.failedFuture(CompletionException(CostRunStopped())) }
                val tracked = UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model)

                shouldThrow<CostRunStopped> { convenience.invoke(tracked) }

                verify(exactly = 0) { raw.call(any<Prompt>()) }
                verify(exactly = 0) { raw.stream(any<Prompt>()) }
                convenience.verifyNeverOnDelegate(raw)
                accumulator.snapshot().calls shouldBe 0L
                accumulator.failed shouldBe false
            }
        }

        listOf(false, true).forEach { streaming ->
            val method = if (streaming) "stream(String)" else "call(String)"
            "$method with tools: the wrapper executes the tool itself, in two provider requests, accounting both" {
                val toolsExecuted = AtomicInteger()
                val requests = AtomicInteger()
                val options =
                    ToolCallingChatOptions
                        .builder()
                        .toolCallbacks(toolCallback { "ok".also { toolsExecuted.incrementAndGet() } })
                        .build()
                val raw = mockk<ChatModel>()
                every { raw.defaultOptions } returns options
                every { raw.call(any<Prompt>()) } answers { response(tool = requests.getAndIncrement() == 0) }
                every { raw.stream(any<Prompt>()) } answers { Flux.just(response(tool = requests.getAndIncrement() == 0)) }
                val accumulator = UsageAccumulator()
                val tracked = UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model)

                val answer = if (streaming) tracked.stream("Hello").text() else tracked.call("Hello")

                answer shouldBe "Done"
                toolsExecuted.get() shouldBe 1
                requests.get() shouldBe 2
                accumulator.total.totalTokens shouldBe 30L
                accumulator.snapshot().calls shouldBe 2L
            }
        }

        // Issue #1538: ChatClient reads the model's default options; the Java default method would return generic ones.
        "getDefaultOptions returns the delegate's own options instance, and a ChatClient on the tracked model sends them" {
            val providerOptions =
                AnthropicChatOptions
                    .builder()
                    .model("claude-sonnet-4-5")
                    .cacheOptions(AnthropicCacheOptions.builder().strategy(AnthropicCacheStrategy.CONVERSATION_HISTORY).build())
                    .build()
            val raw = mockk<ChatModel>()
            every { raw.defaultOptions } returns providerOptions
            val received = slot<Prompt>()
            every { raw.call(capture(received)) } returns response()
            val accumulator = UsageAccumulator()
            val tracked = UsageTrackingChatModel(raw, accumulator, AiApiType.Anthropic, model)

            tracked.defaultOptions shouldBeSameInstanceAs providerOptions

            ChatClient.builder(tracked).build().prompt("Hello").call().content() shouldBe "Done"

            val sent = received.captured.options as AnthropicChatOptions
            sent.cacheOptions.strategy shouldBe AnthropicCacheStrategy.CONVERSATION_HISTORY
            sent.internalToolExecutionEnabled shouldBe false
        }

        listOf(false, true).forEach { streaming ->
            "with runTools off, a ${if (streaming) "streamed" else "synchronous"} response asking for a tool is returned as is and no tool runs" {
                val toolsExecuted = AtomicInteger()
                val callback =
                    toolCallback {
                        toolsExecuted.incrementAndGet()
                        "ok"
                    }
                val options = ToolCallingChatOptions.builder().toolCallbacks(callback).build()
                val sent = CopyOnWriteArrayList<Prompt>()
                val raw = mockk<ChatModel>()
                every { raw.defaultOptions } returns options
                every { raw.call(any<Prompt>()) } answers { response(tool = true, text = "Let me check.").also { sent.add(firstArg()) } }
                every { raw.stream(any<Prompt>()) } answers { Flux.just(response(tool = true, text = "Let me check.")).also { sent.add(firstArg()) } }
                val accumulator = UsageAccumulator()
                val tracked = UsageTrackingChatModel(raw, accumulator, AiApiType.OpenAI, model, runTools = false)
                val prompt = Prompt(listOf(UserMessage("Hello")), options)

                val result =
                    if (streaming) {
                        tracked.stream(prompt).collectList().block(Duration.ofSeconds(2))!!.last()
                    } else {
                        tracked.call(prompt)
                    }

                result.hasToolCalls() shouldBe true
                result.result.output.text shouldBe "Let me check."
                toolsExecuted.get() shouldBe 0
                sent.size shouldBe 1
                (sent.single().options as ToolCallingChatOptions).internalToolExecutionEnabled shouldBe false
                accumulator.total.totalTokens shouldBe 15L
                accumulator.failed shouldBe false
            }

            "the exchange recorder keeps the last ${if (streaming) "streamed" else "synchronous"} request as sent, tool rounds included, and its answer" {
                val callback = toolCallback { "tool output" }
                val options = ToolCallingChatOptions.builder().toolCallbacks(callback).build()
                val sent = CopyOnWriteArrayList<Prompt>()
                val requests = AtomicInteger()
                val raw = mockk<ChatModel>()
                every { raw.defaultOptions } returns options
                every { raw.call(any<Prompt>()) } answers {
                    sent.add(firstArg())
                    response(tool = requests.getAndIncrement() == 0, text = "Round ${requests.get()}")
                }
                every { raw.stream(any<Prompt>()) } answers {
                    sent.add(firstArg())
                    Flux.just(response(tool = requests.getAndIncrement() == 0, text = "Round ${requests.get()}"))
                }
                val recorder = LlmExchangeRecorder()
                val tracked = UsageTrackingChatModel(raw, UsageAccumulator(), AiApiType.OpenAI, model, exchangeRecorder = recorder)
                val prompt = Prompt(listOf(UserMessage("Hello")), options)

                if (streaming) tracked.stream(prompt).blockLast(Duration.ofSeconds(2)) else tracked.call(prompt)

                sent.size shouldBe 2
                val exchange = recorder.lastExchange!!
                exchange.messages shouldBe sent.last().instructions
                exchange.messages.map { it.messageType.name } shouldBe listOf("USER", "ASSISTANT", "TOOL")
                // Only the answer to the last request, not the text of the tool round.
                exchange.responseText shouldBe "Round 2"
            }
        }
    })

private data class LoopingRun(
    val responses: List<ChatResponse>,
    val prompts: List<Prompt>,
    val toolsExecuted: Int,
    val accumulator: UsageAccumulator,
)

/** One convenience entry point of the model: how to call it, the messages it must hand to the provider, and its raw twin. */
private class ConvenienceCall(
    val name: String,
    val streaming: Boolean,
    val messages: List<Message>,
    val invoke: (UsageTrackingChatModel) -> String,
    /** Verifies that the raw delegate's same-named convenience method was never called. */
    val verifyNeverOnDelegate: (ChatModel) -> Unit,
)
