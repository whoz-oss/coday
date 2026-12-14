package io.whozoss.agentos.chat

import com.anthropic.errors.AnthropicServiceException
import com.openai.errors.OpenAIServiceException
import io.whozoss.agentos.util.causeChain
import mu.KLogging
import org.springframework.ai.chat.messages.AssistantMessage
import org.springframework.ai.chat.messages.part.ReasoningPart
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.ai.retry.TransientAiException
import reactor.core.publisher.Flux
import tools.jackson.module.kotlin.jacksonObjectMapper
import tools.jackson.module.kotlin.readValue

/**
 * The reasoning of a tool round as stored on its first tool request: the encrypted or signed parts of the answer, and
 * the model they belong to. Another model gets none of them back.
 */
internal object RecordedReasoning : KLogging() {
    private data class Envelope(
        val model: String,
        val parts: List<ReasoningPart>,
    )

    private val mapper = jacksonObjectMapper()

    fun pack(
        model: String,
        answer: AssistantMessage,
    ): String? =
        answer.parts
            .filterIsInstance<ReasoningPart>()
            .filter { it.payload() != null }
            .takeIf { it.isNotEmpty() }
            ?.let { mapper.writeValueAsString(Envelope(model, it)) }

    fun unpack(
        model: String,
        packed: String?,
    ): List<ReasoningPart> =
        packed
            ?.let { runCatching { mapper.readValue<Envelope>(it) }.onFailure { logger.debug { "Unreadable reasoning left out" } }.getOrNull() }
            ?.takeIf { it.model == model }
            ?.parts
            .orEmpty()
}

/**
 * Sends a request again without its reasoning when the provider refuses it (a routing policy that fell back to another
 * model family), and leaves it out of the next requests of this instance, which serves one run.
 */
internal class ReasoningFallbackChatModel(
    private val delegate: ChatModel,
    private val inFlight: InFlightCall,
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
            complete(sent).onErrorResume { e -> if (refuses(sent, e)) complete(sent.withoutReasoning()) else Flux.error(e) }
        }

    /** Spring AI ends a stream the provider cut as if the answer were whole: only a finish reason tells it is. */
    private fun complete(prompt: Prompt): Flux<ChatResponse> =
        Flux.defer {
            var finished = false
            delegate
                .stream(prompt)
                .doOnCancel(inFlight::cancel)
                .doOnNext { if (!it.result?.metadata?.finishReason.isNullOrEmpty()) finished = true }
                .concatWith(Flux.defer { if (finished) Flux.empty() else Flux.error(TransientAiException("The provider cut the answer")) })
        }

    private fun refuses(
        prompt: Prompt,
        error: Throwable,
    ): Boolean {
        val badRequest =
            error.causeChain().any {
                ((it as? OpenAIServiceException)?.statusCode() ?: (it as? AnthropicServiceException)?.statusCode()) == 400 &&
                    REFUSED.containsMatchIn(it.message.orEmpty())
            }
        return (badRequest && prompt.hasReasoning()).also { if (it) refused = true }
    }

    private fun Prompt.hasReasoning() = instructions.any { it is AssistantMessage && it.parts.any { part -> part is ReasoningPart } }

    private fun Prompt.withoutReasoning() =
        Prompt(
            instructions.map { message ->
                if (message !is AssistantMessage) {
                    message
                } else {
                    AssistantMessage
                        .builder()
                        .parts(message.parts.filterNot { it is ReasoningPart })
                        .properties(message.metadata)
                        .build()
                }
            },
            options,
        )

    private companion object {
        /** OpenAI: "The encrypted content … could not be verified". Claude: "Invalid `signature` in `thinking` block". */
        val REFUSED = Regex("(?i)encrypted[_ ]content|signature.{0,20}thinking")
    }
}
