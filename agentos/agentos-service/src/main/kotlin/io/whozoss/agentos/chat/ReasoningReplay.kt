package io.whozoss.agentos.chat

import io.whozoss.agentos.util.causeChain
import mu.KLogging
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.part.MessagePart
import org.springframework.ai.chat.messages.part.ReasoningPart
import org.springframework.ai.chat.messages.part.ToolCallPart
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.retry.TransientAiException
import reactor.core.publisher.Flux
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue

/**
 * The reasoning of a tool round as stored on its first tool request: the encrypted or signed reasoning of the answer,
 * with the text around it (OpenAI marks a text before a tool call as a commentary, and wants the mark back), and the
 * model they belong to. Another model gets none of it. The tool calls are not in it: each has its own event.
 */
internal object RecordedReasoning : KLogging() {
    private data class Envelope(
        val model: String,
        val parts: List<MessagePart>,
    )

    private val mapper = jacksonObjectMapper()

    /** Null when [answer] holds nothing that its text alone does not tell. */
    fun pack(
        model: String,
        answer: AssistantMessage,
    ): String? =
        answer.parts
            .filterNot { it is ToolCallPart || (it is ReasoningPart && it.payload() == null) }
            .takeIf { parts -> parts.any { it.payload() != null || it.attributes().isNotEmpty() } }
            ?.let { mapper.writeValueAsString(Envelope(model, it)) }

    /** Empty when nothing was recorded for [model], or when another version of Spring AI wrote it in another form. */
    fun unpack(
        model: String,
        packed: String?,
    ): List<MessagePart> =
        packed
            ?.let { json ->
                runCatching { mapper.readValue<Envelope>(json) }
                    .onFailure { logger.warn { "Recorded reasoning is not readable, left out: ${it.message}" } }
                    .getOrNull()
            }?.takeIf { it.model == model }
            ?.parts
            .orEmpty()
}

/**
 * Sends a request again without its reasoning when the provider refuses it (a routing policy that fell back to another
 * model family), and leaves it out of the next requests of this instance, which serves one run.
 *
 * It also fails a stream that the provider cut, which Spring AI ends as if the answer were whole.
 */
internal class ReasoningFallbackChatModel(
    private val delegate: ChatModel,
) : ChatModel {
    @Volatile
    private var refused = false

    override fun getOptions(): ChatOptions = delegate.options

    override fun call(prompt: Prompt): ChatResponse {
        val sent = if (refused) prompt.withoutReasoning() else prompt
        return try {
            delegate.call(sent)
        } catch (e: RuntimeException) {
            if (!refuses(sent, e)) throw e
            delegate.call(sent.withoutReasoning())
        }
    }

    /** An HTTP error comes before any chunk, so sending the request again repeats nothing. */
    override fun stream(prompt: Prompt): Flux<ChatResponse> =
        Flux.defer {
            val sent = if (refused) prompt.withoutReasoning() else prompt
            streamWhole(sent).onErrorResume { e -> if (refuses(sent, e)) streamWhole(sent.withoutReasoning()) else Flux.error(e) }
        }

    /** Only a finish reason tells that the answer is whole. */
    private fun streamWhole(prompt: Prompt): Flux<ChatResponse> =
        Flux.defer {
            var finished = false
            delegate
                .stream(prompt)
                .doOnNext { if (!it.result?.metadata?.finishReason.isNullOrEmpty()) finished = true }
                .concatWith(Flux.defer { if (finished) Flux.empty() else Flux.error(TransientAiException(CUT)) })
        }

    private fun refuses(
        prompt: Prompt,
        error: Throwable,
    ): Boolean {
        val refuses = prompt.hasReasoning() && error.causeChain().any { REFUSED.containsMatchIn(it.message.orEmpty()) }
        if (refuses) refused = true
        return refuses
    }

    private fun Prompt.hasReasoning() = instructions.any { it is AssistantMessage && it.reasoning.isNotEmpty() }

    private fun Prompt.withoutReasoning() =
        Prompt(
            instructions.map { message ->
                if (message is AssistantMessage) {
                    AssistantMessage
                        .builder()
                        .parts(message.parts.filterNot { it is ReasoningPart })
                        .properties(message.metadata)
                        .build()
                } else {
                    message
                }
            },
            options,
        )

    private companion object {
        const val CUT = "The provider stopped before the end of the answer"

        /**
         * The HTTP 400 of the provider SDKs. OpenAI: "The encrypted content ... could not be verified". Claude, behind a
         * router: "Invalid `signature` in `thinking` block".
         */
        val REFUSED = Regex("(?is)^400: .*(encrypted[_ ]content|signature.{0,20}thinking)")
    }
}
