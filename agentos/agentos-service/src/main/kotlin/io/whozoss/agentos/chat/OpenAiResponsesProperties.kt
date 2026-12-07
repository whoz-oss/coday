package io.whozoss.agentos.chat

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.bind.DefaultValue
import java.net.URI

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

    companion object {
        private const val OPENAI_HOST = "api.openai.com"

        /** Whether [baseUrl] is OpenAI itself (`api.openai.com` or a regional subdomain). */
        fun isOpenAi(baseUrl: String): Boolean {
            val host = runCatching { URI(baseUrl.trim()).host }.getOrNull()?.trimEnd('.')?.lowercase() ?: return false
            return host == OPENAI_HOST || host.endsWith(".$OPENAI_HOST")
        }
    }
}
