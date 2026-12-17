package io.whozoss.agentos.plugins.file

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.whozoss.agentos.plugins.file.tools.ReadFileTool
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

    /**
     * Registers [test] twice: against ripgrep and against the NIO search, which must give the same output. The
     * ripgrep one is reported as ignored where ripgrep is not installed, rather than silently running NIO again.
     */
    private fun bothSearches(
        name: String,
        test: suspend (SearchFilesTool) -> Unit,
    ) {
        "$name (ripgrep)".config(enabled = RIPGREP_INSTALLED) { test(SearchFilesTool(tempDir, ripgrep = "rg")) }
        "$name (NIO)" { test(SearchFilesTool(tempDir, ripgrep = null)) }
    }

    private companion object {
        val RIPGREP_INSTALLED: Boolean =
            runCatching { ProcessBuilder("rg", "--version").start().waitFor() == 0 }.getOrDefault(false)
    }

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

        "a name search returns the matching paths, sorted, without their content" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("small2.txt").writeText("Content 2")
            tempDir.resolve("small1.txt").writeText("Content 1")

            val result = tool.execute(SearchFilesTool.Input(fileName = "small"), ctx)

            result.success shouldBe true
            result.output shouldBe "small1.txt\nsmall2.txt"
        }

        // On APFS the NFC and NFD spellings are the same entry: the NFD tests only prove the fix on Linux CI.
        "a name search finds a file stored under an NFD name from its NFC spelling and lists the real name" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("Capture d\u2019e\u0301cran.png").writeText("x")
            tempDir.resolve("other.png").writeText("x")

            val result = tool.execute(SearchFilesTool.Input(fileName = "\u00e9cran"), ctx)

            result.success shouldBe true
            result.output shouldBe "Capture d\u2019e\u0301cran.png"
        }

        "a glob finds a file stored under an NFD name from its NFC spelling" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("Capture d\u2019e\u0301cran.png").writeText("x")
            tempDir.resolve("other.png").writeText("x")

            val result = tool.execute(SearchFilesTool.Input(fileName = "*\u00e9cran*.png"), ctx)

            result.success shouldBe true
            result.output shouldBe "Capture d\u2019e\u0301cran.png"
        }

        "a name search with a regular space finds a name holding a narrow no-break space" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("Capture 14.47.48.png".replace(' ', '\u202F')).writeText("x")

            val result = tool.execute(SearchFilesTool.Input(fileName = "Capture 14"), ctx)

            result.success shouldBe true
            result.output shouldBe "Capture\u202F14.47.48.png"
        }

        "a name search past 200 paths shows the first ones and gives the total" {
            val tool = SearchFilesTool(tempDir)
            (1..250).forEach { tempDir.resolve("item-%03d.txt".format(it)).writeText("x") }

            val result = tool.execute(SearchFilesTool.Input(fileName = "item"), ctx)

            result.success shouldBe true
            val lines = result.output.lines()
            lines.take(SearchFilesTool.MAX_PATHS) shouldBe
                (1..SearchFilesTool.MAX_PATHS).map { "item-%03d.txt".format(it) }
            lines.last() shouldStartWith
                "[truncated] 250 matching files; 1-200 are shown, call again with offset=200 for the next ones"

            tool.execute(SearchFilesTool.Input(fileName = "item", offset = 200), ctx).output.lines() shouldBe
                (201..250).map { "item-%03d.txt".format(it) } + "[paths 201-250 of 250]"
        }

        bothSearches("a content search returns each matching line as path:line:text, sorted by path then line") {
            Files.createDirectories(tempDir.resolve("src/a"))
            tempDir.resolve("src/a/Second.kt").writeText("val x = 1\nfun target() = x\n")
            tempDir.resolve("src/First.kt").writeText("// TARGET here\nval y = 2\n    target(y)\n")
            tempDir.resolve("src/Other.kt").writeText("nothing\n")

            val result = it.execute(SearchFilesTool.Input(fileContent = "target"), ctx)

            result.success shouldBe true
            result.output shouldBe
                "src/First.kt:1:// TARGET here\n" +
                "src/First.kt:3:    target(y)\n" +
                "src/a/Second.kt:2:fun target() = x"
        }

        bothSearches("a content search past 100 lines shows the first ones and lists the files not shown") {
            listOf("a.txt", "b.txt", "c.txt").forEach { name ->
                tempDir.resolve(name).writeText((1..50).joinToString("\n") { "match $it" })
            }

            val result = it.execute(SearchFilesTool.Input(fileContent = "match"), ctx)

            result.success shouldBe true
            val lines = result.output.lines()
            lines.first() shouldBe "a.txt:1:match 1"
            lines[SearchFilesTool.MAX_MATCHES - 1] shouldBe "b.txt:50:match 50"
            lines.drop(SearchFilesTool.MAX_MATCHES) shouldBe
                listOf(
                    "[truncated] 150 matching lines in 3 files; 1-100 are shown, call again with offset=100 for the " +
                        "next ones. Files with lines after these:",
                    "c.txt: 50 lines",
                    "Or narrow the search with path, fileTypes, fileName or a more specific fileContent.",
                )
        }

        bothSearches("offset shows the matching lines after the first ones, and a plain line ends the last page") {
            listOf("a.txt", "b.txt", "c.txt").forEach { name ->
                tempDir.resolve(name).writeText((1..50).joinToString("\n") { "match $it" })
            }

            val result = it.execute(SearchFilesTool.Input(fileContent = "match", offset = 100), ctx)

            result.output.lines() shouldBe
                (1..50).map { n -> "c.txt:$n:match $n" } + "[lines 101-150 of 150 matching lines]"
            it.execute(SearchFilesTool.Input(fileContent = "match", offset = 150), ctx).output shouldBe
                "No matching lines past offset 150 (150 matching lines in 3 files)."
        }

        bothSearches("offset pages inside a file with more matches than one page") {
            tempDir.resolve("big.kt").writeText((1..250).joinToString("\n") { "hit $it" })

            val lines = it.execute(SearchFilesTool.Input(fileContent = "hit", offset = 100), ctx).output.lines()

            lines.take(SearchFilesTool.MAX_MATCHES) shouldBe (101..200).map { n -> "big.kt:$n:hit $n" }
            lines[SearchFilesTool.MAX_MATCHES] shouldStartWith
                "[truncated] 250 matching lines in 1 files; 101-200 are shown"
            lines[SearchFilesTool.MAX_MATCHES + 1] shouldBe "big.kt: 50 more lines"
        }

        "a negative offset is refused" {
            val result = SearchFilesTool(tempDir).execute(SearchFilesTool.Input(fileContent = "x", offset = -1), ctx)

            result.success shouldBe false
            result.errorType shouldBe "INVALID_INPUT"
        }

        bothSearches("one file with many matches does not hide the others") {
            Files.createDirectories(tempDir.resolve("a"))
            tempDir.resolve("a/Generated.kt").writeText((1..150).joinToString("\n") { "logger.warn($it)" })
            tempDir.resolve("b.kt").writeText("logger.warn(b)\n")
            tempDir.resolve("c.kt").writeText("x\nlogger.warn(c)\nlogger.warn(c2)\n")

            val result = it.execute(SearchFilesTool.Input(fileContent = "logger.warn"), ctx)

            val lines = result.output.lines()
            // Paths sort directory by directory, as ripgrep does: "a/Generated.kt" comes before "b.kt".
            lines.take(SearchFilesTool.MAX_MATCHES).all { it.startsWith("a/Generated.kt:") } shouldBe true
            lines.drop(SearchFilesTool.MAX_MATCHES) shouldBe
                listOf(
                    "[truncated] 153 matching lines in 3 files; 1-100 are shown, call again with offset=100 for the " +
                        "next ones. Files with lines after these:",
                    "a/Generated.kt: 50 more lines",
                    "b.kt: 1 line",
                    "c.kt: 2 lines",
                    "Or narrow the search with path, fileTypes, fileName or a more specific fileContent.",
                )
        }

        bothSearches("a long matching line is cut around the match, a line break of a CRLF file is left out") {
            val start = "needle" + "y".repeat(5000)
            val far = "z".repeat(600) + "NEEDLE" + "w".repeat(600)
            tempDir.resolve("min.js").writeText("$start\r\nneedle again\r\n$far\r\n")

            val result = it.execute(SearchFilesTool.Input(fileContent = "needle"), ctx)

            result.success shouldBe true
            val lines = result.output.lines()
            lines[0] shouldBe "min.js:1:" + start.take(SearchFilesTool.MAX_MATCH_LINE_CHARS) + "…" +
                " [line of 5006 characters, match at character 1]"
            lines[1] shouldBe "min.js:2:needle again"
            // The excerpt starts 100 characters before the match.
            lines[2] shouldBe "min.js:3:…" + far.substring(500, 500 + SearchFilesTool.MAX_MATCH_LINE_CHARS) + "…" +
                " [line of 1206 characters, match at character 601]"
        }

        bothSearches("a match past the part of a giant line ripgrep prints is still shown, with its position") {
            // ripgrep prints the first 10000 columns of a line: the match at 20001 is past them.
            val line = "x".repeat(20_000) + "NEEDLE" + "y".repeat(1_000)
            tempDir.resolve("bundle.js").writeText("first\n$line\n")

            it.execute(SearchFilesTool.Input(fileContent = "needle"), ctx).output shouldBe
                "bundle.js:2:…" + line.substring(19_900, 19_900 + SearchFilesTool.MAX_MATCH_LINE_CHARS) + "…" +
                " [line of 21006 characters, match at character 20001]"
        }

        bothSearches("a lone carriage return does not cut a matching line") {
            tempDir.resolve("cr.txt").writeText("a needle\rtail more\n")

            it.execute(SearchFilesTool.Input(fileContent = "needle"), ctx).output shouldBe
                "cr.txt:1:a needle\rtail more"
        }

        bothSearches("a colon in a file name does not shift the line number") {
            tempDir.resolve("a:12:b.txt").writeText("first\nthe needle\n")

            it.execute(SearchFilesTool.Input(fileContent = "needle"), ctx).output shouldBe "a:12:b.txt:2:the needle"
        }

        bothSearches("with fileName and fileTypes, only the files matching both are searched") {
            tempDir.resolve("test-a.ts").writeText("needle")
            tempDir.resolve("other.ts").writeText("needle")
            tempDir.resolve("test-b.md").writeText("needle")

            val input = SearchFilesTool.Input(fileName = "test", fileTypes = listOf("ts"), fileContent = "needle")
            val result = it.execute(input, ctx)

            result.output shouldBe "test-a.ts:1:needle"
        }

        bothSearches("a content search leaves out hidden files and directories and node_modules") {
            Files.createDirectories(tempDir.resolve(".angular/cache"))
            Files.createDirectories(tempDir.resolve("node_modules/lib"))
            Files.createDirectories(tempDir.resolve("src"))
            tempDir.resolve(".angular/cache/chunk.js").writeText("UserService")
            tempDir.resolve("node_modules/lib/index.js").writeText("UserService")
            tempDir.resolve(".hidden.ts").writeText("UserService")
            tempDir.resolve("src/user.service.ts").writeText("export class UserService {}")

            it.execute(SearchFilesTool.Input(fileContent = "UserService"), ctx).output shouldBe
                "src/user.service.ts:1:export class UserService {}"
        }

        bothSearches("a name or type filter does not bring back hidden files or node_modules") {
            Files.createDirectories(tempDir.resolve("node_modules/x"))
            Files.createDirectories(tempDir.resolve("src"))
            tempDir.resolve("node_modules/x/module.js").writeText("imports")
            tempDir.resolve(".hidden-module.js").writeText("imports")
            tempDir.resolve("src/app.module.ts").writeText("imports")
            tempDir.resolve("src/main.js").writeText("imports")

            it.execute(SearchFilesTool.Input(fileName = "module", fileContent = "imports"), ctx).output shouldBe
                "src/app.module.ts:1:imports"
            it.execute(SearchFilesTool.Input(fileTypes = listOf("js"), fileContent = "imports"), ctx).output shouldBe
                "src/main.js:1:imports"
        }

        "with ripgrep, a name filter does not bring back git-ignored files".config(enabled = RIPGREP_INSTALLED) {
            Files.createDirectories(tempDir.resolve(".git"))
            Files.createDirectories(tempDir.resolve("dist"))
            Files.createDirectories(tempDir.resolve("src"))
            tempDir.resolve(".gitignore").writeText("dist/\n")
            tempDir.resolve("dist/app.module.js").writeText("imports")
            tempDir.resolve("src/app.module.ts").writeText("imports")

            val input = SearchFilesTool.Input(fileName = "module", fileContent = "imports")
            SearchFilesTool(tempDir).execute(input, ctx).output shouldBe "src/app.module.ts:1:imports"
        }

        "a user's ripgrep configuration does not change the output".config(enabled = RIPGREP_INSTALLED) {
            tempDir.resolve("a.txt").writeText("first\nthe needle\n")
            val config = Files.createTempFile("ripgrep", ".config")
            val wrapper = Files.createTempFile("rg-with-config", ".sh")
            try {
                config.writeText("--column\n--hidden\n")
                wrapper.writeText("#!/bin/sh\nRIPGREP_CONFIG_PATH='$config' exec rg \"$@\"\n")
                wrapper.toFile().setExecutable(true)
                tempDir.resolve(".hidden.txt").writeText("needle")

                SearchFilesTool(tempDir, ripgrep = wrapper.toString())
                    .execute(SearchFilesTool.Input(fileContent = "needle"), ctx).output shouldBe "a.txt:2:the needle"
            } finally {
                Files.deleteIfExists(config)
                Files.deleteIfExists(wrapper)
            }
        }

        bothSearches("a glob in fileName matches file names, for name and content searches") {
            Files.createDirectories(tempDir.resolve("src"))
            tempDir.resolve("src/a.spec.ts").writeText("describe")
            tempDir.resolve("src/b.ts").writeText("describe")
            tempDir.resolve("src/c.spec.js").writeText("describe")

            it.execute(SearchFilesTool.Input(fileName = "*.spec.ts", fileContent = "describe"), ctx).output shouldBe
                "src/a.spec.ts:1:describe"
            it.execute(SearchFilesTool.Input(fileName = "*.spec.?s"), ctx).output shouldBe
                "src/a.spec.ts\nsrc/c.spec.js"
            it.execute(SearchFilesTool.Input(fileName = "[ab].*ts"), ctx).output shouldBe "src/a.spec.ts\nsrc/b.ts"
        }

        bothSearches("an empty list of types is no filter") {
            tempDir.resolve("user.service.ts").writeText("class UserService")

            val input = SearchFilesTool.Input(fileContent = "UserService", fileTypes = emptyList())
            it.execute(input, ctx).output shouldBe "user.service.ts:1:class UserService"
        }

        bothSearches("a whitespace text is searched as such") {
            tempDir.resolve("make.txt").writeText("a\tb\nab\n")

            it.execute(SearchFilesTool.Input(fileContent = "\t"), ctx).output shouldBe "make.txt:1:a\tb"
        }

        bothSearches("an excerpt that starts the line has no leading ellipsis") {
            val line = "b".repeat(50) + "a".repeat(280) + "c".repeat(100)
            tempDir.resolve("f.txt").writeText(line)

            it.execute(SearchFilesTool.Input(fileContent = "a".repeat(280)), ctx).output shouldBe
                "f.txt:1:" + line.take(SearchFilesTool.MAX_MATCH_LINE_CHARS) + "…" +
                " [line of 430 characters, match at character 51]"
        }

        bothSearches("on a file starting with a byte order mark, the match position is readFile's startChar") {
            val line = "\uFEFF" + "x".repeat(500) + "needle" + "y".repeat(500)
            tempDir.resolve("bom.json").writeText(line)

            val output = it.execute(SearchFilesTool.Input(fileContent = "needle"), ctx).output
            val position = Regex("match at character (\\d+)").find(output)!!.groupValues[1].toInt()
            val read = ReadFileTool(tempDir).execute(ReadFileTool.Input("bom.json", startChar = position), ctx)
            read.output shouldStartWith "1\t…needle"
        }

        bothSearches("many matching files arriving in any order still give the right pages") {
            val tenHits = (1..10).joinToString("\n") { "hit $it" }
            (1..60).shuffled().forEach { n -> tempDir.resolve("f%02d.txt".format(n)).writeText(tenHits) }
            val expected = (1..60).flatMap { n -> (1..10).map { line -> "f%02d.txt:$line:hit $line".format(n) } }
            suspend fun page(offset: Int) =
                it.execute(SearchFilesTool.Input(fileContent = "hit", offset = offset), ctx).output

            page(0).lines().take(100) shouldBe expected.take(100)
            page(250).lines().take(100) shouldBe expected.drop(250).take(100)
            page(550).lines() shouldBe expected.drop(550) + "[lines 551-600 of 600 matching lines]"
        }

        bothSearches("the last file keeps its lines while the files before it do not fill the page") {
            // z.txt sorts last but its lines 1-70 are on the first page: they must not be dropped to save memory.
            tempDir.resolve("z.txt").writeText((1..80).joinToString("\n") { "hit $it" })
            tempDir.resolve("a.txt").writeText((1..30).joinToString("\n") { "hit $it" })

            val lines = it.execute(SearchFilesTool.Input(fileContent = "hit"), ctx).output.lines()

            lines.take(100) shouldBe (1..30).map { n -> "a.txt:$n:hit $n" } + (1..70).map { n -> "z.txt:$n:hit $n" }
            lines[101] shouldBe "z.txt: 10 more lines"
        }

        "without ripgrep, a hidden file given as the path is searched" {
            tempDir.resolve(".eslintrc.json").writeText("{\"-rule\": 1}")

            // The leading '-' keeps ripgrep out: the NIO search runs.
            val input = SearchFilesTool.Input(path = ".eslintrc.json", fileContent = "-rule")
            SearchFilesTool(tempDir).execute(input, ctx).output shouldBe ".eslintrc.json:1:{\"-rule\": 1}"
        }

        "with ripgrep, a file too large to read again keeps the preview, its length given as a lower bound"
            .config(enabled = RIPGREP_INSTALLED) {
                tempDir.resolve("big.js").writeText("x".repeat(15_000) + "needle")

                SearchFilesTool(tempDir, readMaxSizeBytes = 1_000)
                    .execute(SearchFilesTool.Input(fileContent = "needle"), ctx).output shouldBe
                    "big.js:1:" + "x".repeat(SearchFilesTool.MAX_MATCH_LINE_CHARS) + "…" +
                    " [line longer than 10000 bytes]"
            }

        "with ripgrep, a long line in a file that is not UTF-8 shows no ripgrep marker"
            .config(enabled = RIPGREP_INSTALLED) {
            // Latin-1: "é" is the single byte 0xE9, which is not valid UTF-8.
            val latin1 = ("é" + "x".repeat(15_000) + " needle").toByteArray(Charsets.ISO_8859_1)
            tempDir.resolve("dump.sql").writeBytes(latin1)

            val output = SearchFilesTool(tempDir).execute(SearchFilesTool.Input(fileContent = "needle"), ctx).output
            output shouldNotContain "omitted end of long line"
            output shouldEndWith " [line longer than 10000 bytes]"
        }

        // Root reads a directory whatever its permissions: the test needs one ripgrep cannot read.
        "with ripgrep, an unreadable directory does not throw away what ripgrep found"
            .config(enabled = RIPGREP_INSTALLED && System.getProperty("user.name") != "root") {
            Files.createDirectories(tempDir.resolve(".git"))
            Files.createDirectories(tempDir.resolve("dist"))
            Files.createDirectories(tempDir.resolve("locked"))
            tempDir.resolve(".gitignore").writeText("dist/\n")
            tempDir.resolve("dist/out.txt").writeText("needle")
            tempDir.resolve("src.txt").writeText("needle")
            tempDir.resolve("locked/x.txt").writeText("needle")
            tempDir.resolve("locked").toFile().setReadable(false)
            try {
                // The NIO fallback would also list the git-ignored dist/out.txt: its absence shows ripgrep's result.
                SearchFilesTool(tempDir).execute(SearchFilesTool.Input(fileContent = "needle"), ctx).output shouldBe
                    "src.txt:1:needle"
            } finally {
                tempDir.resolve("locked").toFile().setReadable(true)
            }
        }

        bothSearches("a type with several dots, or given with its dot, is matched on the end of the name") {
            tempDir.resolve("foo.d.ts").writeText("declare")
            tempDir.resolve("bar.ts").writeText("declare")

            it.execute(SearchFilesTool.Input(fileContent = "declare", fileTypes = listOf("d.ts")), ctx).output shouldBe
                "foo.d.ts:1:declare"
            it.execute(SearchFilesTool.Input(fileContent = "declare", fileTypes = listOf(".ts")), ctx).output shouldBe
                "bar.ts:1:declare\nfoo.d.ts:1:declare"
        }

        bothSearches("a glob is matched on the whole name, braces included") {
            listOf("a.ts", "b.tsx", "c.js", "package.json").forEach { tempDir.resolve(it).writeText("needle") }

            val input = SearchFilesTool.Input(fileName = "*.{ts,tsx}", fileContent = "needle")
            it.execute(input, ctx).output shouldBe "a.ts:1:needle\nb.tsx:1:needle"
            // "*.js" is a name ending in .js: package.json is not one.
            it.execute(SearchFilesTool.Input(fileName = "*.js"), ctx).output shouldBe "c.js"
        }

        bothSearches("a name with brackets is still found as a text") {
            Files.createDirectories(tempDir.resolve("pages"))
            listOf("[id].tsx", "grid.tsx", "card.tsx").forEach { tempDir.resolve("pages/$it").writeText("page") }

            it.execute(SearchFilesTool.Input(fileName = "[id].tsx"), ctx).output shouldBe "pages/[id].tsx"
            it.execute(SearchFilesTool.Input(fileName = "[id].tsx", fileContent = "page"), ctx).output shouldBe
                "pages/[id].tsx:1:page"
        }

        bothSearches("a fileName starting with a dot searches hidden files, never .git") {
            Files.createDirectories(tempDir.resolve(".git"))
            tempDir.resolve(".eslintrc.json").writeText("{\"rule\": 1}")
            tempDir.resolve(".git/.eslintrc-copy").writeText("rule")

            it.execute(SearchFilesTool.Input(fileName = ".eslintrc", fileContent = "rule"), ctx).output shouldBe
                ".eslintrc.json:1:{\"rule\": 1}"
        }

        bothSearches("an empty content search says what was not searched") {
            tempDir.resolve(".env.example").writeText("TOKEN=")

            it.execute(SearchFilesTool.Input(fileContent = "TOKEN"), ctx).output shouldBe
                "No matching files found. Hidden files and directories and node_modules were not searched: pass a " +
                "path inside them, or a fileName starting with \".\", to search them."
        }

        "without ripgrep, a file larger than the read limit is skipped" {
            tempDir.resolve("small.txt").writeText("needle")
            tempDir.resolve("big.txt").writeText("x".repeat(200) + "needle")

            SearchFilesTool(tempDir, ripgrep = null, readMaxSizeBytes = 100)
                .execute(SearchFilesTool.Input(fileContent = "needle"), ctx).output shouldBe "small.txt:1:needle"
        }

        "an offset past MAX_OFFSET is refused" {
            val input = SearchFilesTool.Input(fileContent = "x", offset = SearchFilesTool.MAX_OFFSET + 1)
            val result = SearchFilesTool(tempDir).execute(input, ctx)

            result.success shouldBe false
            result.errorType shouldBe "INVALID_INPUT"
            result.output shouldContain "narrow the search"
        }

        "a name search keeps hidden directories and node_modules, after the other paths" {
            val tool = SearchFilesTool(tempDir)
            Files.createDirectories(tempDir.resolve(".github/workflows"))
            Files.createDirectories(tempDir.resolve("node_modules/x"))
            Files.createDirectories(tempDir.resolve("src"))
            tempDir.resolve(".github/workflows/validate.yml").writeText("x")
            tempDir.resolve("node_modules/x/validate.js").writeText("x")
            tempDir.resolve("src/validate.ts").writeText("x")

            tool.execute(SearchFilesTool.Input(fileName = "validate"), ctx).output shouldBe
                "src/validate.ts\n.github/workflows/validate.yml\nnode_modules/x/validate.js"
        }

        "a text spanning several lines is reported on the line where it starts" {
            val tool = SearchFilesTool(tempDir)
            tempDir.resolve("multi.txt").writeText("one\ntwo start\nend three\n")

            val result = tool.execute(SearchFilesTool.Input(fileContent = "start\nend"), ctx)

            result.success shouldBe true
            result.output shouldBe "multi.txt:2:two start"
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
            result.output shouldStartWith "No matching files found."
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
                    // A name search lists paths; a content search shows the matching line.
                    if (input.fileContent != null) result.output shouldContain "public data"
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
