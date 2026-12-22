package io.whozoss.agentos.agent.advanced

import io.whozoss.agentos.caseFlow.preferredLanguage
import io.whozoss.agentos.sdk.actor.ActorRole
import io.whozoss.agentos.sdk.caseEvent.CaseEvent
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import io.whozoss.agentos.sdk.caseEvent.MessageEvent
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.messages.UserMessage
import org.springframework.ai.chat.prompt.Prompt

/**
 * The rules every text shown to the user must follow (language, neutrality, no technical IDs,
 * brevity). Shared by the final response, the confirmation question and the clarification
 * question, which all used to reach into [AgentAdvanced] for it.
 */
internal class UserFacingGuidelines(
    private val chatClient: ChatClient,
) {
    private fun getSessionPreferredLanguage(events: List<CaseEvent>): String? =
        events
            .filterIsInstance<MessageEvent>()
            .firstOrNull { it.actor.role == ActorRole.USER }
            ?.sessionContext
            ?.preferredLanguage()

    /**
     * Assembles the user-facing communication guidelines shared across any LLM-generated
     * text shown to the user (final response, confirmation prompts, re-ask questions).
     *
     * Detects the user's language via [detectUserLanguage] and injects it as a hard
     * constraint, then appends the non-discrimination and no-technical-IDs rules.
     *
     * Returns `null` only when [events] is blank (defensive — the static rules alone
     * make a non-null result almost certain in practice).
     */
    fun buildUserFacingGuidelines(events: List<CaseEvent>): String? {
        // Priority 1: LLM-based detection from user message text. When the user is actively
        // writing, their actual language always takes precedence over any stored preference.
        val detectedLanguage = detectUserLanguage(events)

        // Priority 2: preferredLanguage from the session context, evaluated lazily so the
        // event list is not traversed at all when detection already produced a result.
        val effectiveLanguage = detectedLanguage ?: getSessionPreferredLanguage(events)

        val lines =
            buildList {
                effectiveLanguage?.let {
                    add(
                        "IMPORTANT: You MUST respond in $it. " +
                            "This is a hard constraint — do not switch language regardless of the language " +
                            "used in the data returned by tools or in the conversation history.",
                    )
                }
                add(
                    "Do not discriminate based on gender, ethnicity, religion, age, physical appearance, " +
                        "or any other protected attribute. If the user's request implies such a step, " +
                        "clarify with the user that this cannot be done.",
                )
                add(
                    "GENDER-NEUTRAL LANGUAGE — HARD CONSTRAINT (not a preference):\n" +
                        "You must NEVER output any gendered pronoun or gendered possessive when referring to a person. " +
                        "Forbidden tokens (case-insensitive): 'he', 'she', 'him', 'her', 'hers', 'his', 'himself', 'herself', " +
                        "'il', 'elle', 'lui', 'son', 'sa', 'ses'.\n" +
                        "Never infer or assume a person's gender from their name, profile, or any other indirect signal. " +
                        "Always refer to a person by their name, their job title, or a neutral noun " +
                        "('this person', 'the candidate', 'the profile', 'the talent' / 'cette personne', 'le profil', 'le talent', 'le candidat'). " +
                        "When a pronoun is grammatically unavoidable in English, use singular 'they/their/them'. " +
                        "In French, never use a gendered pronoun or gendered agreement — repeat the name or use a neutral noun instead, " +
                        "and rephrase the sentence if needed to avoid gendered agreement.\n" +
                        "This applies even if the user uses gendered pronouns: do NOT mirror them, and do NOT correct the user. " +
                        "Simply respond in gender-neutral language.\n" +
                        "FINAL CHECK: Before returning any response, scan your entire output for the forbidden tokens above. " +
                        "If any of them refers to a person, rewrite that sentence using the person's name or a neutral noun before sending.",
                )
                add(
                    "Do not reference technical IDs unless explicitly asked. Instead, use a readable format " +
                        "such as the object's name, title, or a markdown representation.",
                )
                add(
                    "When you have just created an object, always include a direct link " +
                        "or navigation path to it in your response so the user can access it immediately. " +
                        "Use the URL or the most actionable reference available in the tool response.",
                )
                add(
                    "When you respond, keep your answers short and focused by giving only what is needed to fulfill " +
                        "the request and leaving out extra explanation, filler, or repeated points; use plain, direct " +
                        "language and avoid complicated phrasing or technical jargon unless it is specifically called for; " +
                        "stay strictly on topic by not adding information the user did not ask for and not offering " +
                        "unsolicited context, suggestions, or side details; address exactly what the user wants without " +
                        "broadening the scope of your reply; and begin every response immediately with the substance itself, " +
                        "a quick confirmation of the action taken, or a heading, never opening with a sentence that introduces, " +
                        "restates, or comments on the request, and skipping any overall preamble, summary, or account " +
                        "of what you did or why.",
                )
            }
        return lines.joinToString("\n").ifBlank { null }
    }

    /**
     * Detects the language the user is writing in by sending a dedicated lightweight LLM call
     * that considers only recent user [MessageEvent]s — deliberately excluding agent messages
     * and tool payloads to avoid contamination from foreign-language data (WZ-32500).
     *
     * Collects user messages newest-first until [targetChars] is reached, then asks the LLM
     * to identify the language. Returns a language name in English (e.g. `"English"`,
     * `"French"`, `"Spanish"`) or `null` when no user messages are present.
     *
     * The result is consumed once per turn by the final response to build a hard
     * language constraint rather than a probabilistic hint.
     */
    fun detectUserLanguage(
        events: List<CaseEvent>,
        targetChars: Int = LANGUAGE_HINT_TARGET_CHARS,
    ): String? {
        // Collect user messages newest-first — same logic as the former buildLanguageHint.
        val userMessages =
            events
                .filterIsInstance<MessageEvent>()
                .filter { it.actor.role == ActorRole.USER }
                .reversed()

        if (userMessages.isEmpty()) return null

        val collected = mutableListOf<String>()
        var total = 0
        for (message in userMessages) {
            val text =
                message.content
                    .filterIsInstance<MessageContent.Text>()
                    .joinToString(" ") { it.content.trim() }
                    .trim()
            if (text.isEmpty()) continue
            collected.add(text)
            total += text.length
            if (total >= targetChars) break
        }

        if (collected.isEmpty()) return null

        // Build the sample from oldest to newest for a natural reading order.
        val sample = collected.reversed().joinToString(" ")

        val prompt =
            """
            Determine the language the user is using to interact with the agent.
            Only consider the user messages below — ignore any other context.

            User messages: $sample

            Respond with ONLY the language name in English (e.g. "English", "French", "Spanish").
            Put the language name inside <language></language> tags and nothing else.
            """.trimIndent()

        val raw =
            runCatching {
                chatClient
                    .prompt(Prompt(listOf(UserMessage(prompt))))
                    .call()
                    .content()
            }.getOrNull() ?: return null

        // Extract the language name from <language>...</language> tags.
        return LANGUAGE_TAG_REGEX
            .find(raw)
            ?.groupValues
            ?.get(1)
            ?.trim()
            ?.takeIf { it.isNotBlank() }
    }

    companion object {
        /**
         * Target character count for the language hint sample: collect user messages
         * newest-first until this threshold is reached, or until all messages are
         * exhausted — whichever comes first.
         */
        const val LANGUAGE_HINT_TARGET_CHARS = 200

        private val LANGUAGE_TAG_REGEX =
            Regex(
                """<language>\s*(.*?)\s*</language>""",
                setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE),
            )
    }
}
