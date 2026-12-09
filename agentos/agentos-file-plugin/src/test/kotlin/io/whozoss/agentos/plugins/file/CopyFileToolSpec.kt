package io.whozoss.agentos.plugins.file.tools

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.whozoss.agentos.sdk.tool.ToolContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText

class CopyFileToolSpec : StringSpec() {
    private lateinit var tempDir: Path
    private val ctx = ToolContext(UUID.randomUUID(), null, null, emptyList())

    // Not valid UTF-8 on purpose: a text round trip would corrupt it.
    private val binary =
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00, 0xFF.toByte(), 0xC3.toByte(), 0x28, 0x00, 0x7F, 0xFE.toByte())

    init {
        beforeEach {
            tempDir = Files.createTempDirectory("test")
        }

        afterEach {
            tempDir.toFile().deleteRecursively()
        }

        "copy preserves binary content byte for byte and keeps the source" {
            tempDir.resolve("logo.png").toFile().writeBytes(binary)

            val result = CopyFileTool(tempDir).execute(CopyFileTool.Input("logo.png", "copy.png"), ctx)

            result.success shouldBe true
            result.output shouldContain "File copied successfully"
            result.output shouldContain "${binary.size} bytes"
            tempDir.resolve("copy.png").toFile().readBytes().contentEquals(binary) shouldBe true
            tempDir.resolve("logo.png").toFile().readBytes().contentEquals(binary) shouldBe true
        }

        "copy creates destination parent directories" {
            tempDir.resolve("logo.png").toFile().writeBytes(binary)

            val result = CopyFileTool(tempDir).execute(CopyFileTool.Input("logo.png", "a/b/logo.png"), ctx)

            result.success shouldBe true
            tempDir.resolve("a/b/logo.png").toFile().readBytes().contentEquals(binary) shouldBe true
        }

        "copy to an existing destination is refused and changes nothing" {
            tempDir.resolve("source.txt").writeText("source")
            tempDir.resolve("dest.txt").writeText("dest")

            val result = CopyFileTool(tempDir).execute(CopyFileTool.Input("source.txt", "dest.txt"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "DESTINATION_EXISTS"
            result.output shouldContain "Destination already exists"
            tempDir.resolve("source.txt").readText() shouldBe "source"
            tempDir.resolve("dest.txt").readText() shouldBe "dest"
        }

        "copy of a missing source is an error" {
            val result = CopyFileTool(tempDir).execute(CopyFileTool.Input("missing.png", "dest.png"), ctx)

            result.success shouldBe false
            result.output shouldContain "Path does not exist"
            tempDir.resolve("dest.png").exists() shouldBe false
        }

        "copy of a directory is an error" {
            Files.createDirectory(tempDir.resolve("folder"))

            val result = CopyFileTool(tempDir).execute(CopyFileTool.Input("folder", "folder2"), ctx)

            result.success shouldBe false
            result.errorType shouldBe "INVALID_INPUT"
            result.output shouldContain "Only files can be copied"
            tempDir.resolve("folder2").exists() shouldBe false
        }

        "path traversal in the source or the destination is an error" {
            tempDir.resolve("source.txt").writeText("source")
            val tool = CopyFileTool(tempDir)

            val fromOutside = tool.execute(CopyFileTool.Input("../outside.txt", "dest.txt"), ctx)
            val toOutside = tool.execute(CopyFileTool.Input("source.txt", "../dest.txt"), ctx)

            fromOutside.success shouldBe false
            fromOutside.output shouldContain "path traversal not allowed"
            toOutside.success shouldBe false
            toOutside.output shouldContain "path traversal not allowed"
        }

        "a protected path is refused on either side" {
            tempDir.resolve("secret.key").writeText("secret")
            tempDir.resolve("plain.txt").writeText("plain")
            val tool = CopyFileTool(tempDir)

            val fromProtected = tool.execute(CopyFileTool.Input("secret.key", "public.txt"), ctx)
            val toProtected = tool.execute(CopyFileTool.Input("plain.txt", "copy.key"), ctx)

            fromProtected.success shouldBe false
            fromProtected.output shouldContain "Access denied"
            toProtected.success shouldBe false
            toProtected.output shouldContain "Access denied"
            tempDir.resolve("public.txt").exists() shouldBe false
            tempDir.resolve("copy.key").exists() shouldBe false
        }

        "the tool is named after its configuration" {
            CopyFileTool(tempDir, "case-exchange").name shouldBe "case-exchange__copyFile"
            CopyFileTool(tempDir).name shouldBe "FILES__copyFile"
        }
    }
}
