package io.whozoss.agentos.chat

import mu.KLogging
import okhttp3.Interceptor
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer
import tools.jackson.databind.JsonNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicReference

/**
 * What a provider reported for the request in flight beyond the standard usage: its cost, e.g. Requesty's
 * `usage.cost`, and the prompt tokens it wrote to its cache, e.g. Requesty's
 * `usage.prompt_tokens_details.caching_tokens`.
 *
 * Spring AI parses OpenAI-compatible responses into a fixed `Usage` record and silently drops
 * unknown fields, so both must be read from the raw HTTP response by [ProviderCostCapture] before
 * parsing. [UsageTrackingChatModel] clears them before each request and takes them when accounting
 * that request; one instance is bound to one agent run, whose requests are sequential.
 */
class ProviderReportedCost {
    private val pending = AtomicReference<Double?>(null)
    private val pendingCacheWrites = AtomicReference<Long?>(null)

    fun report(cost: Double) = pending.set(cost)

    fun reportCacheWrites(tokens: Long) = pendingCacheWrites.set(tokens)

    fun take(): Double? = pending.getAndSet(null)

    fun takeCacheWrites(): Long? = pendingCacheWrites.getAndSet(null)

    fun clear() {
        pending.set(null)
        pendingCacheWrites.set(null)
    }
}

/** HTTP hooks reading `usage.cost` and cache writes from OpenAI-compatible responses, without altering them. */
object ProviderCostCapture : KLogging() {
    private val mapper = jacksonObjectMapper()
    private const val COST_FIELD = "\"cost\""
    private const val CACHE_WRITES_FIELD = "\"caching_tokens\""
    private const val SSE_DATA_PREFIX = "data:"

    /**
     * Above this size a JSON response is passed on unread: its cost falls back to the pricing estimate. A chat
     * completion is far below it; the cap keeps a huge or unbounded body out of memory, chunked or not.
     */
    const val MAX_JSON_BODY_BYTES = 8L * 1024 * 1024

    /**
     * OkHttp hook, the transport of the OpenAI SDK behind Spring AI 2, for blocking and streaming calls alike:
     * a JSON body up to [MAX_JSON_BODY_BYTES] is buffered, read and replayed; an SSE body is scanned as the SDK
     * reads it, never buffered.
     */
    fun okHttpInterceptor(sink: ProviderReportedCost): Interceptor =
        object : Interceptor {
            override fun intercept(chain: Interceptor.Chain): Response {
                val response = chain.proceed(chain.request())
                val body = response.body
                if (!response.isSuccessful || body == null) return response
                val type = body.contentType()
                return when {
                    type?.type == "text" && type.subtype == "event-stream" -> {
                        val scanned = CostScanningSource(body.source(), SseCostScanner(sink)).buffer()
                        response.newBuilder().body(scanned.asResponseBody(type, body.contentLength())).build()
                    }

                    type?.type == "application" && type.subtype == "json" -> {
                        // request() buffers without consuming: past the cap, the SDK still reads the whole body.
                        val source = body.source()
                        if (source.request(MAX_JSON_BODY_BYTES + 1)) {
                            logger.debug { "Provider response above $MAX_JSON_BODY_BYTES bytes; reported cost ignored" }
                            response
                        } else {
                            val bytes = source.buffer.readByteArray()
                            report(bytes, sink)
                            response.newBuilder().body(bytes.toResponseBody(type)).build()
                        }
                    }

                    else -> {
                        response
                    }
                }
            }
        }

    /** Hands every byte the SDK reads to the scanner, without changing what it reads. */
    private class CostScanningSource(
        delegate: Source,
        private val scanner: SseCostScanner,
    ) : ForwardingSource(delegate) {
        override fun read(
            sink: Buffer,
            byteCount: Long,
        ): Long {
            val read = super.read(sink, byteCount)
            if (read > 0) {
                val chunk = Buffer()
                sink.copyTo(chunk, sink.size - read, read)
                scanner.accept(chunk.readByteArray())
            }
            return read
        }
    }

    internal fun extractCost(json: ByteArray): Double? = usageOf(json)?.let(::costOf)

    /** Prompt tokens written to the cache, as Requesty reports them; null when the response does not say. */
    internal fun extractCacheWrites(json: ByteArray): Long? = usageOf(json)?.let(::cacheWritesOf)

    /** Reports what [json] holds to [sink], parsing it once. */
    private fun report(
        json: ByteArray,
        sink: ProviderReportedCost,
    ) {
        val usage = usageOf(json) ?: return
        costOf(usage)?.let(sink::report)
        cacheWritesOf(usage)?.let(sink::reportCacheWrites)
    }

    private fun usageOf(json: ByteArray): JsonNode? =
        runCatching {
            val root = mapper.readTree(json)
            // The last event of a Responses stream holds the whole response.
            root.path("usage").takeIf { it.isObject } ?: root.path("response").path("usage")
        }.getOrElse {
            logger.debug { "Provider response is not readable JSON; reported cost ignored" }
            null
        }

    private fun costOf(usage: JsonNode): Double? =
        usage
            .path("cost")
            .takeIf { it.isNumber }
            ?.doubleValue()
            ?.takeIf { it.isFinite() && it >= 0 }

    private fun cacheWritesOf(usage: JsonNode): Long? =
        usage
            .path("prompt_tokens_details")
            .path("caching_tokens")
            .takeIf { it.isIntegralNumber }
            ?.longValue()
            ?.takeIf { it >= 0 }

    /** Splits the byte stream on newlines so multi-byte characters and JSON never break mid-line. */
    internal class SseCostScanner(
        private val sink: ProviderReportedCost,
    ) {
        private val pending = ByteArrayOutputStream()

        @Synchronized
        fun accept(bytes: ByteArray) {
            var start = 0
            bytes.forEachIndexed { index, byte ->
                if (byte == '\n'.code.toByte()) {
                    pending.write(bytes, start, index - start)
                    line(pending.toByteArray())
                    pending.reset()
                    start = index + 1
                }
            }
            pending.write(bytes, start, bytes.size - start)
        }

        private fun line(bytes: ByteArray) {
            val text = bytes.toString(Charsets.UTF_8).trim()
            if (!text.startsWith(SSE_DATA_PREFIX)) return
            if (!text.contains(COST_FIELD) && !text.contains(CACHE_WRITES_FIELD)) return
            report(text.removePrefix(SSE_DATA_PREFIX).trim().toByteArray(), sink)
        }
    }
}
