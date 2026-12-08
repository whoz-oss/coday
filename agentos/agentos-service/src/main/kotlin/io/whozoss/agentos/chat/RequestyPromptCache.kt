package io.whozoss.agentos.chat

import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import mu.KLogging
import okhttp3.Interceptor
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import org.reactivestreams.Publisher
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.bind.DefaultValue
import org.springframework.core.io.buffer.DataBuffer
import org.springframework.core.io.buffer.DataBufferUtils
import org.springframework.http.client.ClientHttpRequestInterceptor
import org.springframework.http.client.reactive.ClientHttpRequest
import org.springframework.http.client.reactive.ClientHttpRequestDecorator
import org.springframework.web.reactive.function.BodyInserter
import org.springframework.web.reactive.function.client.ClientRequest
import org.springframework.web.reactive.function.client.ExchangeFilterFunction
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.JsonNodeFactory
import tools.jackson.databind.node.ObjectNode
import java.net.URI

/**
 * Explicit prompt caching for Claude models via Requesty (OpenAI-compatible API).
 *
 * Requesty's automatic caching never caches the first request of a run (a system message and one user message):
 * that request is billed in full and writes nothing, even when the same system prompt and tools were cached a
 * minute earlier, and only the second request writes the prefix. Explicit `cache_control` markers make the
 * first request write it and the next run's first request read it. Spring AI cannot express them on OpenAI
 * messages: [interceptor] (blocking calls, RestClient) and [filter] (streaming calls, WebClient) rewrite the
 * outgoing `/chat/completions` JSON body with [addCacheControl] instead. The markers last 5 minutes for
 * [PromptCacheTtl.STANDARD] and one hour for [PromptCacheTtl.EXTENDED].
 *
 * [ChatModelFactory] only installs the hooks when the base URL [isRequesty] and the model matches
 * [RequestyPromptCacheProperties.modelPattern]. Otherwise nothing is installed and the request stays the one
 * Spring AI builds.
 *
 * Every rewrite failure leaves the body as it was: the call is never failed for caching. Bodies larger than
 * [MAX_REWRITE_BYTES] are sent as they are.
 */
internal object RequestyPromptCache : KLogging() {
    /** Above this size a request body is sent unchanged: neither copied, parsed nor rewritten. */
    const val MAX_REWRITE_BYTES = 8L * 1024 * 1024

    private const val REQUESTY_DOMAIN = "requesty.ai"
    private const val CHAT_COMPLETIONS_PATH = "/chat/completions"

    /** Exact numbers, so a re-serialized body keeps the values Spring AI wrote (e.g. temperature). */
    private val mapper: ObjectMapper =
        JsonMapper
            .builder()
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build()

    private val nodes = JsonNodeFactory.instance

    /** Whether [baseUrl] points at the Requesty router (`requesty.ai` or one of its subdomains). */
    fun isRequesty(baseUrl: String?): Boolean {
        val host =
            baseUrl
                ?.takeIf { it.isNotBlank() }
                ?.let { runCatching { URI(it.trim()).host }.getOrNull() }
                ?.trimEnd('.')
                ?.lowercase()
                ?: return false
        return host == REQUESTY_DOMAIN || host.endsWith(".$REQUESTY_DOMAIN")
    }

    /**
     * OkHttp hook, the transport of the OpenAI SDK behind Spring AI 2: one interceptor for blocking and streaming
     * calls. Rewrites the body of `/chat/completions` requests; a body that is not changed is sent as the very
     * request the SDK built (same body, same framing), unless the SDK body can only be written once.
     */
    fun okHttpInterceptor(ttl: PromptCacheTtl): Interceptor =
        object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                val request = chain.request()
                val body = request.body
                val path = request.url.encodedPath
                if (body == null || !isChatCompletions(path)) return chain.proceed(request)
                if (body.contentLength() > MAX_REWRITE_BYTES) {
                    logger.debug {
                        "Requesty 1h cache: body of $path is ${body.contentLength()} bytes, above $MAX_REWRITE_BYTES, sent unchanged"
                    }
                    return chain.proceed(request)
                }
                val bytes = Buffer().also { body.writeTo(it) }.readByteArray()
                val rewritten =
                    rewriteChatCompletionsBody(
                        path = path,
                        body = bytes,
                        ttl = ttl,
                    )
                if (rewritten === bytes && !body.isOneShot()) return chain.proceed(request)
                // A new body of known size: OkHttp sends it with its exact Content-Length.
                return chain.proceed(
                    request.newBuilder().method(request.method, rewritten.toRequestBody(body.contentType())).build(),
                )
            }
        }

    /** RestClient hook (blocking calls): rewrites the body of `/chat/completions` requests with [ttl] markers. */
    fun interceptor(ttl: PromptCacheTtl): ClientHttpRequestInterceptor =
        ClientHttpRequestInterceptor { request, body, execution ->
            val rewritten = rewriteChatCompletionsBody(request.uri.path, body, ttl)
            if (rewritten !== body && request.headers.contentLength >= 0) {
                request.headers.contentLength = rewritten.size.toLong()
            }
            execution.execute(request, rewritten)
        }

    /**
     * WebClient hook (streaming calls): the request body is a `BodyInserter`, not bytes. The filter wraps it in
     * an inserter that renders the original one into [RewritingClientHttpRequest], which collects the encoded
     * buffers, rewrites them and only then writes them, with a matching `Content-Length`, to the real request.
     */
    fun filter(ttl: PromptCacheTtl): ExchangeFilterFunction =
        ExchangeFilterFunction { request, next ->
            val path = request.url().path
            if (!isChatCompletions(path)) {
                next.exchange(request)
            } else {
                val original = request.body()
                val rewritingInserter =
                    BodyInserter<Any, ClientHttpRequest> { outputMessage, context ->
                        original.insert(RewritingClientHttpRequest(outputMessage, path, ttl), context)
                    }
                next.exchange(ClientRequest.from(request).body(rewritingInserter).build())
            }
        }

    /**
     * [body] with [ttl] cache markers when [path] is a chat completions endpoint, the body is at most
     * [MAX_REWRITE_BYTES] and [addCacheControl] placed a marker; the very same array otherwise.
     */
    fun rewriteChatCompletionsBody(
        path: String?,
        body: ByteArray,
        ttl: PromptCacheTtl,
    ): ByteArray {
        if (!isChatCompletions(path)) return body
        if (body.size > MAX_REWRITE_BYTES) {
            logger.debug { "Requesty cache: body of $path is ${body.size} bytes, above $MAX_REWRITE_BYTES, sent unchanged" }
            return body
        }
        return try {
            val tree = mapper.readTree(body) as? ObjectNode
            when {
                tree == null -> {
                    logger.debug { "Requesty cache: body of $path is not a JSON object, sent unchanged" }
                    body
                }

                addCacheControl(tree, ttl) -> {
                    mapper.writeValueAsBytes(tree)
                }

                else -> {
                    body
                }
            }
        } catch (e: Exception) {
            logger.debug(e) { "Requesty cache: could not rewrite the body of $path, sent unchanged" }
            body
        }
    }

    /**
     * Asks Requesty for explicit caching by editing the OpenAI chat completions [body] in place:
     * - the last system message and the last message with text get a `cache_control` of [ttl] on their last
     *   text part (5 minutes for [PromptCacheTtl.STANDARD], one hour for [PromptCacheTtl.EXTENDED]), a string
     *   content being turned into a single text part first;
     * - when at least one marker was placed, `requesty.auto_cache` is set to false (other `requesty` fields are
     *   kept), so the router's automatic breakpoint cannot clash with ours (Anthropic rejects a different TTL on
     *   the same block, and a longer TTL after a shorter one).
     *
     * Messages without text (an assistant message only carrying `tool_calls`) are never touched. At most two
     * markers are placed, so Anthropic's limit of four breakpoints cannot be reached.
     *
     * A body whose messages already carry a `cache_control` (set by a caller, or by a previous pass) is left
     * as it is: mixing our markers with ones of unknown TTL could break the TTL ordering or the breakpoint
     * limit. This also makes a second pass a no-op. Only `messages` is scanned, so a tool parameter named
     * `cache_control` does not count.
     *
     * Returns true when the body was changed; false, with the body untouched, otherwise.
     */
    fun addCacheControl(
        body: ObjectNode,
        ttl: PromptCacheTtl,
    ): Boolean {
        val messages = body.get("messages")
        val requesty = body.get("requesty")
        if (messages !is ArrayNode || (requesty != null && !requesty.isNull && !requesty.isObject)) {
            logger.debug { "Requesty cache: unexpected chat completions body, sent unchanged" }
            return false
        }
        if (messages.cacheControls().any()) {
            logger.debug { "Requesty cache: messages already carry cache_control markers, sent unchanged" }
            return false
        }

        val objects = messages.filterIsInstance<ObjectNode>()
        val lastSystem = objects.lastOrNull { it.get("role")?.asText() == "system" && it.hasText() }
        val lastWithText = objects.lastOrNull { it.hasText() }
        // By identity: two distinct messages may have equal JSON.
        val placed =
            listOfNotNull(lastSystem, lastWithText.takeIf { it !== lastSystem }).count { it.markLastTextPart(ttl) }
        if (placed == 0) {
            logger.debug { "Requesty cache: no message with text, sent unchanged" }
            return false
        }
        (body.get("requesty") as? ObjectNode ?: body.putObject("requesty")).put("auto_cache", false)
        return true
    }

    private fun isChatCompletions(path: String?): Boolean = path?.endsWith(CHAT_COMPLETIONS_PATH) == true

    /** Anthropic's default lifetime is 5 minutes, so [PromptCacheTtl.STANDARD] sends no `ttl`. */
    private fun cacheControl(ttl: PromptCacheTtl): ObjectNode =
        nodes.objectNode().put("type", "ephemeral").also {
            if (ttl == PromptCacheTtl.EXTENDED) it.put("ttl", "1h")
        }

    /** Every `cache_control` value anywhere in this node. */
    private fun JsonNode.cacheControls(): Sequence<JsonNode> =
        sequence {
            if (this@cacheControls is ObjectNode) get("cache_control")?.let { yield(it) }
            values().forEach { yieldAll(it.cacheControls()) }
        }

    private fun JsonNode.isTextPart(): Boolean {
        val text = get("text")
        return this is ObjectNode && get("type")?.asText() == "text" && text != null && text.isTextual &&
            text
                .asText()
                .isNotEmpty()
    }

    private fun ObjectNode.hasText(): Boolean {
        val content = get("content") ?: return false
        return when {
            content.isTextual -> content.asText().isNotEmpty()
            content is ArrayNode -> content.any { it.isTextPart() }
            else -> false
        }
    }

    /** Puts the [ttl] marker on the last text part of this message; false when it has none. */
    private fun ObjectNode.markLastTextPart(ttl: PromptCacheTtl): Boolean {
        val content = get("content")
        val part =
            when {
                content != null && content.isTextual && content.asText().isNotEmpty() -> {
                    nodes.objectNode().put("type", "text").put("text", content.asText()).also {
                        set("content", nodes.arrayNode().add(it))
                    }
                }

                content is ArrayNode -> {
                    content.lastOrNull { it.isTextPart() } as? ObjectNode
                }

                else -> {
                    null
                }
            } ?: return false
        part.set("cache_control", cacheControl(ttl))
        return true
    }

    /**
     * Collects what the original body inserter writes, rewrites it with [rewriteChatCompletionsBody], fixes
     * `Content-Length` (the JDK connector sizes the body from it) and writes the result to [delegate].
     *
     * The whole body is collected before deciding, as references to the encoder's buffers (nothing is copied at
     * this stage): Spring AI hands over one buffer that Jackson already encoded in full, so collecting adds no
     * memory. [MAX_REWRITE_BYTES] therefore bounds the parsing and re-serialisation, not the collection: above
     * it, the original buffers are written unchanged, with the original `Content-Length`.
     *
     * Deciding only once the body is complete is also what the JDK connector needs: its `writeWith` completes
     * before it subscribes to the body, so the body handed to it must be a complete, replayable sequence of
     * buffers, never a live view of the source. Buffers still held when the write is cancelled or fails are
     * released.
     */
    private class RewritingClientHttpRequest(
        delegate: ClientHttpRequest,
        private val path: String,
        private val ttl: PromptCacheTtl,
    ) : ClientHttpRequestDecorator(delegate) {
        override fun writeWith(body: Publisher<out DataBuffer>): Mono<Void> =
            Flux
                .from<DataBuffer>(body)
                .collectList()
                .flatMap { buffers ->
                    val size = buffers.sumOf { it.readableByteCount().toLong() }
                    if (size > MAX_REWRITE_BYTES) {
                        logger.debug { "Requesty cache: body of $path is $size bytes, above $MAX_REWRITE_BYTES, sent unchanged" }
                        delegate.writeWith(Flux.fromIterable(buffers))
                    } else {
                        writeRewritten(buffers)
                    }
                }.doOnDiscard(DataBuffer::class.java) { DataBufferUtils.release(it) }

        /** Flushing boundaries do not matter for a JSON request body: it goes through the same rewrite. */
        override fun writeAndFlushWith(body: Publisher<out Publisher<out DataBuffer>>): Mono<Void> =
            writeWith(Flux.from(body).concatMap { Flux.from<DataBuffer>(it) })

        private fun writeRewritten(buffers: List<DataBuffer>): Mono<Void> {
            val bytes = buffers.drainTo(buffers.sumOf { it.readableByteCount() })
            val rewritten = rewriteChatCompletionsBody(path, bytes, ttl)
            if (rewritten !== bytes) delegate.headers.contentLength = rewritten.size.toLong()
            return delegate.writeWith(Mono.just(delegate.bufferFactory().wrap(rewritten)))
        }

        /** Copies the buffers into one array and releases them. */
        private fun List<DataBuffer>.drainTo(size: Int): ByteArray {
            val bytes = ByteArray(size)
            var offset = 0
            try {
                forEach { buffer ->
                    val count = buffer.readableByteCount()
                    buffer.read(bytes, offset, count)
                    offset += count
                }
            } finally {
                forEach { DataBufferUtils.release(it) }
            }
            return bytes
        }
    }
}

/**
 * Which models get the explicit prompt cache markers when they are reached through Requesty.
 *
 * [modelPattern] is a regular expression searched in the API model name (a match anywhere counts). The default
 * matches every Claude model name (`anthropic/claude-*`, `policy/claude-*`...). Requesty policy names do not always
 * tell the backing model: extend the pattern for policies backed by Claude, e.g.
 * `(?i)claude|^policy/sonnet-with-fallback$`. The markers must only reach Anthropic models.
 */
@ConfigurationProperties(prefix = "agentos.requesty.prompt-cache")
data class RequestyPromptCacheProperties(
    @DefaultValue(DEFAULT_MODEL_PATTERN)
    val modelPattern: String = DEFAULT_MODEL_PATTERN,
) {
    /** Compiled once; an invalid pattern fails at startup. */
    private val modelRegex = Regex(modelPattern)

    /** Whether [modelName] gets the cache markers. */
    fun matchesModel(modelName: String?): Boolean = modelName != null && modelRegex.containsMatchIn(modelName)

    companion object {
        const val DEFAULT_MODEL_PATTERN = "(?i)claude"
    }
}
