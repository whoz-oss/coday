package io.whozoss.agentos.chat

import mu.KLogging
import okhttp3.Interceptor
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectMapper
import tools.jackson.databind.cfg.JsonNodeFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * One edit of an outgoing chat completions body, applied in place by [RequestyRequestRewriter].
 *
 * A step returns true when it changed [body], false, with the body untouched, otherwise. Several steps share one
 * parse and one serialization of the request: the order of the list given to the rewriter is the order they run in,
 * and each sees the edits of the previous ones.
 */
internal fun interface RequestyBodyStep {
    /** Edits [body] in place; true when it was changed. */
    fun apply(body: ObjectNode): Boolean
}

/**
 * Rewrites the outgoing `/chat/completions`, `/responses` and `/messages` requests of the SDK transports when they reach Requesty,
 * by chaining [RequestyBodyStep]s on a single parse of the JSON body ([RequestyPromptCache.step] for the explicit
 * cache markers, [RequestyMetadata] for the case id, the tool tags and `extra.TOOL`).
 *
 * The transport is the OkHttp one of the OpenAI SDK behind Spring AI 2, so [okHttpInterceptor] covers blocking and
 * streaming calls alike. [ChatModelFactory] installs it when the base URL is the Requesty router, with the steps
 * that apply to the model; otherwise nothing is installed and the request stays the one Spring AI builds.
 *
 * Every failure, of the parse or of a step, leaves the body as it was: a call is never failed for these edits.
 * Bodies larger than [MAX_REWRITE_BYTES] are sent as they are.
 */
internal object RequestyRequestRewriter : KLogging() {
    /** Above this size a request body is sent unchanged: neither copied, parsed nor rewritten. */
    const val MAX_REWRITE_BYTES = 8L * 1024 * 1024

    /** Chat completions, the Responses API and Anthropic's Messages API. */
    private val PATHS = listOf("/chat/completions", "/responses", "/messages")

    /** Exact numbers, so a re-serialized body keeps the values Spring AI wrote (e.g. temperature). */
    private val mapper: ObjectMapper =
        JsonMapper
            .builder()
            .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .build()

    /**
     * OkHttp hook: one interceptor for blocking and streaming calls. Rewrites the body of `/chat/completions`
     * requests with [steps]; a body that is not changed is sent as the very request the SDK built (same body, same
     * framing), unless the SDK body can only be written once.
     */
    fun okHttpInterceptor(steps: List<RequestyBodyStep>): Interceptor =
        object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                val request = chain.request()
                val body = request.body
                val path = request.url.encodedPath
                if (body == null || !isChatCompletions(path)) return chain.proceed(request)
                if (body.contentLength() > MAX_REWRITE_BYTES) {
                    logger.debug {
                        "Requesty: body of $path is ${body.contentLength()} bytes, above $MAX_REWRITE_BYTES, sent unchanged"
                    }
                    return chain.proceed(request)
                }
                val bytes = Buffer().also { body.writeTo(it) }.readByteArray()
                val rewritten =
                    rewriteChatCompletionsBody(
                        path = path,
                        body = bytes,
                        steps = steps,
                    )
                if (rewritten === bytes && !body.isOneShot()) return chain.proceed(request)
                // A new body of known size: OkHttp sends it with its exact Content-Length.
                return chain.proceed(
                    request.newBuilder().method(request.method, rewritten.toRequestBody(body.contentType())).build(),
                )
            }
        }

    /**
     * [body] edited by [steps] when [path] is a chat completions endpoint, the body is at most [MAX_REWRITE_BYTES]
     * and at least one step changed it; the very same array otherwise.
     */
    fun rewriteChatCompletionsBody(
        path: String?,
        body: ByteArray,
        steps: List<RequestyBodyStep>,
    ): ByteArray =
        when {
            !isChatCompletions(path) -> {
                body
            }

            body.size > MAX_REWRITE_BYTES -> {
                logger.debug { "Requesty: body of $path is ${body.size} bytes, above $MAX_REWRITE_BYTES, sent unchanged" }
                body
            }

            else -> {
                rewriteParsed(path = path, body = body, steps = steps)
            }
        }

    private fun rewriteParsed(
        path: String?,
        body: ByteArray,
        steps: List<RequestyBodyStep>,
    ): ByteArray =
        try {
            val tree = mapper.readTree(body) as? ObjectNode
            when {
                tree == null -> {
                    logger.debug { "Requesty: body of $path is not a JSON object, sent unchanged" }
                    body
                }

                // Every step runs: no short-circuit, each one decides on its own whether it applies.
                steps.map { step -> step.apply(tree) }.any { changed -> changed } -> {
                    mapper.writeValueAsBytes(tree)
                }

                else -> {
                    body
                }
            }
        } catch (e: Exception) {
            logger.debug(e) { "Requesty: could not rewrite the body of $path, sent unchanged" }
            body
        }

    private fun isChatCompletions(path: String?): Boolean = PATHS.any { path?.endsWith(it) == true }
}
