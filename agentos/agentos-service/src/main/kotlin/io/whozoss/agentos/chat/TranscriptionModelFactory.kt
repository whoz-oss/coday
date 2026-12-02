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
 * TODO: remove this specific implementation once the project is on Spring AI 2, which makes it unnecessary
 *  (review of PR #1578).
 */

@Component
class TranscriptionModelFactory {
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
                .baseUrl(baseUrl ?: OPENAI_DEFAULT_BASE_URL)
                .apiKey(apiKey ?: "")
                .model(modelName)
                .responseFormat(AudioResponseFormat.JSON)
        if (language != null) optionsBuilder.language(language)
        if (headers.isNotEmpty()) optionsBuilder.customHeaders(headers)
// headers: use the builder's headers setter if there is one (customHeaders / headers)

        return OpenAiAudioTranscriptionModel
            .builder()
            .options(optionsBuilder.build())
            .build()
    }

    companion object {
        private const val OPENAI_DEFAULT_BASE_URL = "https://api.openai.com/v1"
    }
}
