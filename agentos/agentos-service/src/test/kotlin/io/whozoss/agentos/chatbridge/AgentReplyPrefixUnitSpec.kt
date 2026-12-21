package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

/** [AgentReplyPrefix]: what it does to real and hostile names, the bound and idempotence. */
class AgentReplyPrefixUnitSpec :
    StringSpec({
        fun name(raw: String?) = AgentReplyPrefix.sanitise(raw)

        "a known name opens the text with the name in brackets and ONE space, the text unchanged" {
            AgentReplyPrefix.apply("Astra", "Line 1\n\n**bold** [a link](https://example.com)") shouldBe "[Astra] Line 1\n\n**bold** [a link](https://example.com)"
        }

        "real names are kept: safe punctuation, any script, accents and combining marks" {
            name("Reporter (beta)") shouldBe "Reporter (beta)"
            name("R&D Bot, O'Brien: C++ #1!") shouldBe "R&D Bot, O'Brien C++ #1!"
            name("हिन्दी") shouldBe "हिन्दी"
            name("名前 Astra 2") shouldBe "名前 Astra 2"
        }

        "a decomposed and a precomposed accent give the same name" {
            name("Cafe\u0301") shouldBe "Café"
            name("Cafe\u0301") shouldBe name("Café")
        }

        "a hostile name cannot open a link, a mention, a tag, emphasis or a second prefix; removed characters leave no gap" {
            name("x](https://evil)") shouldBe "x(httpsevil)"
            name("<!channel>") shouldBe "!channel"
            name("@here") shouldBe "here"
            name("My [Agent] *b* `c` ~s~ a|b\\c/d ^{}\$;\"") shouldBe "My Agent b c s abcd"
            AgentReplyPrefix.apply("x](https://evil)", "Hi") shouldBe "[x(httpsevil)] Hi"
        }

        "a run of underscores becomes one: the bridge renders __x__ as bold" {
            name("__bold__") shouldBe "_bold_"
            name("a_\u200B_b") shouldBe "a_b"
        }

        "zero-width, bidi and byte-order-mark characters, controls, emoji and invisible Hangul fillers are removed, with no gap" {
            name("a\u200Bb\u202Ec\uFEFFd\u2066e\u0000f") shouldBe "abcdef"
            name("😀 a 😀 ★") shouldBe "a"
            name("\u3164Astra\u115F\u1160\uFFA0") shouldBe "Astra"
        }

        "a combining mark is kept only right after a letter or digit: a leading or detached one is dropped, a marks-only name has no prefix" {
            name("\uFE0F\u034F\u17B4") shouldBe null
            AgentReplyPrefix.apply("\uFE0F", "Hello.") shouldBe "Hello."
            name("\u0301Astra") shouldBe "Astra"
            name("a \u0301b-\u0301") shouldBe "a b-"
            name("Cafe\u0301 हिन्दी นี่") shouldBe "Café हिन्दी นี่"
        }

        "whitespace runs, including Unicode spaces and line breaks, become one space, trimmed" {
            name("  A \t\r\n  B\u00a0\u2003C  ") shouldBe "A B C"
        }

        "a missing, blank or all-removed name gives no prefix" {
            listOf(null, "", "   ", "[]", "<>", "***", "\"\"", "\u3164", "😀").forEach { raw ->
                name(raw) shouldBe null
                AgentReplyPrefix.apply(raw, "Hello.") shouldBe "Hello."
            }
        }

        "a name is cut to 64 code points, never inside a surrogate pair, without a trailing space" {
            name("a".repeat(65)) shouldBe "a".repeat(64)
            name("a".repeat(63) + " " + "b".repeat(10)) shouldBe "a".repeat(63)
            val letter = "\uD835\uDC9C" // a letter outside the BMP
            name(letter.repeat(70)) shouldBe letter.repeat(64)
        }

        "a text that already starts with the same prefix is not prefixed again" {
            val once = AgentReplyPrefix.apply("Astra", "Hello.")

            once shouldBe "[Astra] Hello."
            AgentReplyPrefix.apply("Astra", once) shouldBe once
            AgentReplyPrefix.apply("Astra", "[Astra]\nHello") shouldBe "[Astra]\nHello"
            AgentReplyPrefix.apply("Astra", "[Astra]") shouldBe "[Astra]"
        }

        "another bracketed token, or the same name glued to the text, is not the prefix: the real prefix is added" {
            AgentReplyPrefix.apply("Astra", "[Note] x") shouldBe "[Astra] [Note] x"
            AgentReplyPrefix.apply("Astra", "[Astra]x") shouldBe "[Astra] [Astra]x"
        }

        "idempotence holds for kept and sanitised names" {
            listOf("Astra", "Reporter (beta)", "Cafe\u0301", "a__b", "x](https://evil)").forEach { raw ->
                val once = AgentReplyPrefix.apply(raw, "Hello.")

                AgentReplyPrefix.apply(raw, once) shouldBe once
            }
        }

        "a blank text is returned as it is" {
            AgentReplyPrefix.apply("Astra", "  ") shouldBe "  "
        }
    })
