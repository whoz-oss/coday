package io.whozoss.agentos.chatbridge

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

/** [AgentReplyPrefix]: the one place that builds `[AgentName] `, what it does to real, hostile and missing names, and idempotence. */
class AgentReplyPrefixUnitSpec :
    StringSpec({
        fun name(raw: String?) = AgentReplyPrefix.sanitise(raw)

        "a known name opens the text with the name in brackets and ONE space, the text unchanged" {
            AgentReplyPrefix.apply("ProfileCaretaker", "Here is the profile summary...") shouldBe "[ProfileCaretaker] Here is the profile summary..."
            AgentReplyPrefix.apply("Astra", "Line 1\n\n**bold** [a link](https://example.com)") shouldBe "[Astra] Line 1\n\n**bold** [a link](https://example.com)"
        }

        // ---- the real name of an agent is kept ----

        "a real name with safe punctuation is kept as written" {
            name("Reporter (beta)") shouldBe "Reporter (beta)"
            name("C++ Helper") shouldBe "C++ Helper"
            name("R&D Bot") shouldBe "R&D Bot"
            name("O'Brien") shouldBe "O'Brien"
            name("Q&A") shouldBe "Q&A"
            name("100% sure = ok, #1!") shouldBe "100% sure = ok, #1!"
            name("a - b") shouldBe "a - b"
            AgentReplyPrefix.apply("Reporter (beta)", "Hi") shouldBe "[Reporter (beta)] Hi"
            AgentReplyPrefix.apply("R&D Bot", "Hi") shouldBe "[R&D Bot] Hi"
        }

        "letters of any script and their combining marks survive intact: Hindi, Hebrew with niqqud, Thai, CJK, accents" {
            name("हिन्दी") shouldBe "हिन्दी"
            name("שָׁלוֹם") shouldBe "שָׁלוֹם"
            name("นี่คือชื่อ") shouldBe "นี่คือชื่อ"
            name("名前") shouldBe "名前"
            name("Ünïcödé") shouldBe "Ünïcödé"
            name("Équipe-Ressources_Humaines.v2") shouldBe "Équipe-Ressources_Humaines.v2"
            name("助手 Astra 2") shouldBe "助手 Astra 2"
        }

        "a decomposed and a precomposed accent give the same name: the name is NFC-normalised first" {
            name("Cafe\u0301") shouldBe "Café"
            name("Café") shouldBe "Café"
            name("Cafe\u0301") shouldBe name("Café")
            AgentReplyPrefix.apply("Cafe\u0301", "Hi") shouldBe AgentReplyPrefix.apply("Café", "Hi")
        }

        "marks that cannot be composed stay with their letter, in order" {
            name("a\u0301\u0301") shouldBe "á\u0301"
            name("b\u0301\u0302") shouldBe "b\u0301\u0302"
        }

        // ---- what is removed ----

        "a hostile name cannot open a Markdown link, a mention, a tag or emphasis: the removed characters leave no gap, pinned" {
            name("x](https://evil)") shouldBe "x(httpsevil)"
            name("<!channel>") shouldBe "!channel"
            name("@here") shouldBe "here"
            name("<@U123> *bold* `code` ~strike~") shouldBe "U123 bold code strike"
            name("[click](javascript:alert(1))") shouldBe "click(javascriptalert(1))"
            name("a|b\\c/d") shouldBe "abcd"
            name("a;b\$c^d{e}f") shouldBe "abcdef"
            name("\"quoted\"") shouldBe "quoted"
            name("*bold* `c` ~s~ \\x | y") shouldBe "bold c s x y"
            AgentReplyPrefix.apply("x](https://evil)", "Hi") shouldBe "[x(httpsevil)] Hi"
        }

        "no removed character can reach the posted prefix: none of [ ] < > * ` ~ \\ : / | @ ^ { } \$ ; \" survives" {
            val posted = name("a[b]c<d>e*f`g~h\\i:j/k|l@m^n{o}p\$q;r\"s")!!

            posted shouldBe "abcdefghijklmnopqrs"
            "[]<>*`~\\:/|@^{}\$;\"".forEach { posted.contains(it) shouldBe false }
        }

        "a semicolon never survives, so an entity such as &lt; cannot be written in a name" {
            name("a &lt; b &#60;") shouldBe "a &lt b &#60"
            name("&lt;script&gt;") shouldBe "&ltscript&gt"
        }

        "a run of underscores becomes one: the bridge renders __x__ as bold" {
            name("a__b___c") shouldBe "a_b_c"
            name("__init__") shouldBe "_init_"
            name("a_b") shouldBe "a_b"
            name("___") shouldBe "_"
        }

        "zero-width, bidi, byte-order-mark and variation-selector characters inside a name are removed, with no gap" {
            name("a\u200Bb\u202Ec\uFEFFd") shouldBe "abcd"
            name("a\u200Db") shouldBe "ab"
            name("a\u2066b\u2069c") shouldBe "abc"
            name("a\uFE0F") shouldBe "a"
            name("a\u034F") shouldBe "a"
        }

        "emoji and other symbols are removed" {
            name("😀 a 😀") shouldBe "a"
            name("Bot ★ v2") shouldBe "Bot v2"
            name("a™b©") shouldBe "ab"
        }

        "newlines, controls and runs of whitespace become single spaces, trimmed" {
            name("A\nB") shouldBe "A B"
            name("  A \t\r\n  B  ") shouldBe "A B"
            name("A\u0000B\u0007C") shouldBe "ABC"
            name("A\u00a0B\u2003C") shouldBe "A B C"
        }

        "brackets inside a name are removed, not escaped" {
            name("My [Agent] v2") shouldBe "My Agent v2"
            name("]A[") shouldBe "A"
        }

        "a name made of letters and dots is kept as written: a chat client may auto-link evil.com, which admins are trusted not to set" {
            name("evil.com") shouldBe "evil.com"
            AgentReplyPrefix.apply("evil.com", "Hi") shouldBe "[evil.com] Hi"
        }

        // ---- no usable name: no prefix, no empty brackets ----

        "a missing name is no prefix and no empty brackets: null, empty, blank, brackets and angle brackets only" {
            listOf(null, "", "   ", "\n\t", "[]", "[ ]", "[[]]", "<>", "***", "@", "\"\"", ";;").forEach { raw ->
                name(raw) shouldBe null
                AgentReplyPrefix.apply(raw, "Hello.") shouldBe "Hello."
            }
        }

        "a name of invisible Hangul fillers only is no name: no prefix, no [ㅤ]" {
            name("\u3164") shouldBe null
            name("\u115F\u1160\uFFA0") shouldBe null
            AgentReplyPrefix.apply("\u3164", "Hello.") shouldBe "Hello."
            name("\u3164Astra\u3164") shouldBe "Astra"
        }

        "an emoji-only name is no name" {
            name("😀") shouldBe null
            name("👨‍👩‍👧") shouldBe null
            name("😀".repeat(100)) shouldBe null
            AgentReplyPrefix.apply("😀", "Hello.") shouldBe "Hello."
        }

        "a lone combining mark has no base: it is dropped, and a name of marks alone is no name" {
            name("\u0301") shouldBe null
            name("\u0301\u0302") shouldBe null
            name("\u0301a") shouldBe "a"
            name("a \u0301b") shouldBe "a b"
            name("a-\u0301") shouldBe "a-"
            AgentReplyPrefix.apply("\u0301", "Hello.") shouldBe "Hello."
        }

        "a name that is only punctuation is a name; one that is only a space is not" {
            name("...") shouldBe "..."
            name("?!") shouldBe "?!"
            name(" ") shouldBe null
        }

        // ---- the bound ----

        "a name is bounded to 64 code points, without a trailing space and without splitting a character" {
            AgentReplyPrefix.apply("x".repeat(200), "Hi") shouldBe "[${"x".repeat(64)}] Hi"
            name("é".repeat(70)) shouldBe "é".repeat(64)
            name("a".repeat(63) + " " + "b".repeat(10)) shouldBe "a".repeat(63)
            // Emoji are not kept: what is left is bounded.
            name("😀".repeat(100) + "a".repeat(100)) shouldBe "a".repeat(64)
            name("a".repeat(64)) shouldBe "a".repeat(64)
            name("a".repeat(65)) shouldBe "a".repeat(64)
        }

        "the bound never leaves a combining mark without its letter, nor cuts a letter from its marks" {
            // 64th code point is the letter b, followed by two marks that cannot be composed: the whole cluster goes.
            name("a".repeat(63) + "b\u0301\u0302") shouldBe "a".repeat(63)
            // The cluster fits exactly: nothing is cut.
            name("a".repeat(62) + "b\u0301") shouldBe "a".repeat(62) + "b\u0301"
            // A composed letter plus a mark counts for two code points and fits.
            name("a".repeat(63) + "\u0301\u0302") shouldBe "a".repeat(62) + "á\u0302"
            // Over the bound after a cluster that ends exactly at it.
            name("a".repeat(62) + "b\u0301" + "c") shouldBe "a".repeat(62) + "b\u0301"
        }

        "the bound is on code points: a name of supplementary letters is cut between two of them, never inside one" {
            val letter = "\uD835\uDC9C" // MATHEMATICAL SCRIPT CAPITAL A, a letter outside the BMP
            name(letter.repeat(70)) shouldBe letter.repeat(64)
            name(letter.repeat(70))!!.codePointCount(0, name(letter.repeat(70))!!.length) shouldBe 64
        }

        // ---- idempotence ----

        "a text that already starts with the same prefix is not prefixed again, and applying twice is applying once" {
            val once = AgentReplyPrefix.apply("Astra", "Hello.")

            AgentReplyPrefix.apply("Astra", once) shouldBe once
            AgentReplyPrefix.apply("Astra", AgentReplyPrefix.apply("Astra", once)) shouldBe "[Astra] Hello."
            AgentReplyPrefix.apply("Astra", "[Astra] Already there.") shouldBe "[Astra] Already there."
        }

        "the prefix is recognised before a space, a tab, a line break or the end of the text, not only one space" {
            AgentReplyPrefix.apply("Astra", "[Astra]\nHello") shouldBe "[Astra]\nHello"
            AgentReplyPrefix.apply("Astra", "[Astra]\r\nHello") shouldBe "[Astra]\r\nHello"
            AgentReplyPrefix.apply("Astra", "[Astra]\tHello") shouldBe "[Astra]\tHello"
            AgentReplyPrefix.apply("Astra", "[Astra]  Hello") shouldBe "[Astra]  Hello"
            AgentReplyPrefix.apply("Astra", "[Astra]") shouldBe "[Astra]"
        }

        "another bracketed token, or the same name glued to the text, is not the prefix: the real prefix is added" {
            AgentReplyPrefix.apply("Astra", "[Note] x") shouldBe "[Astra] [Note] x"
            AgentReplyPrefix.apply("Astra", "[Astra]x") shouldBe "[Astra] [Astra]x"
            AgentReplyPrefix.apply("Astra", "[Astra]: x") shouldBe "[Astra] [Astra]: x"
            AgentReplyPrefix.apply("Astra", "[Other] I forward this.") shouldBe "[Astra] [Other] I forward this."
            AgentReplyPrefix.apply("Astra", "[Astral] x") shouldBe "[Astra] [Astral] x"
        }

        "the comparison is after sanitising, and case-sensitive" {
            AgentReplyPrefix.apply("<Astra>", "[Astra] Hello.") shouldBe "[Astra] Hello."
            AgentReplyPrefix.apply("Reporter (beta)", "[Reporter (beta)] Hello.") shouldBe "[Reporter (beta)] Hello."
            AgentReplyPrefix.apply("Cafe\u0301", "[Café] Hello.") shouldBe "[Café] Hello."
            AgentReplyPrefix.apply("astra", "[Astra] Hello.") shouldBe "[astra] [Astra] Hello."
        }

        "idempotence holds for every kept kind of name" {
            listOf("Astra", "Reporter (beta)", "C++ Helper", "हिन्दी", "Cafe\u0301", "a__b", "x](https://evil)", "evil.com").forEach { raw ->
                val once = AgentReplyPrefix.apply(raw, "Hello.")

                AgentReplyPrefix.apply(raw, once) shouldBe once
            }
        }

        // ---- the text ----

        "a blank text is returned as it is: there is nothing for an agent to have said" {
            AgentReplyPrefix.apply("Astra", "") shouldBe ""
            AgentReplyPrefix.apply("Astra", "  ") shouldBe "  "
        }

        "the text is never touched: leading and trailing whitespace, Markdown and a prefix-like middle stay" {
            AgentReplyPrefix.apply("Astra", "  indented\n\ttext [Astra] inside  ") shouldBe "[Astra]   indented\n\ttext [Astra] inside  "
        }

        "the sanitised name is the same one the prefix is built from, and is null when nothing is left" {
            name("[ Astra ]") shouldBe "Astra"
            name("[]") shouldBe null
            name(null) shouldBe null
        }
    })
