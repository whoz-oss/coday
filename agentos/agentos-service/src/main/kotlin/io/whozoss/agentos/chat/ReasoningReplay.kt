package io.whozoss.agentos.chat

import com.github.benmanes.caffeine.cache.Cache
import com.github.benmanes.caffeine.cache.Caffeine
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
 *
 * The replay puts the calls last. An answer that goes on after a call (Claude can think between two calls) is recorded
 * without any part: sent back in another order, its reasoning would be refused.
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
    ): String? {
        val parts = answer.parts.filterNot { it is ReasoningPart && it.payload() == null }
        if (parts.none { it !is ToolCallPart && (it.payload() != null || it.attributes().isNotEmpty()) }) return null
        val beforeCalls = parts.takeWhile { it !is ToolCallPart }
        val callsAreLast = parts.drop(beforeCalls.size).all { it is ToolCallPart }
        return mapper.writeValueAsString(Envelope(model, if (callsAreLast) beforeCalls else emptyList()))
    }

    /** Whether [packed] is the reasoning of an answer of [model] that could not be kept, see [pack]. */
    fun isLost(
        model: String,
        packed: String?,
    ): Boolean = read(model, packed)?.parts?.isEmpty() == true

    /** Empty when nothing was recorded for [model], or when another version of Spring AI wrote it in another form. */
    fun unpack(
        model: String,
        packed: String?,
    ): List<MessagePart> = read(model, packed)?.parts.orEmpty()

    private fun read(
        model: String,
        packed: String?,
    ): Envelope? =
        packed
            ?.let { json ->
                runCatching { mapper.readValue<Envelope>(json) }
                    .onFailure { logger.warn { "Recorded reasoning is not readable, left out: ${it.message}" } }
                    .getOrNull()
            }?.takeIf { it.model == model }
}

/**
 * The newest reasoning of each refused request, over all the cases, by the hash of its payload. In memory only: after a
 * restart, or on another instance, a case pays one more refused request.
 */
internal class RefusedReasoning {
    private val payloads: Cache<Int, Boolean> = Caffeine.newBuilder().maximumSize(10_000).build()

    fun add(reasoning: ReasoningPart) = payloads.put(reasoning.payload().hashCode(), true)

    operator fun contains(reasoning: ReasoningPart) =
        reasoning.payload() != null && payloads.getIfPresent(reasoning.payload().hashCode()) != null
}

/**
 * Sends a request again without its reasoning when the provider refuses it: a routing policy that fell back to another
 * model family, or instructions, tools or messages that changed since Claude produced it. The refused reasoning stays in
 * the events of the case, so it is left out of every next request; the reasoning produced after it is sent.
 *
 * It also fails a stream that the provider cut, which Spring AI ends as if the answer were whole.
 */
internal class ReasoningFallbackChatModel(
    private val delegate: ChatModel,
    private val refusedReasoning: RefusedReasoning,
) : ChatModel {
    override fun getOptions(): ChatOptions = delegate.options

    override fun call(prompt: Prompt): ChatResponse {
        val sent = prompt.withoutRefusedReasoning()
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
            val sent = prompt.withoutRefusedReasoning()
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
        val newest = prompt.reasoning().lastOrNull { it.payload() != null } ?: return false
        val refused = error.causeChain().any { REFUSED.containsMatchIn(it.message.orEmpty()) }
        if (refused) refusedReasoning.add(newest)
        return refused
    }

    private fun Prompt.reasoning() = instructions.filterIsInstance<AssistantMessage>().flatMap { it.reasoning }

    /** Without the reasoning up to the newest one that was refused. */
    private fun Prompt.withoutRefusedReasoning(): Prompt {
        val reasoning = reasoning()
        val refused = reasoning.indexOfLast { it in refusedReasoning } + 1
        return if (refused == 0) this else withoutReasoning(reasoning.take(refused).toSet())
    }

    private fun Prompt.withoutReasoning(parts: Set<ReasoningPart> = reasoning().toSet()) =
        Prompt(
            instructions.map { message ->
                if (message is AssistantMessage) {
                    AssistantMessage
                        .builder()
                        .parts(message.parts.filterNot { it in parts })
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
         * The HTTP 400 of the provider SDKs. OpenAI: "The encrypted content ... could not be verified". Claude:
         * "Invalid `signature` in `thinking` block", "`thinking` [...] blocks [...] cannot be modified".
         */
        val REFUSED = Regex("(?is)^400: .*(encrypted[_ ]content|signature.{0,20}thinking|thinking.{0,80}cannot be modified)")
    }
}
