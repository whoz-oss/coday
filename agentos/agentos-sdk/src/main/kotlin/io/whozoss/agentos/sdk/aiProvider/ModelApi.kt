package io.whozoss.agentos.sdk.aiProvider

import io.swagger.v3.oas.annotations.media.Schema

/**
 * The API an [AiApiType.OpenAI] provider is called through for a model. Null on [AiModel.api] is "Auto": the service
 * picks one from the provider's host and the model name.
 *
 * Published as one shared OpenAPI schema, like [ReasoningEffort].
 */
@Schema(enumAsRef = true)
enum class ModelApi {
    CHAT_COMPLETIONS,
    RESPONSES,
    MESSAGES,
}
