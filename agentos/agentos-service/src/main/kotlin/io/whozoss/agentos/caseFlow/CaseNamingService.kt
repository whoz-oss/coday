package io.whozoss.agentos.caseFlow

import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.chat.ChatClientProvider
import io.whozoss.agentos.chat.forUtilityCall
import io.whozoss.agentos.logging.errorSafe
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.api.user.PromptCacheTtl
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.CaseUpdatedEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import io.whozoss.agentos.util.coRunCatching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mu.KLogging
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.prompt.Prompt
import org.springframework.stereotype.Service
import java.util.UUID

/**
 * Generates a short title for a [Case] from its most recent user message(s).
 *
 * Called by [CaseServiceImpl] whenever [CaseServiceImpl.triggerNamingIfNeeded] decides
 * a naming attempt is warranted. This service only generates and persists the title —
 * it does not decide whether naming should happen.
 *
 * The transcript fed to the LLM is built from the last [MAX_USER_MESSAGES_FOR_NAMING]
 * user [MessageEvent]s. Using the last messages (rather than the first) ensures the
 * title is always derived from the most contextually relevant content, including the
 * blank-title recovery path where earlier messages may already be stale.
 */
@Service
class CaseNamingService(
    private val aiModelService: AiModelService,
    private val aiProviderService: AiProviderService,
    private val chatClientProvider: ChatClientProvider,
    private val caseRepository: CaseRepository,
) {
    /**
     * Attempts to generate and persist a title for [case] from [events].
     *
     * Silently skips when no default AI model is configured for the namespace,
     * or when the LLM call fails. Emits a transient [CaseUpdatedEvent] via
     * [emitEvent] so connected SSE clients refresh immediately.
     */
    suspend fun nameCase(
        case: Case,
        events: List<CaseEvent>,
        emitEvent: (CaseEvent) -> Unit,
    ) {
        val transcript = events
            .filterIsInstance<MessageEvent>()
            .filter { it.actor.role == ActorRole.USER }
            .takeLast(MAX_USER_MESSAGES_FOR_NAMING)
            .joinToString("\n") { event ->
                event.content
                    .filterIsInstance<MessageContent.Text>()
                    .joinToString(" ") { it.content }
                    .trim()
            }.trim()

        if (transcript.isBlank()) {
            logger.debug { "[CaseNaming] No text content in user messages for case ${case.id}, skipping" }
            return
        }

        val fallbackTitle = transcript.take(MAX_FALLBACK_TITLE_LENGTH)

        val model = aiModelService.findAiModel(case.namespaceId)
        val provider = model?.let { runCatching { aiProviderService.getById(it.aiProviderId) }.getOrNull() }

        // The title derives from user content: logs only carry the case id, a length and whether the fallback was used.
        var usedFallback = false
        val title = when {
            model == null -> {
                logger.debug { "[CaseNaming] No default model in namespace ${case.namespaceId}, using fallback for case ${case.id}" }
                usedFallback = true
                fallbackTitle
            }
            provider == null -> {
                logger.warn { "[CaseNaming] Provider ${model.aiProviderId} not found for model ${model.alias ?: model.apiModelName}, using fallback for case ${case.id}" }
                usedFallback = true
                fallbackTitle
            }
            else -> generateTitle(transcript, case.id, model, provider)
                ?: fallbackTitle.also {
                    usedFallback = true
                    logger.info { "[CaseNaming] LLM call returned nothing for case ${case.id}, using fallback title (${it.length} chars)" }
                }
        }

        // Reload the case immediately before saving to avoid overwriting fields that may
        // have changed while the LLM call was in flight (status updates, concurrent writes, etc.).
        val fresh = caseRepository.findByIds(setOf(case.id)).firstOrNull() ?: case
        val updated = caseRepository.saveChange(fresh) { it.copy(title = title) }
        logger.info { "[CaseNaming] Case ${case.id} titled (${title.length} chars, fallback=$usedFallback)" }
        logger.trace { "[CaseNaming] Case ${case.id} title: \"$title\"" }

        emitEvent(
            CaseUpdatedEvent(
                namespaceId = updated.namespaceId,
                caseId = updated.id,
                title = title,
            ),
        )
    }

    private suspend fun generateTitle(
        transcript: String,
        caseId: UUID,
        model: io.whozoss.agentos.sdk.aiProvider.AiModel,
        provider: io.whozoss.agentos.sdk.aiProvider.AiProvider,
    ): String? {
        val prompt = """
            Given the following user message(s) from a conversation, reply with ONLY a short title
            (maximum 60 characters, no quotes, no punctuation at the end).
            The title must be in the same language as the message(s).

            Message(s):
            <usermessage>
            $transcript
            </usermessage>

            Title:
        """.trimIndent()

        return coRunCatching {
            val chatClient =
                chatClientProvider.getChatClient(
                    model.forUtilityCall(),
                    provider,
                    caseId.toString(),
                    promptCacheTtl = PromptCacheTtl.STANDARD,
                )
            withContext(Dispatchers.IO) {
                chatClient
                    .prompt(Prompt(UserMessage(prompt)))
                    .call()
                    .content()
            }
                ?.trim()
                ?.trimEnd('.', '!', '?')
                ?.take(MAX_TITLE_LENGTH)
                ?.takeUnless { it.isBlank() }
                ?.also { logger.debug { "[CaseNaming] LLM generated title for case $caseId (${it.length} chars)" } }
                ?: run {
                    logger.warn { "[CaseNaming] LLM returned blank title for case $caseId" }
                    null
                }
        }.onFailure { e ->
            // The provider's message can echo the transcript the title is written from: status and class above DEBUG.
            logger.errorSafe(e) { "[CaseNaming] LLM call failed for case $caseId" }
        }.getOrNull()
    }

    companion object : KLogging() {
        /** Number of recent user messages fed to the LLM for title generation. */
        const val MAX_USER_MESSAGES_FOR_NAMING = 3
        private const val MAX_TITLE_LENGTH = 60
        private const val MAX_FALLBACK_TITLE_LENGTH = 50
    }
}
