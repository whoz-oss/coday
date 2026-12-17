package io.whozoss.agentos.exchange

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.git.GitMetadataEntries
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.util.SensitiveFileDetector
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class ExchangeTransferToolSpec :
    StringSpec({
        val service = ExchangeStorageService(ExchangeStorageConfigProperties(), listOf(GitMetadataEntries()))
        val ctx = ToolContext(UUID.randomUUID(), null, null, emptyList())

        // Not valid UTF-8 on purpose: a text round trip would corrupt it.
        val binary =
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0xFF.toByte(), 0xC3.toByte(), 0x28, 0x00, 0x7F, 0xFE.toByte())

        class Fixture(
            val case: Path,
            val namespace: Path,
            val tool: ExchangeTransferTool,
        )

        fun fixture(
            writable: Set<ExchangeTransferTool.Scope> = ExchangeTransferTool.Scope.entries.toSet(),
            removable: Set<ExchangeTransferTool.Scope> = writable,
        ): Fixture {
            val base = Files.createTempDirectory("agentos-transfer-")
            val case = base.resolve("case").createDirectories()
            val namespace = base.resolve("namespace").createDirectories()
            val tool =
                ExchangeTransferTool(
                    caseRoot = case,
                    namespaceRoot = namespace,
                    writable = writable,
                    removable = removable,
                    exchangeStorageService = service,
                    denyPatterns = SensitiveFileDetector.DEFAULT_SENSITIVE_PATTERNS,
                )
            return Fixture(case, namespace, tool)
        }

        fun input(
            fromScope: String,
            from: String,
            toScope: String,
            to: String,
            mode: String = "copy",
        ) = ExchangeTransferTool.Input(fromScope, from, toScope, to, mode)

        "a namespace file is copied to the case byte for byte, and the source is kept" {
            val f = fixture()
            f.namespace.resolve("logo.png").toFile().writeBytes(binary)

            val result = f.tool.execute(input("namespace", "logo.png", "case", "img/logo.png"), ctx)

            result.success shouldBe true
            result.output shouldContain "Copied namespace:logo.png to case:img/logo.png"
            f.case.resolve("img/logo.png").toFile().readBytes().contentEquals(binary) shouldBe true
            f.namespace.resolve("logo.png").toFile().readBytes().contentEquals(binary) shouldBe true
        }

        "a case file moved to the namespace is removed from the case" {
            val f = fixture()
            f.case.resolve("report.pdf").toFile().writeBytes(binary)

            val result = f.tool.execute(input("case", "report.pdf", "namespace", "reports/report.pdf", "move"), ctx)

            result.success shouldBe true
            result.output shouldContain "Moved case:report.pdf to namespace:reports/report.pdf"
            f.case.resolve("report.pdf").exists() shouldBe false
            f.namespace.resolve("reports/report.pdf").toFile().readBytes().contentEquals(binary) shouldBe true
        }

        // On APFS the NFC and NFD spellings are the same entry: this only proves the fix on Linux CI.
        "a namespace file stored under an NFD name is copied to the case from its NFC spelling" {
            val f = fixture()
            f.namespace.resolve("e\u0301cran.png").toFile().writeBytes(binary)

            val result = f.tool.execute(input("namespace", "\u00e9cran.png", "case", "img/logo.png"), ctx)

            result.success shouldBe true
            f.case.resolve("img/logo.png").toFile().readBytes().contentEquals(binary) shouldBe true
            f.namespace.resolve("e\u0301cran.png").exists() shouldBe true
        }

        "a case file stored under an NFD name is moved to the namespace from its NFC spelling" {
            val f = fixture()
            f.case.resolve("e\u0301cran.png").toFile().writeBytes(binary)

            val result = f.tool.execute(input("case", "\u00e9cran.png", "namespace", "screens/e.png", "move"), ctx)

            result.success shouldBe true
            f.case.resolve("e\u0301cran.png").exists() shouldBe false
            f.namespace.resolve("screens/e.png").toFile().readBytes().contentEquals(binary) shouldBe true
        }

        "a read-only destination scope is refused and nothing is written" {
            val f = fixture(writable = setOf(ExchangeTransferTool.Scope.CASE))
            f.case.resolve("report.md").writeText("report")

            val result = f.tool.execute(input("case", "report.md", "namespace", "report.md"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "SCOPE_READ_ONLY"
            result.output shouldContain "namespace files are read-only"
            f.namespace.resolve("report.md").exists() shouldBe false
        }

        "copying out of a read-only scope into a writable one is allowed" {
            val f = fixture(writable = setOf(ExchangeTransferTool.Scope.CASE))
            f.namespace.resolve("template.md").writeText("template")

            val result = f.tool.execute(input("namespace", "template.md", "case", "template.md"), ctx)

            result.success shouldBe true
            f.case.resolve("template.md").readText() shouldBe "template"
        }

        "a move out of a read-only source scope is refused and nothing is changed" {
            val f = fixture(writable = setOf(ExchangeTransferTool.Scope.CASE))
            f.namespace.resolve("template.md").writeText("template")

            val result = f.tool.execute(input("namespace", "template.md", "case", "template.md", "move"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "SCOPE_READ_ONLY"
            f.namespace.resolve("template.md").readText() shouldBe "template"
            f.case.resolve("template.md").exists() shouldBe false
        }

        "a move out of a writable scope that cannot remove files is refused, a copy into it still works" {
            val f =
                fixture(
                    writable = ExchangeTransferTool.Scope.entries.toSet(),
                    removable = setOf(ExchangeTransferTool.Scope.NAMESPACE),
                )
            f.case.resolve("a.txt").writeText("case file")
            f.namespace.resolve("b.txt").writeText("namespace file")

            val move = f.tool.execute(input("case", "a.txt", "namespace", "a.txt", "move"), ctx)

            move.success shouldBe false
            move.errorType shouldBe "SCOPE_READ_ONLY"
            move.output shouldContain "use mode copy"
            f.case.resolve("a.txt").readText() shouldBe "case file"
            f.namespace.resolve("a.txt").exists() shouldBe false

            val copyIn = f.tool.execute(input("namespace", "b.txt", "case", "b.txt", "copy"), ctx)

            copyIn.success shouldBe true
            f.case.resolve("b.txt").readText() shouldBe "namespace file"
        }

        "an existing destination is refused and both files are unchanged" {
            val f = fixture()
            f.case.resolve("a.txt").writeText("case copy")
            f.namespace.resolve("a.txt").writeText("namespace copy")

            val result = f.tool.execute(input("case", "a.txt", "namespace", "a.txt", "move"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "DESTINATION_EXISTS"
            f.case.resolve("a.txt").readText() shouldBe "case copy"
            f.namespace.resolve("a.txt").readText() shouldBe "namespace copy"
        }

        "a missing source is a not found error" {
            val f = fixture()

            val result = f.tool.execute(input("case", "missing.png", "namespace", "missing.png"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "NOT_FOUND"
        }

        "git metadata and sensitive names are refused on either side" {
            val f = fixture()
            f.case.resolve(".git").createDirectories()
            f.case.resolve(".git/config").writeText("[core]")
            f.case.resolve("id_rsa").writeText("private")
            f.case.resolve("plain.txt").writeText("plain")

            val fromGit = f.tool.execute(input("case", ".git/config", "namespace", "config"), ctx)
            val fromKey = f.tool.execute(input("case", "id_rsa", "namespace", "key.txt"), ctx)
            val toKey = f.tool.execute(input("case", "plain.txt", "namespace", "copy/id_rsa"), ctx)

            fromGit.success shouldBe false
            fromKey.success shouldBe false
            fromKey.errorType shouldBe "ACCESS_DENIED"
            toKey.success shouldBe false
            toKey.errorType shouldBe "ACCESS_DENIED"
            f.namespace.resolve("config").exists() shouldBe false
            f.namespace.resolve("key.txt").exists() shouldBe false
            f.namespace.resolve("copy").exists() shouldBe false
        }

        "the same scope on both sides is refused" {
            val f = fixture()
            f.case.resolve("a.txt").writeText("a")

            val result = f.tool.execute(input("case", "a.txt", "case", "b.txt"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "INVALID_INPUT"
            result.output shouldContain "case-exchange__copyFile"
            f.case.resolve("b.txt").exists() shouldBe false
        }

        "an unknown scope or mode is refused" {
            val f = fixture()
            f.case.resolve("a.txt").writeText("a")

            f.tool.execute(input("project", "a.txt", "namespace", "a.txt"), ctx).errorType shouldBe "INVALID_INPUT"
            f.tool.execute(input("case", "a.txt", "namespace", "a.txt", "rename"), ctx).errorType shouldBe "INVALID_INPUT"
            f.namespace.resolve("a.txt").exists() shouldBe false
        }

        "a path traversal is refused and no output carries the absolute root" {
            val f = fixture()
            f.case.resolve("a.txt").writeText("a")

            val results =
                listOf(
                    f.tool.execute(input("case", "../outside.txt", "namespace", "x.txt"), ctx),
                    f.tool.execute(input("case", "a.txt", "namespace", "../x.txt"), ctx),
                    f.tool.execute(input("case", "missing.txt", "namespace", "x.txt"), ctx),
                )

            results.forEach { result ->
                result.success shouldBe false
                result.output shouldNotContain f.case.parent.toString()
            }
        }
    })
