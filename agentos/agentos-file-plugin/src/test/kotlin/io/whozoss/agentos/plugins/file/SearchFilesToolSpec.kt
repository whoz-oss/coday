package io.whozoss.agentos.plugins.file

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.whozoss.agentos.plugins.file.tools.SearchFilesTool
import io.whozoss.agentos.sdk.tool.ToolContext
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText

class SearchFilesToolSpec : StringSpec() {
    private lateinit var tempDir: Path
    private val ctx = ToolContext(UUID.randomUUID(), null, null, emptyList())

    init {
        beforeEach {
            tempDir = Files.createTempDirectory("test")
        }

        afterEach {
            tempDir.toFile().deleteRecursively()
        }

        "search by fileName should find matching files" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("config.json").writeText("{}")
            tempDir.resolve("user-config.yaml").writeText("key: value")
            tempDir.resolve("other.txt").writeText("text")

            val result = tool.execute(SearchFilesTool.Input(fileName = "config"), ctx)

            result.success shouldBe true
            result.output shouldContain "config.json"
            result.output shouldContain "user-config.yaml"
            result.output shouldNotContain "other.txt"
        }

        "search by NFC fileName should find a file stored under an NFD name" {
            val tool = SearchFilesTool(tempDir)
            val nfdName = "Capture d\u2019e\u0301cran 2026-12-11 a\u0300 14.47.48.png"
            tempDir.resolve(nfdName).writeText("screenshot")
            tempDir.resolve("other.txt").writeText("text")

            val result = tool.execute(SearchFilesTool.Input(fileName = "\u00E9cran"), ctx)

            result.success shouldBe true
            result.output shouldContain nfdName
            result.output shouldNotContain "other.txt"
        }

        "search by NFC fileName combined with fileContent should find a file stored under an NFD name" {
            val tool = SearchFilesTool(tempDir)
            val nfdName = "Capture d\u2019e\u0301cran.txt"
            tempDir.resolve(nfdName).writeText("needle in a haystack")
            tempDir.resolve("other.txt").writeText("needle elsewhere")

            val result = tool.execute(SearchFilesTool.Input(fileName = "\u00E9cran", fileContent = "needle"), ctx)

            result.success shouldBe true
            result.output shouldContain nfdName
            result.output shouldNotContain "other.txt"
        }

        "search by fileName with a regular space should find a file named with a narrow no-break space" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("shot 14.47\u202FPM.txt").writeText("x")

            val result = tool.execute(SearchFilesTool.Input(fileName = "14.47 PM"), ctx)

            result.success shouldBe true
            result.output shouldContain "shot 14.47\u202FPM.txt"
        }

        "search by fileContent should find matching files" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("file1.txt").writeText("Hello world")
            tempDir.resolve("file2.txt").writeText("Goodbye world")
            tempDir.resolve("file3.txt").writeText("Nothing here")

            val result = tool.execute(SearchFilesTool.Input(fileContent = "world"), ctx)

            result.success shouldBe true
            result.output shouldContain "file1.txt"
            result.output shouldContain "file2.txt"
            result.output shouldNotContain "file3.txt"
        }

        "search combined fileName and fileContent should return intersection" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("config.json").writeText("\"{\"enabled\": true}\"")
            tempDir.resolve("config.yaml").writeText("disabled: false")
            tempDir.resolve("settings.json").writeText("\"{\"enabled\": false}\"")

            val result = tool.execute(SearchFilesTool.Input(fileName = "config", fileContent = "enabled"), ctx)

            result.success shouldBe true
            result.output shouldContain "config.json"
            result.output shouldNotContain "config.yaml"
            result.output shouldNotContain "settings.json"
        }

        "no matching files should return no matching files found" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("file.txt").writeText("content")

            val result = tool.execute(SearchFilesTool.Input(fileName = "nonexistent"), ctx)

            result.success shouldBe true
            result.output shouldBe "No matching files found."
        }

        "smart return - small total size should return content with headers" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("small1.txt").writeText("Content 1")
            tempDir.resolve("small2.txt").writeText("Content 2")

            val result = tool.execute(SearchFilesTool.Input(fileName = "small"), ctx)

            result.success shouldBe true
            result.output shouldContain "=== small1.txt ==="
            result.output shouldContain "Content 1"
            result.output shouldContain "=== small2.txt ==="
            result.output shouldContain "Content 2"
        }

        "smart return - large total size should return paths only" {
            val tool = SearchFilesTool(tempDir)
            val largeContent = "x".repeat(150 * 1024) // 150 KB
            tempDir.resolve("large1.txt").writeText(largeContent)
            tempDir.resolve("large2.txt").writeText(largeContent)

            val result = tool.execute(SearchFilesTool.Input(fileName = "large"), ctx)

            result.success shouldBe true
            result.output shouldContain "large1.txt"
            result.output shouldContain "large2.txt"
            result.output shouldNotContain "==="
            result.output shouldNotContain "xxx"
        }

        "fileTypes filter should restrict by extension" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("file1.ts").writeText("typescript")
            tempDir.resolve("file2.json").writeText("{\"name\": \"test\"}")
            tempDir.resolve("file3.txt").writeText("text")

            val result = tool.execute(SearchFilesTool.Input(fileContent = "e", fileTypes = listOf("ts", "json")), ctx)

            result.success shouldBe true
            result.output shouldContain "file1.ts"
            result.output shouldContain "file2.json"
            result.output shouldNotContain "file3.txt"
        }

        "neither fileName nor fileContent should error" {
            val tool = SearchFilesTool(tempDir)

            val result = tool.execute(SearchFilesTool.Input(), ctx)

            result.success shouldBe false
            result.errorType shouldBe "INVALID_INPUT"
            result.output shouldContain "At least one of fileName or fileContent must be provided"
        }

        "search in subdirectory using path parameter" {
            val tool = SearchFilesTool(tempDir)
            Files.createDirectories(tempDir.resolve("subdir"))
            tempDir.resolve("subdir/file1.txt").writeText("content")
            tempDir.resolve("file2.txt").writeText("content")

            val result = tool.execute(SearchFilesTool.Input(fileName = "file", path = "subdir"), ctx)

            result.success shouldBe true
            result.output shouldContain "subdir/file1.txt"
            result.output shouldNotContain "file2.txt"
        }

        "binary files in content search should be skipped or marked unreadable" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("text.txt").writeText("searchable")
            tempDir.resolve("binary.bin").writeBytes(byteArrayOf(0x00, 0xFF.toByte()))

            val result = tool.execute(SearchFilesTool.Input(fileContent = "searchable"), ctx)

            result.success shouldBe true
            result.output shouldContain "text.txt"
            result.output shouldNotContain "binary.bin"
        }

        "nested directory search should work" {
            val tool = SearchFilesTool(tempDir)
            Files.createDirectories(tempDir.resolve("a/b/c"))
            tempDir.resolve("a/b/c/deep.txt").writeText("nested content")

            val result = tool.execute(SearchFilesTool.Input(fileName = "deep"), ctx)

            result.success shouldBe true
            result.output shouldContain "a/b/c/deep.txt"
        }

        "case insensitive fileName search" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("CONFIG.json").writeText("{}")
            tempDir.resolve("config.yaml").writeText("key: value")

            val result = tool.execute(SearchFilesTool.Input(fileName = "config"), ctx)

            result.success shouldBe true
            result.output shouldContain "CONFIG.json"
            result.output shouldContain "config.yaml"
        }

        "case insensitive fileContent search" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("file.txt").writeText("HELLO world")

            val result = tool.execute(SearchFilesTool.Input(fileContent = "hello"), ctx)

            result.success shouldBe true
            result.output shouldContain "file.txt"
        }

        "pattern starting with - should fallback to NIO" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("file1.txt").writeText("-flag content")
            tempDir.resolve("file2.txt").writeText("normal content")

            val result = tool.execute(SearchFilesTool.Input(fileContent = "-flag"), ctx)

            result.success shouldBe true
            result.output shouldContain "file1.txt"
            result.output shouldNotContain "file2.txt"
        }

        "pattern with null byte should fallback to NIO" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("file1.txt").writeText("normal content")

            val result = tool.execute(SearchFilesTool.Input(fileContent = "test\u0000injection"), ctx)

            result.success shouldBe true
            result.output shouldBe "No matching files found."
        }

        "pattern exceeding 1000 chars should fallback to NIO" {
            val tool = SearchFilesTool(tempDir)
            val longPattern = "a".repeat(1001)
            tempDir.resolve("file1.txt").writeText(longPattern)

            val result = tool.execute(SearchFilesTool.Input(fileContent = longPattern), ctx)

            result.success shouldBe true
            result.output shouldContain "file1.txt"
        }

        "paths in results should not expose root directory" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("secret.txt").writeText("some content")

            val result = tool.execute(SearchFilesTool.Input(fileName = "secret"), ctx)

            result.success shouldBe true
            // Result should be a relative path, not an absolute path containing the temp dir
            result.output shouldNotContain tempDir.toString()
            result.output shouldContain "secret.txt"
        }

        "ripgrep --iglob should match fileName case-insensitively with fileContent" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("TestFile.txt").writeText("searchable content")
            tempDir.resolve("testfile.md").writeText("searchable content")
            tempDir.resolve("TESTFILE.json").writeText("searchable content")

            val result = tool.execute(SearchFilesTool.Input(fileName = "testfile", fileContent = "searchable"), ctx)

            result.success shouldBe true
            // All three files should match regardless of case
            result.output shouldContain "TestFile.txt"
            result.output shouldContain "testfile.md"
            result.output shouldContain "TESTFILE.json"
        }

        "search should not expose denied files like .env" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve(".env").writeText("SECRET_KEY=supersecret")
            tempDir.resolve("config.env").writeText("PUBLIC_CONFIG=ok")

            // Search for .ENV (uppercase) should not return .env contents
            val result = tool.execute(SearchFilesTool.Input(fileName = ".ENV"), ctx)

            result.success shouldBe true
            // .env file should be filtered out due to deny pattern
            result.output shouldNotContain "SECRET_KEY"
            result.output shouldNotContain "supersecret"
            val lines = result.output.split("\n")
            lines.none { it.trim() == ".env" || it.contains("=== .env ===") } shouldBe true

            // config.env should be allowed
            result.output shouldContain "config.env"
        }

        "name and content searches exclude denied parents and symlink targets but retain normal files" {
            val tool = SearchFilesTool(tempDir, denyPatterns = SensitiveFilePatterns.DEFAULT_PATTERNS + ".git")
            Files.createDirectories(tempDir.resolve("nested/.git"))
            tempDir.resolve("nested/.git/config").writeText("-search private metadata")
            tempDir.resolve("config.txt").writeText("-search public data")
            Files.createSymbolicLink(tempDir.resolve("config-link"), tempDir.resolve("nested/.git/config"))
            val outside = Files.createTempFile("outside-config", ".txt")
            try {
                outside.writeText("-search outside content")
                Files.createSymbolicLink(tempDir.resolve("config-outside"), outside)
                for (input in listOf(
                    SearchFilesTool.Input(fileName = "config"),
                    SearchFilesTool.Input(fileContent = "search"),
                    // Leading '-' forces the NIO fallback, so both search implementations are covered.
                    SearchFilesTool.Input(fileContent = "-search"),
                )) {
                    val result = tool.execute(input, ctx)
                    result.success shouldBe true
                    result.output shouldContain "config.txt"
                    result.output shouldContain "public data"
                    result.output shouldNotContain "private metadata"
                    result.output shouldNotContain ".git"
                    result.output shouldNotContain "config-link"
                    result.output shouldNotContain "config-outside"
                    result.output shouldNotContain "outside content"
                }
            } finally {
                Files.deleteIfExists(outside)
            }
        }

        "searching inside a permitted subdirectory uses the same boundary and relative result paths" {
            val tool = SearchFilesTool(tempDir, denyPatterns = listOf(".git"))
            Files.createDirectories(tempDir.resolve("src/nested/.git"))
            tempDir.resolve("src/nested/.git/config").writeText("private metadata")
            tempDir.resolve("src/config.txt").writeText("public config")

            val result = tool.execute(SearchFilesTool.Input(path = "src", fileName = "config"), ctx)

            result.success shouldBe true
            result.output shouldContain "src/config.txt"
            result.output shouldNotContain "private metadata"
        }

        "should deny extra patterns passed via constructor" {
            // Construct SearchFilesTool with custom denyPatterns
            val customDenyPatterns = SensitiveFilePatterns.DEFAULT_PATTERNS + listOf("*.custom")
            val tool = SearchFilesTool(tempDir, denyPatterns = customDenyPatterns)

            tempDir.resolve("allowed.txt").writeText("public data")
            tempDir.resolve("secret.custom").writeText("secret data")

            val result = tool.execute(SearchFilesTool.Input(fileContent = "data"), ctx)

            result.success shouldBe true
            // *.custom file should be filtered out
            result.output shouldNotContain "secret.custom"
            // allowed.txt should appear
            result.output shouldContain "allowed.txt"
        }
    }
}
