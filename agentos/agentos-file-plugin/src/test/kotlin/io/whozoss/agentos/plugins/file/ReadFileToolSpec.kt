package io.whozoss.agentos.plugins.file

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import io.whozoss.agentos.plugins.file.tools.ReadFileTool
import io.whozoss.agentos.sdk.tool.ToolContext
import java.nio.file.Files
import java.util.UUID
import kotlin.io.path.createFile
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

class ReadFileToolSpec : StringSpec() {
    private val ctx = ToolContext(UUID.randomUUID(), null, null, emptyList())

    init {
        "reading UTF-8 text file should return content correctly" {
            val tempDir = Files.createTempDirectory("test")
            try {
                val tool = ReadFileTool(tempDir)
                val file = tempDir.resolve("test.txt")
                file.writeText("Hello, World!\nLine 2\nLine 3")

                val result = tool.execute(ReadFileTool.Input("test.txt"), ctx)

                result.success shouldBe true
                result.output shouldBe "1\tHello, World!\n2\tLine 2\n3\tLine 3"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        "reading non-existent file should return error message" {
            val tempDir = Files.createTempDirectory("test")
            try {
                val tool = ReadFileTool(tempDir)

                val result = tool.execute(ReadFileTool.Input("nonexistent.txt"), ctx)

                result.success shouldBe false
                result.output shouldContain "Path does not exist"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        // On APFS the NFC and NFD spellings are the same entry: this only proves the fix on Linux CI.
        "reading a file stored under an NFD name from its NFC spelling should return its content" {
            val tempDir = Files.createTempDirectory("test")
            try {
                tempDir.resolve("e\u0301cran.md").writeText("hello")

                val result = ReadFileTool(tempDir).execute(ReadFileTool.Input("\u00e9cran.md"), ctx)

                result.success shouldBe true
                result.output shouldBe "1\thello"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        "reading empty file should say it is empty" {
            val tempDir = Files.createTempDirectory("test")
            try {
                val tool = ReadFileTool(tempDir)
                tempDir.resolve("empty.txt").createFile()

                val result = tool.execute(ReadFileTool.Input("empty.txt"), ctx)

                result.success shouldBe true
                result.output shouldBe "[empty file]"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        "reading binary file should return binary or unreadable message" {
            val tempDir = Files.createTempDirectory("test")
            try {
                val tool = ReadFileTool(tempDir)
                val file = tempDir.resolve("binary.bin")
                file.writeBytes(byteArrayOf(0x00, 0xFF.toByte(), 0xFE.toByte(), 0x00, 0x01))

                val result = tool.execute(ReadFileTool.Input("binary.bin"), ctx)

                result.success shouldBe true
                result.output shouldBe "[binary or unreadable file]"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        "reading file exceeding 10MB should return error" {
            val tempDir = Files.createTempDirectory("test")
            try {
                val tool = ReadFileTool(tempDir)
                val file = tempDir.resolve("large.txt")
                val largeContent = "x".repeat(11 * 1024 * 1024) // 11 MB
                file.writeText(largeContent)

                val result = tool.execute(ReadFileTool.Input("large.txt"), ctx)

                result.success shouldBe false
                result.output shouldContain "exceeds maximum size"
                result.output shouldContain "10"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        "reading file with unicode content should work" {
            val tempDir = Files.createTempDirectory("test")
            try {
                val tool = ReadFileTool(tempDir)
                val file = tempDir.resolve("unicode.txt")
                file.writeText("Hello \u4e16\u754c \ud83c\udf0d \u00e9moji")

                val result = tool.execute(ReadFileTool.Input("unicode.txt"), ctx)

                result.success shouldBe true
                result.output shouldBe "1\tHello \u4e16\u754c \ud83c\udf0d \u00e9moji"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        "reading file through valid symlink should work" {
            val tempDir = Files.createTempDirectory("test")
            try {
                val tool = ReadFileTool(tempDir)
                val targetFile = tempDir.resolve("target.txt")
                targetFile.writeText("target content")
                val linkFile = tempDir.resolve("link.txt")
                Files.createSymbolicLink(linkFile, targetFile)

                val result = tool.execute(ReadFileTool.Input("link.txt"), ctx)

                result.success shouldBe true
                result.output shouldBe "1\ttarget content"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        "multi-line text file should preserve line breaks" {
            val tempDir = Files.createTempDirectory("test")
            try {
                val tool = ReadFileTool(tempDir)
                val file = tempDir.resolve("multi.txt")
                val content = "Line 1\nLine 2\r\nLine 3\n\nLine 5"
                file.writeText(content)

                val result = tool.execute(ReadFileTool.Input("multi.txt"), ctx)

                result.success shouldBe true
                // Split on \n only: the \r stays at the end of its line, as in the file.
                result.output shouldBe "1\tLine 1\n2\tLine 2\r\n3\tLine 3\n4\t\n5\tLine 5"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        "should reject file exceeding custom readMaxSizeBytes" {
            val tempDir = Files.createTempDirectory("test")
            try {
                // Create ReadFileTool with custom 1 KB limit
                val tool = ReadFileTool(tempDir, readMaxSizeBytes = 1024)
                val file = tempDir.resolve("twoKb.txt")
                val content = "x".repeat(2 * 1024) // 2 KB
                file.writeText(content)

                val result = tool.execute(ReadFileTool.Input("twoKb.txt"), ctx)

                result.success shouldBe false
                result.output shouldContain "exceeds maximum size"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        "should use default readMaxSizeBytes when not specified" {
            val tempDir = Files.createTempDirectory("test")
            try {
                // Default is 10 MB, so a 5 MB file should work
                val tool = ReadFileTool(tempDir)
                val file = tempDir.resolve("fiveMb.txt")
                val content = "x".repeat(5 * 1024 * 1024) // 5 MB
                file.writeText(content)

                val result = tool.execute(ReadFileTool.Input("fiveMb.txt"), ctx)

                result.success shouldBe true
                // One line of 5 MB, alone in its window: kept up to the whole budget, then cut.
                result.output shouldBe
                    "1\t" + "x".repeat(ReadFileTool.MAX_OUTPUT_CHARS) +
                    "…[line truncated, ${5 * 1024 * 1024} characters: startLine=1 startChar=100001 reads on]"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }

        "the text after each line number is the file's line, so the lines give the file back" {
            withFile("a\n  b\r\n\tc\n\nlast") { tool, _ ->
                val output = tool.execute(ReadFileTool.Input("f.txt"), ctx).output
                // split('\n'), not lines(): lines() would also split on the \r.
                output.split('\n').joinToString("\n") { it.substringAfter('\t') } shouldBe "a\n  b\r\n\tc\n\nlast"
            }
        }

        "a final line break does not count as one more line" {
            withFile("a\nb\n") { tool, _ ->
                tool.execute(ReadFileTool.Input("f.txt"), ctx).output shouldBe "1\ta\n2\tb"
            }
        }

        "startLine and lineCount read a window, which a plain line situates without inviting to read on" {
            withFile(numbered(10)) { tool, _ ->
                val result = tool.execute(ReadFileTool.Input("f.txt", startLine = 4, lineCount = 3), ctx)

                result.success shouldBe true
                result.output shouldBe "4\tline 4\n5\tline 5\n6\tline 6\n[lines 4-6 of 10]"
            }
        }

        "a requested window cut by the character budget still gives the next startLine" {
            withFile((1..300).joinToString("\n") { "x".repeat(1000) }) { tool, _ ->
                val output = tool.execute(ReadFileTool.Input("f.txt", lineCount = 200), ctx).output

                output.lines().last() shouldStartWith "[truncated] lines 1-"
            }
        }

        "a window reaching the end of the file has no notice" {
            withFile(numbered(10)) { tool, _ ->
                tool.execute(ReadFileTool.Input("f.txt", startLine = 9, lineCount = 50), ctx).output shouldBe
                    "9\tline 9\n10\tline 10"
            }
        }

        "a call returns at most MAX_LINES lines, the next call continues where it stopped" {
            withFile(numbered(ReadFileTool.MAX_LINES + 500)) { tool, _ ->
                val first = tool.execute(ReadFileTool.Input("f.txt"), ctx).output.lines()
                first shouldHaveSize ReadFileTool.MAX_LINES + 1
                first.last() shouldBe
                    "[truncated] lines 1-${ReadFileTool.MAX_LINES} of ${ReadFileTool.MAX_LINES + 500} shown; " +
                    "call again with startLine=${ReadFileTool.MAX_LINES + 1} to continue."

                // A larger lineCount is held to the same cap.
                tool.execute(ReadFileTool.Input("f.txt", lineCount = 10_000), ctx).output.lines() shouldHaveSize
                    ReadFileTool.MAX_LINES + 1

                val next = tool.execute(ReadFileTool.Input("f.txt", startLine = ReadFileTool.MAX_LINES + 1), ctx).output
                next.lines().first() shouldBe "${ReadFileTool.MAX_LINES + 1}\tline ${ReadFileTool.MAX_LINES + 1}"
                next.lines().last() shouldBe "${ReadFileTool.MAX_LINES + 500}\tline ${ReadFileTool.MAX_LINES + 500}"
            }
        }

        "a call stops before MAX_OUTPUT_CHARS, on a whole line" {
            withFile((1..300).joinToString("\n") { "x".repeat(1000) }) { tool, _ ->
                val output = tool.execute(ReadFileTool.Input("f.txt"), ctx).output
                val notice = output.lines().last()
                val shown = output.removeSuffix("\n$notice")

                shown.length shouldBeLessThanOrEqual ReadFileTool.MAX_OUTPUT_CHARS
                shown.lines().forEach { it.substringAfter('\t') shouldBe "x".repeat(1000) }
                val lastShown = shown.lines().size
                notice shouldBe
                    "[truncated] lines 1-$lastShown of 300 shown; " +
                    "call again with startLine=${lastShown + 1} to continue."
            }
        }

        "among several lines, a long one is cut without splitting a character, and says how to read it whole" {
            val emoji = "\ud83c\udf0d"
            val long = "x".repeat(ReadFileTool.MAX_LINE_CHARS - 1) + emoji + "tail"
            withFile("short\n$long") { tool, _ ->
                tool.execute(ReadFileTool.Input("f.txt"), ctx).output shouldBe
                    "1\tshort\n2\t" + "x".repeat(ReadFileTool.MAX_LINE_CHARS - 1) +
                    "…[line truncated, ${long.length} characters: startLine=2 lineCount=1 reads it whole]"

                tool.execute(ReadFileTool.Input("f.txt", startLine = 2, lineCount = 1), ctx).output shouldBe "2\t$long"
            }
        }

        "a one-line file longer than MAX_LINE_CHARS is read whole" {
            val json = """{"items":[""" + (1..2000).joinToString(",") { """{"id":$it}""" } + "]}"
            withFile(json) { tool, _ ->
                tool.execute(ReadFileTool.Input("f.txt"), ctx).output shouldBe "1\t$json"
            }
        }

        "a startLine past the end of the file is refused with the number of lines" {
            withFile(numbered(3)) { tool, _ ->
                val result = tool.execute(ReadFileTool.Input("f.txt", startLine = 4), ctx)

                result.success shouldBe false
                result.errorType shouldBe "INVALID_INPUT"
                result.output shouldBe "startLine 4 out of range: f.txt has 3 line(s)."
            }
        }

        "a startLine or lineCount under 1 is refused" {
            withFile(numbered(3)) { tool, _ ->
                tool.execute(ReadFileTool.Input("f.txt", startLine = 0), ctx).errorType shouldBe "INVALID_INPUT"
                tool.execute(ReadFileTool.Input("f.txt", lineCount = 0), ctx).errorType shouldBe "INVALID_INPUT"
            }
        }

        "the JSON input names startLine and lineCount as the schema does" {
            withFile(numbered(5)) { tool, _ ->
                tool.executeWithJson("""{"filePath": "f.txt", "startLine": 2, "lineCount": 1}""", ctx).output shouldBe
                    "2\tline 2\n[lines 2-2 of 5]"
            }
        }
        "startChar reads a line past the call budget in parts, which give the line back" {
            // Distinct characters, so that a part read from the wrong place would not match.
            val line = (0 until 250_000).joinToString("") { ('a' + it % 26).toString() }
            withFile("$line\nnext") { tool, _ ->
                val first = tool.execute(ReadFileTool.Input("f.txt", lineCount = 1), ctx).output
                // The window of one line out of two ends with the plain line that situates it.
                first shouldBe "1\t" + line.take(100_000) +
                    "…[line truncated, 250000 characters: startLine=1 startChar=100001 reads on]\n[lines 1-1 of 2]"

                val second = tool.execute(ReadFileTool.Input("f.txt", startChar = 100_001), ctx).output
                second shouldBe "1\t…" + line.substring(100_000, 200_000) +
                    "…[line truncated, 250000 characters: startLine=1 startChar=200001 reads on]"

                val last = tool.execute(ReadFileTool.Input("f.txt", startLine = 1, startChar = 200_001), ctx).output
                last shouldBe "1\t…" + line.substring(200_000)
            }
        }

        "among several lines, a line past the call budget says it reads in parts" {
            val line = "y".repeat(150_000)
            withFile("short\n$line") { tool, _ ->
                tool.execute(ReadFileTool.Input("f.txt"), ctx).output.lines()[1] shouldBe
                    "2\t" + "y".repeat(ReadFileTool.MAX_LINE_CHARS) +
                    "…[line truncated, 150000 characters: startLine=2 lineCount=1 reads it in parts]"
            }
        }

        "startChar is refused under 1, past the end of its line, or with several lines" {
            withFile("abc\ndef") { tool, _ ->
                tool.execute(ReadFileTool.Input("f.txt", startChar = 0), ctx).errorType shouldBe "INVALID_INPUT"
                tool.execute(ReadFileTool.Input("f.txt", startChar = 4), ctx).output shouldBe
                    "startChar 4 past the end of line 1 of f.txt (3 characters)."
                tool.execute(ReadFileTool.Input("f.txt", lineCount = 2, startChar = 2), ctx).errorType shouldBe
                    "INVALID_INPUT"
                tool.execute(ReadFileTool.Input("f.txt", startLine = 2, startChar = 2), ctx).output shouldBe "2\t…ef"
            }
        }
        "startChar 1 reads an empty line, and an empty file" {
            withFile("a\n\nc") { tool, _ ->
                tool.execute(ReadFileTool.Input("f.txt", startLine = 2, startChar = 1), ctx).output shouldBe "2\t"
            }
            withFile("") { tool, _ ->
                tool.execute(ReadFileTool.Input("f.txt", startChar = 1), ctx).output shouldBe "[empty file]"
            }
        }

        "a byte order mark is left out of the first line" {
            withFile("\uFEFFabc\ndef") { tool, _ ->
                tool.execute(ReadFileTool.Input("f.txt"), ctx).output shouldBe "1\tabc\n2\tdef"
                tool.execute(ReadFileTool.Input("f.txt", startChar = 2), ctx).output shouldBe "1\t…bc"
            }
        }
    }

    private fun numbered(count: Int): String = (1..count).joinToString("\n") { "line $it" }

    private suspend fun withFile(
        content: String,
        block: suspend (ReadFileTool, java.nio.file.Path) -> Unit,
    ) {
        val tempDir = Files.createTempDirectory("test")
        try {
            tempDir.resolve("f.txt").writeText(content)
            block(ReadFileTool(tempDir), tempDir)
        } finally {
            tempDir.toFile().deleteRecursively()
        }
    }
}
