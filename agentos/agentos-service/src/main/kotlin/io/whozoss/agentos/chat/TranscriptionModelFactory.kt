package io.whozoss.agentos.chat

import com.openai.models.audio.AudioResponseFormat
import org.springframework.ai.audio.transcription.TranscriptionModel
import org.springframework.ai.openai.OpenAiAudioTranscriptionModel
import org.springframework.ai.openai.OpenAiAudioTranscriptionOptions
import org.springframework.stereotype.Component

/**
 * Builds Spring AI audio transcription models (OpenAI Whisper API, also served by vLLM).
 *
 * Sibling of [ChatModelFactory]: the caller (see [io.whozoss.agentos.transcription.TranscriptionService])
 * resolves the model/provider and passes the connectivity details, this factory only wires Spring AI.
 *
 * The base URL is normalised like the chat models' ([ChatModelFactory.toOpenAiSdkBaseUrl]): the OpenAI SDK behind
 * Spring AI 2 expects it to end with `/v1`, which provider configurations written for Spring AI 1 do not.
 */
@Component
class TranscriptionModelFactory {
    /**
     * @param language ISO-639-1 code of the spoken language, or null to let the model detect it.
     * @param headers extra HTTP headers sent with every request (e.g. a vLLM gateway key).
     */
    fun createTranscriptionModel(
        baseUrl: String?,
        apiKey: String?,
        modelName: String,
        language: String? = null,
        headers: Map<String, String> = emptyMap(),
    ): TranscriptionModel {
        val optionsBuilder =
            OpenAiAudioTranscriptionOptions
                .builder()
                .baseUrl(sdkBaseUrl(baseUrl))
                .apiKey(apiKey ?: "")
                .model(modelName)
                .responseFormat(AudioResponseFormat.JSON)
        if (language != null) optionsBuilder.language(language)
        if (headers.isNotEmpty()) optionsBuilder.customHeaders(headers)

        return OpenAiAudioTranscriptionModel
            .builder()
            .options(optionsBuilder.build())
            .build()
    }

    companion object {
        private const val OPENAI_DEFAULT_BASE_URL = "https://api.openai.com"

        /** The base URL the OpenAI SDK receives: the configured one (or OpenAI's), ending with `/v1`. */
        internal fun sdkBaseUrl(baseUrl: String?): String =
            ChatModelFactory.toOpenAiSdkBaseUrl(baseUrl?.takeIf { it.isNotBlank() } ?: OPENAI_DEFAULT_BASE_URL)
    }
}
