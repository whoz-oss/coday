package io.whozoss.agentos.chat

import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import mu.KLogging
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.bind.DefaultValue
import tools.jackson.databind.JsonNode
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
 * messages: the [step] rewrites the outgoing `/chat/completions` JSON body with [addCacheControl] instead, through
 * the OkHttp hook of [RequestyRequestRewriter] (blocking and streaming calls alike).
 * The markers last 5 minutes for [PromptCacheTtl.STANDARD] and one hour for [PromptCacheTtl.EXTENDED].
 *
 * [ChatModelFactory] only adds the [step] when the base URL [isRequesty] and the model matches
 * [RequestyPromptCacheProperties.modelPattern]. Otherwise the request stays the one Spring AI builds, or only
 * carries the other Requesty steps.
 *
 * The size cap, the path check and the "any failure leaves the body as it was" guarantee are those of
 * [RequestyRequestRewriter]: the call is never failed for caching.
 */
internal object RequestyPromptCache : KLogging() {
    private const val REQUESTY_DOMAIN = "requesty.ai"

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

    /** The [RequestyBodyStep] placing [ttl] cache markers with [addCacheControl]. */
    fun step(ttl: PromptCacheTtl): RequestyBodyStep = RequestyBodyStep { body -> addCacheControl(body = body, ttl = ttl) }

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
}

/**
 * Which models are Claude when they are reached through Requesty: they get the explicit prompt cache markers, and the
 * Messages API when their API is Auto.
 *
 * [modelPattern] is a regular expression searched in the API model name (a match anywhere counts). The default
 * matches every Claude model name (`anthropic/claude-*`, `policy/claude-*`...) and the policies named after
 * Anthropic. Requesty policy names do not always tell the backing model: extend the pattern for policies backed by
 * Claude, e.g. `(?i)claude|^policy/sonnet-with-fallback$`. The markers must only reach Anthropic models.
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
        const val DEFAULT_MODEL_PATTERN = "(?i)claude|anthropic"
    }
}
