package io.whozoss.agentos.sdk.aiProvider

/**
 * The API an [AiApiType.OpenAI] provider is called through for a model. Null on [AiModel.api] is "Auto": the service
 * picks one from the provider's host and the model name.
 */
enum class ModelApi {
    CHAT_COMPLETIONS,
    RESPONSES,
}
