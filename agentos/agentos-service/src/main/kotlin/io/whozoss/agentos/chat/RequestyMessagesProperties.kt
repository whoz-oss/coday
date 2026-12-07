package io.whozoss.agentos.chat

import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.bind.DefaultValue

/**
 * Whether Claude models via Requesty (see [RequestyPromptCacheProperties]) are called through Anthropic's Messages API
 * (`/v1/messages`). Off, they go back to chat completions, with their cache markers.
 */
@ConfigurationProperties(prefix = "agentos.requesty.messages")
data class RequestyMessagesProperties(
    @DefaultValue("true")
    val enabled: Boolean = true,
)
