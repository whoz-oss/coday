package io.whozoss.agentos.chat

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.bind.DefaultValue
import java.time.Duration

/**
 * Settings of the calls AgentOS makes to the AI providers.
 *
 * [requestTimeout] bounds one whole call to OpenAI, vLLM and Anthropic: connecting, sending the request and reading
 * the complete response. For a streamed response it is the duration of the whole stream, not a delay between two
 * chunks. Spring AI 2 gives these clients 60 seconds when nothing is set, which cuts any response that takes longer
 * (a long reasoning step after many tool rounds, for instance) with an `OpenAIIoException: Stream failed`. Spring AI 1
 * had no limit at all. The default here is 10 minutes. `0` removes the limit; a negative value fails at startup.
 *
 * Gemini and Ollama are not covered: their clients are built differently and do not read this value.
 *
 * Bound from the `agentos.ai-provider` prefix.
 *
 * Override with the environment variable (Spring Boot relaxed binding, a [Duration] such as `30s`, `10m`, `1h`):
 * - `AGENTOS_AI_PROVIDER_REQUEST_TIMEOUT` (default: 10m)
 *
 * Example (`application.yml`):
 * ```yaml
 * agentos:
 *   ai-provider:
 *     request-timeout: 20m
 * ```
 */
@ConfigurationProperties(prefix = "agentos.ai-provider")
data class AiProviderProperties(
    @DefaultValue(DEFAULT_REQUEST_TIMEOUT)
    val requestTimeout: Duration = Duration.parse(ISO_DEFAULT_REQUEST_TIMEOUT),
) {
    init {
        require(!requestTimeout.isNegative) { "agentos.ai-provider.request-timeout must not be negative" }
    }

    companion object {
        const val DEFAULT_REQUEST_TIMEOUT = "10m"
        private const val ISO_DEFAULT_REQUEST_TIMEOUT = "PT10M"
    }
}
