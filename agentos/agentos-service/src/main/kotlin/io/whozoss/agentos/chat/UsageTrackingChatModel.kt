package io.whozoss.agentos.chat

import io.whozoss.agentos.agent.AgentInterrupt
import io.whozoss.agentos.agent.SteeringInbox
import io.whozoss.agentos.agent.ToolImagesProduced
import io.whozoss.agentos.config.LimitsConfigProperties
import io.whozoss.agentos.sdk.aiProvider.AiApiType
import io.whozoss.agentos.sdk.aiProvider.AiModel
import io.whozoss.agentos.sdk.usage.LlmUsage
import io.whozoss.agentos.usage.CostRunStopped
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.Message
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.metadata.ChatGenerationMetadata
import org.springframework.ai.chat.metadata.ChatResponseMetadata
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.model.MessageAggregator
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.tool.DefaultToolCallingManager
import org.springframework.ai.model.tool.ToolCallingChatOptions
import org.springframework.ai.model.tool.ToolCallingManager
import org.springframework.ai.model.tool.ToolExecutionResult
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletionException
import java.util.concurrent.atomic.AtomicReference

/**
 * Tracks each provider request, including AgentSimple's tool rounds. Spring AI's internal
 * tool loop is disabled: its cumulative Usage loses native cache counts. The same tool
 * callbacks are executed here, after accounting and the user's cost confirmation.
 * Native chunks are inspected BEFORE MessageAggregator discards their native metadata.
 *
 * After [maxToolRounds] tool rounds, a response that still asks for tools is not executed:
 * one more request asks the model to answer without tools and summarize its progress. That
 * summary never ends on a dropped tool call, and it carries [MAX_ITERATIONS_REACHED] in its
 * metadata so the agent can tell the user it stopped early. A response without tool calls at
 * that point completes the run normally.
 *
 * When the user of the run has sent a message (the run's [SteeringInbox]), a streamed call ends after the tools of its
 * round instead of sending the next request: the agent starts a new call whose conversation holds the message. Every
 * tool call of the round has run by then. Only the streamed path is concerned; without this model the agent takes
 * the message when the model ends its answer.
 *
 * A cost reported by the provider for a request ([providerCost]) replaces the pricing estimate, and the cache writes
 * it reported are counted as such instead of as plain input.
 */
class UsageTrackingChatModel(
    private val delegate: ChatModel,
    private val accumulator: UsageAccumulator,
    private val apiType: AiApiType,
    private val model: AiModel,
    private val toolManager: ToolCallingManager = DefaultToolCallingManager.builder().build(),
    private val maxToolRounds: Int = LimitsConfigProperties().agentMaxIterations,
    private val providerCost: ProviderReportedCost? = null,
) : ChatModel by delegate {
    /**
     * Kotlin `by delegate` does not forward Java interface default methods: without this override,
     * ChatClient would see generic DefaultChatOptions instead of the provider's options, and
     * provider-specific settings such as Anthropic cacheOptions would be lost (issue #1538).
     */
    override fun getDefaultOptions(): ChatOptions = delegate.defaultOptions

    /**
     * Needed because of limitation of Kotlin `by delegate`
     * Here default implementation provided by ChatModel is enough
     * because it already delegates to `call(prompt)`
     */
    override fun call(message: String?): String? {
        return super.call(message)
    }

    /**
     * Needed because of limitation of Kotlin `by delegate`
     * Here default implementation provided by ChatModel is enough
     * because it already delegates to `call(prompt)`
     */
    override fun call(vararg messages: Message?): String? {
        return super.call(*messages)
    }

    override fun call(prompt: Prompt): ChatResponse =
        try {
            callRound(externalTools(prompt), 0)
        } catch (e: Exception) {
            markFailure(e)
            throw e
        }

    private fun callRound(
        prompt: Prompt,
        round: Int,
    ): ChatResponse {
        val response = trackedCall(prompt)
        return when {
            !response.hasToolCalls() -> {
                response
            }

            round >= maxToolRounds -> {
                callSummary(prompt)
            }

            else -> {
                awaitPermission()
                val result = toolManager.executeToolCalls(prompt, response)
                if (result.returnDirect()) {
                    ChatResponse(ToolExecutionResult.buildGenerations(result))
                } else {
                    callRound(Prompt(result.conversationHistory(), prompt.options), round + 1)
                }
            }
        }
    }

    private fun trackedCall(prompt: Prompt): ChatResponse {
        awaitPermission()
        providerCost?.clear()
        return delegate.call(prompt).also {
            record(CostCalculator.extract(it, apiType, model))
        }
    }

    /** Keeps the provider's metadata (usage, id, model) and its generation unless the text must be completed. */
    private fun callSummary(prompt: Prompt): ChatResponse {
        val summary = trackedCall(summaryPrompt(prompt))
        val text = summary.result?.output?.text.orEmpty()
        val completed = completeSummary(text, droppedCall = summary.hasToolCalls())
        val generations =
            if (completed == text) {
                summary.results
            } else {
                val generationMetadata = summary.result?.metadata ?: ChatGenerationMetadata.NULL
                listOf(Generation(AssistantMessage(completed), generationMetadata))
            }
        return ChatResponse
            .builder()
            .from(summary)
            .generations(generations)
            .metadata(MAX_ITERATIONS_REACHED, maxToolRounds)
            .build()
    }

    /**
     * Needed because of limitation of Kotlin `by delegate`
     * Here default implementation provided by StreamingChatModel is enough
     * because it already delegates to `stream(prompt)`
     */
    override fun stream(message: String?): Flux<String?>? {
        return super.stream(message)
    }

    /**
     * Needed because of limitation of Kotlin `by delegate`
     * Here default implementation provided by StreamingChatModel is enough
     * because it already delegates to `stream(prompt)`
     */
    override fun stream(vararg messages: Message?): Flux<String?>? {
        return super.stream(*messages)
    }

    override fun stream(prompt: Prompt): Flux<ChatResponse> = streamRound(externalTools(prompt), 0).doOnError(::markFailure)

    private fun streamRound(
        prompt: Prompt,
        round: Int,
    ): Flux<ChatResponse> =
        Flux.defer {
            val aggregated = AtomicReference<ChatResponse?>(null)
            MessageAggregator().aggregate(trackedStream(prompt), aggregated::set).concatWith(
                Flux.defer {
                    val response = aggregated.get()
                    when {
                        response == null || !response.hasToolCalls() -> {
                            Flux.empty()
                        }

                        round >= maxToolRounds -> {
                            streamSummary(prompt)
                        }

                        else -> {
                            Mono
                                .fromFuture(accumulator.beforeCall())
                                .then(
                                    Mono
                                        .fromCallable { toolManager.executeToolCalls(prompt, response) }
                                        .subscribeOn(Schedulers.boundedElastic()),
                                ).flatMapMany { result ->
                                    when {
                                        result.returnDirect() -> {
                                            Flux.just(ChatResponse(ToolExecutionResult.buildGenerations(result)))
                                        }

                                        // The user sent a message while the tools ran: the agent rebuilds the
                                        // conversation with it, so no request leaves here. The message is claimed,
                                        // so that the user cannot take it back once the stream has ended for it.
                                        steeringInbox(prompt)?.claim() == true -> {
                                            Flux.empty()
                                        }

                                        else -> {
                                            streamRound(Prompt(result.conversationHistory(), prompt.options), round + 1)
                                        }
                                    }
                                }
                        }
                    }
                },
            )
        }

    /** The provider stream behind the cost gate; its last native usage is recorded once, however it ends. */
    private fun trackedStream(prompt: Prompt): Flux<ChatResponse> {
        val lastUsage = AtomicReference<LlmUsage?>(null)
        return Mono
            .fromFuture(accumulator.beforeCall())
            .thenMany(
                Flux.defer {
                    providerCost?.clear()
                    delegate.stream(prompt)
                },
            ).doOnNext { response ->
                val usage = CostCalculator.extract(response, apiType, model)
                if (usage != LlmUsage.ZERO) lastUsage.set(usage)
            }.doOnComplete { recordLast(lastUsage) }
            .doOnError { recordLast(lastUsage) }
            .doOnCancel { recordLast(lastUsage) }
    }

    private fun recordLast(lastUsage: AtomicReference<LlmUsage?>) {
        lastUsage.getAndSet(null)?.let { record(it) }
    }

    /**
     * Records one request. The cost split follows the estimate's proportions and is scaled to the final cost, so it
     * adds up to the provider's figure when that replaces the estimate. Without an estimate it stays unattributed.
     */
    private fun record(extracted: LlmUsage) {
        val estimated = withProviderCacheWrites(extracted)
        val final = withProviderCost(estimated)
        val split = CostCalculator.split(estimated, model.pricing)?.scaledTo(final.estimatedCostUsd)
        accumulator.record(final, model.contextWindow, split)
    }

    /**
     * Cache writes an OpenAI-compatible provider reported outside the standard usage (Requesty), which the standard
     * one counts as plain input. Ignored when the standard usage already carries cache writes (Anthropic).
     */
    private fun withProviderCacheWrites(usage: LlmUsage): LlmUsage =
        providerCost
            ?.takeCacheWrites()
            ?.takeIf { it > 0 && usage.cacheWriteTokens == 0L }
            ?.let { CostCalculator.withCacheWrites(usage, it, model.pricing) }
            ?: usage

    /** The provider's own figure is authoritative; the estimate remains the fallback. */
    private fun withProviderCost(usage: LlmUsage): LlmUsage =
        providerCost?.take()?.let { usage.copy(estimatedCostUsd = it) } ?: usage

    /** The summary is streamed as it comes; a last chunk adds what completes it, and the limit marker. */
    private fun streamSummary(prompt: Prompt): Flux<ChatResponse> =
        Flux.defer {
            val aggregated = AtomicReference<ChatResponse?>(null)
            MessageAggregator().aggregate(trackedStream(summaryPrompt(prompt)), aggregated::set).concatWith(
                Flux.defer {
                    val summary = aggregated.get()
                    val streamed = summary?.result?.output?.text.orEmpty()
                    val completed = completeSummary(streamed, droppedCall = summary?.hasToolCalls() == true)
                    Flux.just(limitReached(completed.removePrefix(streamed)))
                },
            )
        }

    /** Tools stay declared (Anthropic rejects a tool history without tool definitions): the prompt forbids them. */
    private fun summaryPrompt(prompt: Prompt): Prompt =
        Prompt(
            prompt.instructions +
                UserMessage(
                    "You have reached the maximum number of tool rounds for this turn ($maxToolRounds). " +
                        "Do not call any tool. Answer now, in the language of the conversation: summarize what you " +
                        "have done and found so far, then list what remains to be done. " +
                        "The user can ask you to continue.",
                ),
            prompt.options,
        )

    /** An empty summary, or one announcing a tool call that will not run, gets the fallback sentence. */
    private fun completeSummary(
        text: String,
        droppedCall: Boolean,
    ): String =
        when {
            text.isBlank() -> fallbackSummary()
            droppedCall -> "$text\n\n${fallbackSummary()}"
            else -> text
        }

    private fun fallbackSummary() =
        "I reached the maximum number of tool rounds ($maxToolRounds) before finishing. Ask me to continue."

    private fun limitReached(text: String) =
        ChatResponse(
            listOf(Generation(AssistantMessage(text))),
            ChatResponseMetadata.builder().keyValue(MAX_ITERATIONS_REACHED, maxToolRounds).build(),
        )

    /** The inbox [io.whozoss.agentos.agent.AgentSimple] declared on the prompt's tool context, when the run has one. */
    private fun steeringInbox(prompt: Prompt): SteeringInbox? =
        (prompt.options as? ToolCallingChatOptions)?.toolContext?.get(SteeringInbox.TOOL_CONTEXT_KEY) as? SteeringInbox

    private fun markFailure(error: Throwable) {
        val interrupted =
            generateSequence(error) { it.cause }.any {
                it is AgentInterrupt || it is ToolImagesProduced || it is CostRunStopped || it is CancellationException
            }
        if (!interrupted) accumulator.failed = true
    }

    private fun externalTools(prompt: Prompt): Prompt {
        val copied: ChatOptions = (prompt.options ?: delegate.defaultOptions).copy()
        val options = copied as? ToolCallingChatOptions ?: ToolCallingChatOptions.builder().build()
        options.internalToolExecutionEnabled = false
        return Prompt(prompt.instructions, options)
    }

    private fun awaitPermission() {
        try {
            accumulator.beforeCall().join()
        } catch (e: CompletionException) {
            throw (e.cause ?: e)
        }
    }

    companion object {
        /** Response metadata key: the tool round limit the run reached, set on its last response. */
        const val MAX_ITERATIONS_REACHED = "agentos.maxIterationsReached"
    }
}
