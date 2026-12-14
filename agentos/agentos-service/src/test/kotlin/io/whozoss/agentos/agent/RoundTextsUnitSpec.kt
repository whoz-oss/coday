package io.whozoss.agentos.agent

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class RoundTextsUnitSpec :
    StringSpec({
        fun roundTexts(vararg texts: String) = RoundTexts().apply { texts.forEach(::add) }

        "the texts of successive responses are a paragraph apart" {
            RoundTexts.join(listOf("First.", "Second.", "Third.")) shouldBe "First.\n\nSecond.\n\nThird."
        }

        "a text that ends on a line break is followed by the next one without another separator" {
            RoundTexts.join(listOf("First.\n", "Second.")) shouldBe "First.\nSecond."
        }

        "nothing is separated from the start of the stream" {
            RoundTexts.separatorBefore("") shouldBe ""
            RoundTexts.separatorBefore("Text.") shouldBe RoundTexts.SEPARATOR
        }

        "a response that wrote nothing is not a round of text" {
            roundTexts("", "First.", "").withoutRepeatedStart("First.\n\nDone.") shouldBe "Done."
        }

        "what a message repeats at its start is removed, with the separator that follows it" {
            roundTexts("First.", "Second.").withoutRepeatedStart("First.\n\nSecond.\n\nDone.") shouldBe "Done."
        }

        "a message made only of the texts has nothing left" {
            roundTexts("First.", "Second.").withoutRepeatedStart("First.\n\nSecond.") shouldBe ""
        }

        "the separator is not removed when the last text ends on a line break, as the stream did not add one" {
            roundTexts("First.\n").withoutRepeatedStart("First.\nDone.") shouldBe "Done."
        }

        "a message stored with the texts glued is recognised too" {
            roundTexts("First.", "Second.").withoutRepeatedStart("First.Second.Done.") shouldBe "Done."
        }

        "a message that does not start with the texts is kept whole" {
            roundTexts("First.").withoutRepeatedStart("Other.\n\nDone.") shouldBe "Other.\n\nDone."
        }

        "without any text recorded the message is kept whole" {
            RoundTexts().withoutRepeatedStart("Done.") shouldBe "Done."
        }

        "cleared, the texts are forgotten" {
            roundTexts("First.").apply { clear() }.withoutRepeatedStart("First.\n\nDone.") shouldBe "First.\n\nDone."
        }
    })
