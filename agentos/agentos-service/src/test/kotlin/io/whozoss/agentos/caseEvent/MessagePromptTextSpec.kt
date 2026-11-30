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

        "a message of comments only has no trailing text" {
            listOf(MessageContent.Annotation(eventId = eventId, quote = "step 2", comment = "too vague")).promptText() shouldBe
                "[Comment on a passage of an earlier message]\n> step 2\n\ntoo vague"
        }
    })
