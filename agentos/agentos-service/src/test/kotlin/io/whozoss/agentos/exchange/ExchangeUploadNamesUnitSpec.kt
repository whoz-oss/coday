package io.whozoss.agentos.exchange

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith

/**
 * Unit tests for [ExchangeUploadNames]: the name a user uploads is cleaned to plain ASCII so the agent tools,
 * which match names byte for byte, can reach it (#2223). Inputs are written with escapes so the spec does not
 * depend on how the source file is normalized.
 */
class ExchangeUploadNamesUnitSpec : StringSpec() {
    init {
        "the macOS screenshot name in NFD with a narrow no-break space is cleaned" {
            val nfd = "Capture d\u2019e\u0301cran 2026-12-11 a\u0300\u202F14.47.48.png"

            ExchangeUploadNames.clean(nfd) shouldBe "Capture d'ecran 2026-12-11 a 14.47.48.png"
        }

        "the same screenshot name in NFC gives the same result" {
            val nfc = "Capture d\u2019\u00E9cran 2026-12-11 \u00E0\u202F14.47.48.png"

            ExchangeUploadNames.clean(nfc) shouldBe "Capture d'ecran 2026-12-11 a 14.47.48.png"
        }

        "letters that do not decompose are spelled in ASCII" {
            ExchangeUploadNames.clean("\u0153uvre \u00DF.pdf") shouldBe "oeuvre ss.pdf"
        }

        "a dash becomes a hyphen" {
            ExchangeUploadNames.clean("r\u00E9sum\u00E9 \u2014 v2.docx") shouldBe "resume - v2.docx"
        }

        "an ellipsis becomes three dots" {
            ExchangeUploadNames.clean("wait\u2026.txt") shouldBe "wait....txt"
        }

        "characters forbidden in a name become underscores" {
            ExchangeUploadNames.clean("a:b*c?.txt") shouldBe "a_b_c_.txt"
        }

        "no path separator survives" {
            ExchangeUploadNames.clean("a/b\\c.txt") shouldBe "a_b_c.txt"
            ExchangeUploadNames.clean("../x.txt") shouldBe ".._x.txt"
        }

        "a name without any ASCII letter keeps only its extension" {
            ExchangeUploadNames.clean("\u65E5\u672C.png") shouldBe "file.png"
        }

        "a name that carries no information becomes file, never empty, dot or double dot" {
            ExchangeUploadNames.clean("\u2026") shouldBe "file"
            ExchangeUploadNames.clean("..") shouldBe "file"
            ExchangeUploadNames.clean(".") shouldBe "file"
            ExchangeUploadNames.clean("   ") shouldBe "file"
            ExchangeUploadNames.clean("") shouldBe "file"
        }

        "runs of spaces are collapsed and the edges trimmed" {
            ExchangeUploadNames.clean("  a   b  .txt") shouldBe "a b .txt"
        }

        "a name longer than 255 characters is cut in the base and keeps its extension" {
            val cleaned = ExchangeUploadNames.clean("a".repeat(300) + ".png")

            cleaned.length shouldBe 255
            cleaned shouldEndWith ".png"
        }

        "a clean ASCII name is unchanged" {
            listOf("report.txt", "v1.2-notes.md", ".env", "README").forEach {
                ExchangeUploadNames.clean(it) shouldBe it
            }
        }
    }
}
