package io.whozoss.agentos.logging

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import java.io.File

/**
 * Guard of the log rule of `AGENTOS.md` ("Log volume", rule 8): above DEBUG, a throwable is not passed to the logger,
 * because logback prints its message and the messages of its whole cause chain, and those can carry content (a prompt,
 * a path with the OS user name, a URL, a config value). Use `warnSafe` / `errorSafe` ([ThrowableLogging.kt]).
 *
 * The guard reads the sources of `agentos-service` and fails on `logger.info(e)`, `logger.warn(e)` and
 * `logger.error(e)` (with or without a message after the throwable, on one line or on several), unless the same line or
 * the line just above carries `// safe: <reason>`: the exception cannot carry content (a store failing on our own ids, a
 * fixed text of ours). Comment lines (KDoc examples) are not code and are skipped.
 *
 * Known limit: it is a text scan. A logger that is not named `logger`, or an `e.message` built into a string, is not seen.
 */
class LogRuleGuardSpec :
    StringSpec({

        /** The 1-based line numbers of the throwable-passing calls of [source] that carry no `// safe:` justification. */
        fun violationsIn(source: String): List<Int> {
            val lines = source.lines()
            return THROWABLE_ARGUMENT
                .findAll(source)
                .map { source.substring(0, it.range.first).count { c -> c == '\n' } } // 0-based line of the call
                .filterNot { line -> lines[line].trimStart().let { it.startsWith("*") || it.startsWith("//") || it.startsWith("/*") } }
                .filterNot { line -> lines[line].contains(SAFE_MARKER) || (line > 0 && lines[line - 1].contains(SAFE_MARKER)) }
                .map { it + 1 }
                .toList()
        }

        // The detection itself, so that a green guard cannot come from a regex that matches nothing

        "the guard flags a throwable passed with a message block" {
            violationsIn("fun f() {\n    logger.error(e) { \"boom\" }\n}") shouldContainExactly listOf(2)
        }

        "the guard flags info, warn and error, and the throwable first of several arguments" {
            val source = "logger.info(e) { \"a\" }\nlogger.warn(it) { \"b\" }\nlogger.error(e, x)\nlogger.warn(ex.cause)"
            violationsIn(source) shouldContainExactly listOf(1, 2, 3, 4)
        }

        "the guard flags a call written on several lines" {
            violationsIn("logger.error(\n    e,\n) { \"boom\" }") shouldContainExactly listOf(1)
        }

        "the guard accepts a call justified on the same line or on the line above" {
            val source = "logger.error(e) { \"a\" } // safe: store failure on our own ids\n// safe: fixed text\nlogger.warn(e) { \"b\" }"
            violationsIn(source).shouldBeEmpty()
        }

        "the guard does not accept a justification two lines above" {
            violationsIn("// safe: far away\n\nlogger.warn(e) { \"b\" }") shouldContainExactly listOf(3)
        }

        "the guard accepts the message-only forms and the safe helpers" {
            val source =
                "logger.error { \"a\" }\nlogger.warn(\"text\")\nlogger.debug(e) { \"d\" }\nlogger.warnSafe(e) { \"s\" }\nlogger.errorSafe(e) { \"s\" }"
            violationsIn(source).shouldBeEmpty()
        }

        "the guard skips comment lines" {
            violationsIn(" * `logger.error(e) { ... }` prints the throwable\n// logger.warn(e)").shouldBeEmpty()
        }

        // The sources

        "no throwable is passed to the logger above DEBUG in agentos-service without a safe justification" {
            val root = File(System.getProperty("user.dir"), "src/main/kotlin")
            check(root.isDirectory) { "agentos-service sources not found at ${root.absolutePath}: run the spec from the module directory" }
            val files = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            // a guard that scanned nothing would pass for the wrong reason
            files.size shouldBeGreaterThan 100

            val offences =
                files.flatMap { file -> violationsIn(file.readText()).map { line -> "${file.relativeTo(root).path}:$line" } }.sorted()

            if (offences.isNotEmpty()) {
                error(
                    "A throwable is passed to logger.info/warn/error in ${offences.size} place(s). Use warnSafe/errorSafe " +
                        "(io.whozoss.agentos.logging), or add `// safe: <reason>` when the exception cannot carry content " +
                        "(AGENTOS.md, Log volume, rule 8):\n" + offences.joinToString("\n") { "  $it" },
                )
            }
            offences.size shouldBe 0
        }
    }) {
    private companion object {
        const val SAFE_MARKER = "// safe:"

        /** `logger.<info|warn|error>(` whose first argument is an identifier or a property chain, not a string nor a lambda. */
        val THROWABLE_ARGUMENT = Regex("""\blogger\.(info|warn|error)\(\s*[a-zA-Z_][\w.]*\s*[,)]""")
    }
}
