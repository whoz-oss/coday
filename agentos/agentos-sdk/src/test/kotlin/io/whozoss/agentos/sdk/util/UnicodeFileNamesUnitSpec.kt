package io.whozoss.agentos.sdk.util

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import java.nio.file.Files
import java.nio.file.Path

class UnicodeFileNamesUnitSpec :
    StringSpec({
        timeout = 5000

        val nfd = "e\u0301cran.png"
        val nfc = "\u00e9cran.png"

        fun withTempDir(block: (Path) -> Unit) {
            val dir = Files.createTempDirectory("unicode-names")
            try {
                block(dir)
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        "comparisonKey is the same for the NFC and the NFD spelling" {
            UnicodeFileNames.comparisonKey(nfd) shouldBe UnicodeFileNames.comparisonKey(nfc)
        }

        "comparisonKey folds U+202F and U+00A0 to a regular space" {
            val regular = "Capture 14.47.48.png"

            UnicodeFileNames.comparisonKey("Capture\u202F14.47.48.png") shouldBe regular
            UnicodeFileNames.comparisonKey("Capture\u00A014.47.48.png") shouldBe regular
        }

        "comparisonKey keeps the case" {
            UnicodeFileNames.comparisonKey("Readme.md") shouldNotBe UnicodeFileNames.comparisonKey("readme.md")
        }

        "findEquivalentEntry returns the real on-disk name" {
            withTempDir { dir ->
                Files.createFile(dir.resolve(nfd))

                UnicodeFileNames.findEquivalentEntry(dir, nfc) shouldBe nfd
            }
        }

        "findEquivalentEntry returns the real name of an entry holding a narrow no-break space" {
            withTempDir { dir ->
                Files.createFile(dir.resolve("a\u202Fb.png"))

                UnicodeFileNames.findEquivalentEntry(dir, "a b.png") shouldBe "a\u202Fb.png"
            }
        }

        "findEquivalentEntry returns null when nothing matches" {
            withTempDir { dir ->
                Files.createFile(dir.resolve("other.png"))

                UnicodeFileNames.findEquivalentEntry(dir, nfc) shouldBe null
            }
        }

        "findEquivalentEntry is case-sensitive" {
            withTempDir { dir ->
                Files.createFile(dir.resolve("Readme.md"))

                UnicodeFileNames.findEquivalentEntry(dir, "readme.md") shouldBe null
            }
        }

        "findEquivalentEntry returns null for a missing directory" {
            withTempDir { dir ->
                UnicodeFileNames.findEquivalentEntry(dir.resolve("missing"), nfc) shouldBe null
            }
        }

        "findEquivalentEntry returns null when the path is a file" {
            withTempDir { dir ->
                val file = Files.createFile(dir.resolve("file.txt"))

                UnicodeFileNames.findEquivalentEntry(file, nfc) shouldBe null
            }
        }

        "findEquivalentEntry throws when two entries are equivalent, without a path in the message" {
            withTempDir { dir ->
                // U+202F and U+00A0 siblings: also valid on a filesystem that merges NFC and NFD names.
                Files.createFile(dir.resolve("a\u202Fb.png"))
                Files.createFile(dir.resolve("a\u00A0b.png"))

                val exception = shouldThrow<AmbiguousFileNameException> { UnicodeFileNames.findEquivalentEntry(dir, "a b.png") }

                exception.message shouldNotContain dir.toString()
            }
        }
    })
