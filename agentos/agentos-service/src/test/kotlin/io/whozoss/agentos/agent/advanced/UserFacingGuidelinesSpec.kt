package io.whozoss.agentos.agent.advanced

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.prompt.Prompt

class UserFacingGuidelinesSpec :
    StringSpec({
        val f = StepFixture()

        // ── Language detection ──────────────────────────────────────────────────────────────────

        "detectUserLanguage returns null when no user messages" {
            UserFacingGuidelines(mockk(relaxed = true))
                .detectUserLanguage(listOf(f.agentMessage("Bonjour, comment puis-je vous aider ?"))) shouldBe null
        }

        "detectUserLanguage calls LLM with user messages only and extracts language from tags" {
            val promptSlot = slot<Prompt>()
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { chatClient.prompt(capture(promptSlot)).call().content() } returns "<language>French</language>"
            val events = listOf(f.userMessage("Cherche-moi des développeurs Angular"), f.agentMessage("Consultor Senior de Ciberseguridad"))

            UserFacingGuidelines(chatClient).detectUserLanguage(events) shouldBe "French"
            promptSlot.captured.instructions.first().text shouldNotContain "Ciberseguridad"
        }

        "detectUserLanguage returns null when LLM response has no language tags" {
            UserFacingGuidelines(chatClientAnswering("I cannot determine the language."))
                .detectUserLanguage(listOf(f.userMessage("hello"))) shouldBe null
        }

        "detectUserLanguage returns null when LLM call throws" {
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { chatClient.prompt(any<Prompt>()).call().content() } throws RuntimeException("provider error")
            UserFacingGuidelines(chatClient).detectUserLanguage(listOf(f.userMessage("hello"))) shouldBe null
        }

        "detectUserLanguage collects newest messages first up to targetChars" {
            val promptSlot = slot<Prompt>()
            val chatClient = mockk<ChatClient>(relaxed = true)
            every { chatClient.prompt(capture(promptSlot)).call().content() } returns "<language>English</language>"
            val events =
                listOf(
                    f.userMessage("old message from the start"),
                    f.userMessage("Can you look for Angular developers in Paris with 5 years of experience"),
                )

            // The newest message (~70 chars) reaches targetChars=60 alone: the old one is not sampled.
            UserFacingGuidelines(chatClient).detectUserLanguage(events, targetChars = 60)

            val promptText = promptSlot.captured.instructions.first().text
            promptText shouldContain "Angular developers"
            promptText shouldNotContain "old message from the start"
        }

        // ── Guidelines ──────────────────────────────────────────────────────────────────────────

        "buildUserFacingGuidelines includes hard language constraint when LLM detects a language" {
            val guidelines =
                UserFacingGuidelines(chatClientAnswering("<language>English</language>"))
                    .buildUserFacingGuidelines(listOf(f.userMessage("Hello, can you help me?")))!!
            guidelines shouldContain "IMPORTANT"
            guidelines shouldContain "English"
            guidelines shouldContain "hard constraint"
        }

        "buildUserFacingGuidelines keeps the static rules without a language constraint when no user messages" {
            val guidelines =
                UserFacingGuidelines(mockk(relaxed = true))
                    .buildUserFacingGuidelines(listOf(f.agentMessage("Bonjour, comment puis-je vous aider ?")))!!
            guidelines shouldContain "discriminate"
            guidelines shouldContain "technical IDs"
            guidelines.lines().any { it.startsWith("IMPORTANT") } shouldBe false
        }

        "buildUserFacingGuidelines uses preferredLanguage from sessionContext when no language is detected" {
            // Scheduled cases: no conversational text, preferredLanguage injected by ScheduledPromptExecutor.
            val event = f.userMessage("@agent Run the weekly digest report.", mapOf("preferredLanguage" to "fr"))
            val guidelines = UserFacingGuidelines(mockk(relaxed = true)).buildUserFacingGuidelines(listOf(event))!!
            guidelines shouldContain "fr"
            guidelines shouldContain "IMPORTANT"
            guidelines shouldContain "hard constraint"
        }

        "buildUserFacingGuidelines prefers the detected language over preferredLanguage in sessionContext" {
            val event = f.userMessage("Finde mir Angular-Entwickler in Berlin", mapOf("preferredLanguage" to "should-not-appear"))
            val guidelines =
                UserFacingGuidelines(chatClientAnswering("<language>German</language>")).buildUserFacingGuidelines(listOf(event))!!
            guidelines shouldContain "German"
            guidelines shouldNotContain "should-not-appear"
        }

        "buildUserFacingGuidelines ignores blank preferredLanguage in sessionContext" {
            val event = f.userMessage("@agent Run the report.", mapOf("preferredLanguage" to "   "))
            val guidelines = UserFacingGuidelines(mockk(relaxed = true)).buildUserFacingGuidelines(listOf(event))!!
            guidelines shouldContain "discriminate"
            guidelines.lines().any { it.startsWith("IMPORTANT") } shouldBe false
        }
    })
