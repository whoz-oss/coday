package io.whozoss.agentos.caseEvent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.sdk.caseEvent.MessageContent
import java.util.UUID

class MessagePromptTextSpec :
    StringSpec({
        val eventId = UUID.randomUUID()

        "without comments, the text parts joined by the separator, as before" {
            listOf(MessageContent.Text("one"), MessageContent.Text("two")).promptText() shouldBe "one\ntwo"
            listOf(MessageContent.Text("one"), MessageContent.Text("two")).promptText(" ") shouldBe "one two"
            listOf(MessageContent.Audio(path = "v.webm", mimeType = "audio/webm"), MessageContent.Text("said"))
                .promptText() shouldBe "said"
        }

        "a comment is the header, the passage quoted line by line, a blank line, then the comment" {
            MessageContent.Annotation(eventId = eventId, quote = "  first line\n\nthird line ", comment = " why? ")
                .promptText() shouldBe
                "[Comment on a passage of an earlier message]\n> first line\n>\n> third line\n\nwhy?"
        }

        "the comments come first, in their order, then the text, wherever the parts are" {
            val content =
                listOf(
                    MessageContent.Text("Please fix both."),
                    MessageContent.Annotation(eventId = eventId, quote = "step 2", comment = "too vague"),
                    MessageContent.Annotation(eventId = eventId, quote = "step 4", comment = "wrong order"),
                )

            content.promptText() shouldBe
                """
                [Comment on a passage of an earlier message]
                > step 2

                too vague

                [Comment on a passage of an earlier message]
                > step 4

                wrong order

                Please fix both.
                """.trimIndent()
        }

        "a summary input keeps the text first, and cuts a long passage without splitting an emoji" {
            // The emoji (two UTF-16 units) straddles the cut: it is dropped whole, never cut in half.
            val passage = "x".repeat(SUMMARY_QUOTE_CHARS - 2) + "\uD83D\uDE80" + "tail"
            val content =
                listOf(
                    MessageContent.Annotation(eventId = eventId, quote = passage, comment = "why?"),
                    MessageContent.Text("fix it"),
                )

            val summary = content.summaryText()

            val kept = "x".repeat(SUMMARY_QUOTE_CHARS - 2) + "\uD83D\uDE80"
            summary shouldBe "fix it (comment on \"$kept…\": why?)"
        }

        "what a user wrote is the text and the comments, not the quoted passages" {
            listOf(
                MessageContent.Annotation(eventId = eventId, quote = "@carol wrote this", comment = "@bob look"),
                MessageContent.Text("and fix it"),
            ).writtenText() shouldBe "@bob look and fix it"
        }

        "a message of comments only has no trailing text" {
            val commentOnly =
                listOf(MessageContent.Annotation(eventId = eventId, quote = "step 2", comment = "too vague"))
            commentOnly.promptText() shouldBe
                "[Comment on a passage of an earlier message]\n> step 2\n\ntoo vague"
        }
    })
