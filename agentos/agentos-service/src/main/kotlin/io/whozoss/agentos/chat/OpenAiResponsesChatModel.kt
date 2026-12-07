package io.whozoss.agentos.chat

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationRegistry
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor
import mu.KLogging
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.model.Generation
import org.springframework.ai.chat.observation.ChatModelObservationContext
import org.springframework.ai.chat.observation.ChatModelObservationDocumentation
import org.springframework.ai.chat.observation.DefaultChatModelObservationConvention
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.model.ModelOptionsUtils
import org.springframework.ai.model.tool.DefaultToolCallingManager
import org.springframework.ai.model.tool.DefaultToolExecutionEligibilityPredicate
import org.springframework.ai.model.tool.ToolCallingChatOptions
import org.springframework.ai.model.tool.ToolCallingManager
import org.springframework.ai.model.tool.ToolExecutionResult
import org.springframework.ai.openai.OpenAiChatOptions
import org.springframework.ai.retry.NonTransientAiException
import org.springframework.ai.retry.RetryUtils
import org.springframework.ai.retry.TransientAiException
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.bind.DefaultValue
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpRequest
import org.springframework.http.HttpStatus
import org.springframework.http.HttpStatusCode
import org.springframework.http.MediaType
import org.springframework.retry.support.RetryTemplate
import org.springframework.web.client.RestClient
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.WebClientResponseException
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import reactor.core.scheduler.Schedulers
import java.net.URI
import java.util.function.Supplier

/**
 * Which calls to OpenAI and Requesty use the Responses API (`/v1/responses`) instead of chat completions.
 *
 * [enabled] turns it off for every model. [excludedModelPattern] is a regular expression searched in the API model name
 * (a match anywhere counts): the models it matches stay on chat completions. Blank excludes none.
 */
@ConfigurationProperties(prefix = "agentos.openai.responses")
data class OpenAiResponsesProperties(
    @DefaultValue("true")
    val enabled: Boolean = true,
    @DefaultValue("")
    val excludedModelPattern: String = "",
) {
    /** Compiled once; an invalid pattern fails at startup. */
    private val excluded = excludedModelPattern.takeIf { it.isNotBlank() }?.let(::Regex)

    fun covers(modelName: String): Boolean = enabled && excluded?.containsMatchIn(modelName) != true
}

/**
 * Spring AI [ChatModel] over the OpenAI Responses API, which Spring AI 1.1 does not have.
 *
 * Callers see no difference with [org.springframework.ai.openai.OpenAiChatModel]: [OpenAiChatOptions] as options, tools
 * executed here unless the caller does it ([UsageTrackingChatModel]), the same observation, the same exceptions
 * (blocking calls are retried and fail with Spring AI's exceptions, streams with [WebClientResponseException]).
 *
 * The reasoning that came with tool calls is sent back with their results, see [ResponsesReasoning]. When the provider
 * refuses it (a routing policy that fell back to another model family), the request is sent again without it, and so
 * are the next ones of this instance, which serves one run.
 */
internal class OpenAiResponsesChatModel(
    baseUrl: String,
    apiKey: String,
    headers: Map<String, String>,
    private val defaultOptions: OpenAiChatOptions,
    private val autoCache: Boolean = false,
    private val providerCost: ProviderReportedCost? = null,
    private val observationRegistry: ObservationRegistry = ObservationRegistry.NOOP,
    private val retryTemplate: RetryTemplate = RetryUtils.DEFAULT_RETRY_TEMPLATE,
    private val toolCallingManager: ToolCallingManager = DefaultToolCallingManager.builder().build(),
) : ChatModel {
    private val uri = URI.create(baseUrl.trim().trimEnd('/') + RESPONSES_PATH)
    private val toolExecution = DefaultToolExecutionEligibilityPredicate()
    private val setHeaders: (HttpHeaders) -> Unit = {
        headers.forEach { (name, value) -> it.set(name, value) }
        // Last, so that a header configured on the provider cannot replace its key.
        if (apiKey.isNotBlank()) it.setBearerAuth(apiKey)
        it.contentType = MediaType.APPLICATION_JSON
    }
    private val restClient =
        RestClient
            .builder()
            .defaultHeaders(setHeaders)
            .defaultStatusHandler(RetryUtils.DEFAULT_RESPONSE_ERROR_HANDLER)
            .build()
    private val webClient =
        WebClient
            .builder()
            .defaultHeaders(setHeaders)
            // The first and last events of a stream can each hold the whole request or answer: 256 KB is not enough.
            .codecs { it.defaultCodecs().maxInMemorySize(MAX_EVENT_BYTES) }
            .build()

    @Volatile
    private var reasoningRefused = false

    override fun getDefaultOptions(): ChatOptions = defaultOptions.copy()

    override fun call(prompt: Prompt): ChatResponse = callRound(withDefaults(prompt))

    override fun stream(prompt: Prompt): Flux<ChatResponse> = streamRound(withDefaults(prompt))

    private fun callRound(prompt: Prompt): ChatResponse {
        val options = prompt.options as OpenAiChatOptions
        val context = observationContext(prompt)
        val response =
            observation(context).observe(Supplier { send(prompt, options).also { context.setResponse(it) } })!!
        if (!toolExecution.isToolExecutionRequired(options, response)) return response
        val result = toolCallingManager.executeToolCalls(prompt, response)
        return if (result.returnDirect()) {
            ChatResponse.builder().from(response).generations(ToolExecutionResult.buildGenerations(result)).build()
        } else {
            callRound(Prompt(result.conversationHistory(), options))
        }
    }

    private fun send(
        prompt: Prompt,
        options: OpenAiChatOptions,
    ): ChatResponse {
        val body = body(prompt, options, stream = false)
        return try {
            send(body, options)
        } catch (e: NonTransientAiException) {
            if (!refusesReasoning(body, e.message)) throw e
            send(body(prompt, options, stream = false), options)
        }
    }

    private fun send(
        body: ObjectNode,
        options: OpenAiChatOptions,
    ): ChatResponse =
        retryTemplate.execute<ChatResponse, RuntimeException> {
            val json =
                restClient
                    .post()
                    .uri(uri)
                    .body(mapper.writeValueAsBytes(body))
                    .retrieve()
                    .body(ByteArray::class.java) ?: throw TransientAiException("Empty answer from POST $uri")
            try {
                reader(options).read(mapper.readTree(json))
            } catch (e: ResponsesFailure) {
                // The message Spring AI gives to the same failure reported as an HTTP status.
                val message = "${e.status} - ${e.body}"
                throw if (e.status < 500) NonTransientAiException(message) else TransientAiException(message)
            }
        }

    /** One request, then the tools and the next request when they are executed here. */
    private fun streamRound(prompt: Prompt): Flux<ChatResponse> =
        Flux.deferContextual { reactorContext ->
            val options = prompt.options as OpenAiChatOptions
            val reader = reader(options)
            val context = observationContext(prompt)
            val observation =
                observation(context)
                    .parentObservation(reactorContext.getOrDefault<Observation>(ObservationThreadLocalAccessor.KEY, null))
                    .start()
            events(prompt, options)
                .mapNotNull<ChatResponse> { reader.accept(it) }
                .concatWith(
                    Mono.defer {
                        if (reader.finished) Mono.empty() else Mono.error(TransientAiException("The stream from POST $uri was cut"))
                    },
                ).onErrorMap(ResponsesFailure::class.java) { it.asHttpError() }
                .doOnNext { if (reader.finished) context.setResponse(it) }
                .doOnError { observation.error(it) }
                .doFinally { observation.stop() }
                .concatMap { chunk ->
                    if (toolExecution.isToolExecutionRequired(options, chunk)) {
                        executeTools(prompt, options, withWholeText(chunk, reader.text))
                    } else {
                        Flux.just(chunk)
                    }
                }
        }

    private fun executeTools(
        prompt: Prompt,
        options: OpenAiChatOptions,
        response: ChatResponse,
    ): Flux<ChatResponse> =
        Mono
            .fromCallable { toolCallingManager.executeToolCalls(prompt, response) }
            .subscribeOn(Schedulers.boundedElastic())
            .flatMapMany { result ->
                if (result.returnDirect()) {
                    Flux.just(ChatResponse.builder().from(response).generations(ToolExecutionResult.buildGenerations(result)).build())
                } else {
                    streamRound(Prompt(result.conversationHistory(), options))
                }
            }

    /** The events of one request. An HTTP error comes before any event, so sending the request again repeats nothing. */
    private fun events(
        prompt: Prompt,
        options: OpenAiChatOptions,
    ): Flux<JsonNode> {
        val body = body(prompt, options, stream = true)
        return events(body).onErrorResume(WebClientResponseException::class.java) { e ->
            if (e.statusCode.is4xxClientError && refusesReasoning(body, e.responseBodyAsString)) {
                events(body(prompt, options, stream = true))
            } else {
                Flux.error(e)
            }
        }
    }

    private fun events(body: ObjectNode): Flux<JsonNode> =
        webClient
            .post()
            .uri(uri)
            .accept(MediaType.TEXT_EVENT_STREAM)
            .bodyValue(mapper.writeValueAsBytes(body))
            .retrieve()
            .bodyToFlux(String::class.java)
            .takeUntil { it == DONE }
            .filter { it != DONE && it.isNotBlank() }
            .map { mapper.readTree(it) }

    private fun reader(options: OpenAiChatOptions) =
        ResponsesReader(options.model.orEmpty(), providerCost, keepReasoning = { !reasoningRefused })

    private fun body(
        prompt: Prompt,
        options: OpenAiChatOptions,
        stream: Boolean,
    ): ObjectNode =
        ResponsesRequestMapper.toBody(
            messages = prompt.instructions,
            options = options,
            tools = toolCallingManager.resolveToolDefinitions(options),
            stream = stream,
            autoCache = autoCache,
            withReasoning = !reasoningRefused,
        )

    private fun refusesReasoning(
        body: ObjectNode,
        error: String?,
    ): Boolean {
        val refused = ResponsesRequestMapper.hasReasoning(body) && REASONING_REFUSED.containsMatchIn(error.orEmpty())
        if (refused) {
            logger.warn { "POST $uri refused the recorded reasoning for ${body.path("model").asText()}; going on without it" }
            reasoningRefused = true
        }
        return refused
    }

    /** The text was streamed before [chunk]: the tools and the next request need the whole answer. */
    private fun withWholeText(
        chunk: ChatResponse,
        text: String,
    ): ChatResponse {
        val output = chunk.result.output
        val whole =
            AssistantMessage
                .builder()
                .content(text)
                .properties(output.metadata)
                .toolCalls(output.toolCalls)
                .build()
        return ChatResponse(listOf(Generation(whole, chunk.result.metadata)), chunk.metadata)
    }

    /** A failure inside a stream becomes the exception of the same HTTP error, so it is reported and masked like it. */
    private fun ResponsesFailure.asHttpError(): WebClientResponseException {
        val code = HttpStatusCode.valueOf(status)
        return WebClientResponseException.create(
            code,
            (code as? HttpStatus)?.reasonPhrase.orEmpty(),
            HttpHeaders().apply { contentType = MediaType.APPLICATION_JSON },
            body.toByteArray(),
            Charsets.UTF_8,
            PostRequest(uri),
        )
    }

    /** The prompt's options over [defaultOptions], as `OpenAiChatModel` merges them, tool fields included. */
    private fun withDefaults(prompt: Prompt): Prompt {
        val runtime =
            when (val options = prompt.options) {
                null -> null
                is ToolCallingChatOptions ->
                    ModelOptionsUtils.copyToTarget(options, ToolCallingChatOptions::class.java, OpenAiChatOptions::class.java)
                else -> ModelOptionsUtils.copyToTarget(options, ChatOptions::class.java, OpenAiChatOptions::class.java)
            }
        val merged: OpenAiChatOptions =
            runtime?.let { ModelOptionsUtils.merge(it, defaultOptions, OpenAiChatOptions::class.java) } ?: defaultOptions.copy()
        merged.internalToolExecutionEnabled = runtime?.internalToolExecutionEnabled ?: defaultOptions.internalToolExecutionEnabled
        merged.toolNames = ToolCallingChatOptions.mergeToolNames(runtime?.toolNames ?: emptySet(), defaultOptions.toolNames)
        merged.toolCallbacks =
            ToolCallingChatOptions.mergeToolCallbacks(runtime?.toolCallbacks ?: emptyList(), defaultOptions.toolCallbacks)
        merged.toolContext = ToolCallingChatOptions.mergeToolContext(runtime?.toolContext ?: emptyMap(), defaultOptions.toolContext)
        ToolCallingChatOptions.validateToolCallbacks(merged.toolCallbacks)
        return Prompt(prompt.instructions, merged)
    }

    private fun observationContext(prompt: Prompt): ChatModelObservationContext =
        ChatModelObservationContext.builder().prompt(prompt).provider(PROVIDER).build()

    private fun observation(context: ChatModelObservationContext): Observation =
        ChatModelObservationDocumentation.CHAT_MODEL_OPERATION
            .observation(null, OBSERVATION_CONVENTION, { context }, observationRegistry)

    private class PostRequest(
        private val uri: URI,
    ) : HttpRequest {
        override fun getMethod(): HttpMethod = HttpMethod.POST

        override fun getURI(): URI = uri

        override fun getAttributes(): MutableMap<String, Any> = mutableMapOf()

        override fun getHeaders(): HttpHeaders = HttpHeaders()
    }

    companion object : KLogging() {
        private const val RESPONSES_PATH = "/v1/responses"
        private const val PROVIDER = "openai"
        private const val DONE = "[DONE]"
        private const val MAX_EVENT_BYTES = 32 * 1024 * 1024
        private const val OPENAI_HOST = "api.openai.com"
        private val mapper = jacksonObjectMapper()
        private val OBSERVATION_CONVENTION = DefaultChatModelObservationConvention()

        /** OpenAI: "The encrypted content … could not be verified". Claude: "Invalid `signature` in `thinking` block". */
        private val REASONING_REFUSED = Regex("(?i)encrypted[_ ]content|signature.{0,20}thinking")

        /** Whether [baseUrl] is OpenAI itself (`api.openai.com` or a regional subdomain). */
        fun isOpenAi(baseUrl: String): Boolean {
            val host = runCatching { URI(baseUrl.trim()).host }.getOrNull()?.trimEnd('.')?.lowercase() ?: return false
            return host == OPENAI_HOST || host.endsWith(".$OPENAI_HOST")
        }
    }
}
