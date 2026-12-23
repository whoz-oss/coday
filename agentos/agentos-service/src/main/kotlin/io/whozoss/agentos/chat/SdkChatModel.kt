package io.whozoss.agentos.chat

import io.whozoss.agentos.sdk.aiProvider.ModelApi
import io.whozoss.agentos.util.ProviderCallException
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.Response
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import reactor.core.publisher.Flux
import java.io.IOException

/**
 * A model called through the OpenAI or the Anthropic SDK, with what Spring AI leaves out: cancelling a stream cuts its
 * HTTP call, and a failure tells which URL was called ([ProviderCallException]).
 */
internal class SdkChatModel(
    private val delegate: ChatModel,
    private val http: InFlightCall,
    /** The API chosen for the model; null for a provider type that has only one. */
    private val api: ModelApi? = null,
) : ChatModel {
    override fun getOptions(): ChatOptions = delegate.options

    override fun call(prompt: Prompt): ChatResponse {
        http.start()
        return try {
            delegate.call(prompt)
        } catch (e: RuntimeException) {
            throw ProviderCallException(http.url, api, e)
        }
    }

    override fun stream(prompt: Prompt): Flux<ChatResponse> =
        Flux.defer {
            http.start()
            delegate
                .stream(prompt)
                .doOnCancel(http::cancel)
                // The cut call fails, on another thread: a stopped run must not end as a failed one.
                .onErrorResume { if (http.cancelled) Flux.never() else Flux.error(ProviderCallException(http.url, api, it)) }
        }
}

/**
 * The HTTP call in flight of one chat model, which serves one run: its calls are sequential. Closing an SDK stream waits
 * for its next byte and can leave the connection open, so [cancel] cuts the call itself. The SDK takes that for a network
 * failure and sends the request again: those attempts are refused until the next [start].
 */
internal class InFlightCall : Interceptor {
    @Volatile
    private var call: Call? = null

    @Volatile
    var cancelled = false
        private set

    val url: String? get() = call?.request()?.url?.toString()

    fun start() {
        cancelled = false
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        call = chain.call()
        if (cancelled) throw IOException("Canceled")
        return chain.proceed(chain.request())
    }

    fun cancel() {
        cancelled = true
        call?.cancel()
    }
}
