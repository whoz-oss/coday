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
 * a path with the OS user name, a URL, a config value). Use `warnSafe` / `errorSafe` (`io.whozoss.agentos.sdk.logging`; the
 * service imports them from `io.whozoss.agentos.logging`).
 *
 * The guard reads the sources of `agentos-service` and of the modules in [COVERED_MODULES] (`agentos-git` and the bash,
 * gradle, ktlint, http and mcp plugins) and fails on `logger.info`, `logger.warn` and `logger.error` called with a
 * throwable, in both forms and on one line or on several:
 * - throwable first: `logger.error(e) { ... }`, `logger.warn(e, ...)`;
 * - string first: `logger.error("message", e)`, the message being a literal or a template.
 *
 * A call is accepted when its exception cannot carry content (a store failing on our own ids, a fixed text of ours) and
 * says so with `// safe: <reason>`, either at the end of its own line or alone on the comment line just above it. A
 * marker at the end of the previous line belongs to that line's statement and covers nothing else.
 *
 * Two things are not calls with a throwable and are skipped: comment lines (KDoc examples), and a first argument the
 * same file declares as a function value (`val message = { ... }`, then `logger.warn(message)`): a throwable is never
 * initialised with a lambda.
 *
 * Known limit: it is a text scan. A logger that is not named `logger`, an `e.message` built into a string, or a
 * parameterised SLF4J call with several arguments is not seen.
 */
class LogRuleGuardSpec :
    StringSpec({

        /** The 1-based line numbers of the throwable-passing calls of [source] that carry no `// safe:` justification. */
        fun violationsIn(source: String): List<Int> {
            val lines = source.lines()
            val functionValues = FUNCTION_VALUE.findAll(source).map { it.groupValues[1] }.toSet()
            val throwableFirst = THROWABLE_FIRST.findAll(source).filterNot { it.groupValues[2] in functionValues }
            return (throwableFirst + STRING_FIRST.findAll(source))
                .map { source.substring(0, it.range.first).count { c -> c == '\n' } } // 0-based line of the call
                .distinct()
                .filterNot { line -> lines[line].trimStart().let { it.startsWith("*") || it.startsWith("//") || it.startsWith("/*") } }
                .filterNot { line ->
                    lines[line].contains(SAFE_MARKER) || (line > 0 && lines[line - 1].trimStart().startsWith(SAFE_MARKER))
                }.sorted()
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

        "the guard flags the string-first form, with a literal or a template, on one line or several" {
            val source =
                "logger.error(\"boom\", e)\n" +
                    "logger.warn(\"failed for \$id\", ex)\n" +
                    "logger.info(\"a \${b.c} d\", cause.root)\n" +
                    "logger.warn(\n    \"multi\",\n    e,\n)"
            violationsIn(source) shouldContainExactly listOf(1, 2, 3, 4)
        }

        "the guard accepts a string-only call and a string followed by a block" {
            violationsIn("logger.warn(\"text\")\nlogger.error(\"text\") { \"x\" }").shouldBeEmpty()
        }

        "the guard accepts a call justified on the same line or alone on the line above" {
            val source =
                "logger.error(e) { \"a\" } // safe: store failure on our own ids\n" +
                    "// safe: fixed text\n" +
                    "logger.warn(e) { \"b\" }\n" +
                    "    // safe: fixed text\n" +
                    "    logger.error(\"c\", e)"
            violationsIn(source).shouldBeEmpty()
        }

        "the guard does not accept a justification two lines above" {
            violationsIn("// safe: far away\n\nlogger.warn(e) { \"b\" }") shouldContainExactly listOf(3)
        }

        "a marker at the end of the previous line covers that line only, never the next call" {
            val source =
                "logger.error(e) { \"a\" } // safe: store failure on our own ids\n" +
                    "logger.warn(e) { \"b\" }\n" +
                    "logger.error(\"c\", e)"
            violationsIn(source) shouldContainExactly listOf(2, 3)
        }

        "the guard accepts the message-only forms and the safe helpers" {
            val source =
                "logger.error { \"a\" }\nlogger.warn(\"text\")\nlogger.debug(e) { \"d\" }\nlogger.warnSafe(e) { \"s\" }\nlogger.errorSafe(e) { \"s\" }"
            violationsIn(source).shouldBeEmpty()
        }

        "the guard skips comment lines" {
            violationsIn(" * `logger.error(e) { ... }` prints the throwable\n// logger.warn(e)").shouldBeEmpty()
        }

        "the guard does not take a function value declared in the file for a throwable" {
            val source =
                "val message = {\n    \"text\"\n}\nwhen {\n    isRun -> logger.warn(message)\n    else -> logger.debug(message)\n}"
            violationsIn(source).shouldBeEmpty()
        }

        "the guard still flags a variable that is not declared as a function value" {
            violationsIn("val message = failure.message\nlogger.warn(message)") shouldContainExactly listOf(2)
            violationsIn("fun f(message: Throwable) {\n    logger.warn(message)\n}") shouldContainExactly listOf(2)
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
                        "(io.whozoss.agentos.logging), or add `// safe: <reason>` on the same line or alone on the line above " +
                        "when the exception cannot carry content (AGENTOS.md, Log volume, rule 8):\n" +
                        offences.joinToString("\n") { "  $it" },
                )
            }
            offences.size shouldBe 0
        }

        "no throwable is passed to the logger above DEBUG in the covered plugins and agentos-git without a safe justification" {
            // The service module directory is agentos/agentos-service: its siblings are the plugins and agentos-git.
            val agentos = File(System.getProperty("user.dir")).parentFile
            val modules = COVERED_MODULES.map { File(agentos, it) }
            // a guard that found no module would pass for the wrong reason
            modules.forEach { check(File(it, "src/main/kotlin").isDirectory) { "sources of ${it.name} not found at ${it.absolutePath}" } }

            val offences =
                modules
                    .flatMap { module ->
                        val root = File(module, "src/main/kotlin")
                        root
                            .walkTopDown()
                            .filter { it.isFile && it.extension == "kt" }
                            .flatMap { file ->
                                violationsIn(file.readText()).map { line -> "${module.name}/${file.relativeTo(root).path}:$line" }
                            }.toList()
                    }.sorted()

            if (offences.isNotEmpty()) {
                error(
                    "A throwable is passed to logger.info/warn/error in ${offences.size} place(s). Use warnSafe/errorSafe " +
                        "(io.whozoss.agentos.sdk.logging), or add `// safe: <reason>` on the same line or alone on the line above " +
                        "when the exception cannot carry content (AGENTOS.md, Log volume, rule 8):\n" +
                        offences.joinToString("\n") { "  $it" },
                )
            }
            offences.size shouldBe 0
        }
    }) {
    private companion object {
        const val SAFE_MARKER = "// safe:"

        /**
         * The modules whose log lines were brought under rule 8, next to `agentos-service`. An explicit list, not every
         * `agentos-*` directory: `agentos-file-plugin` still passes a throwable above DEBUG in 10 places (EditFilesTool,
         * EmbedImagesTool, ReadAsImageTool, ReadDocumentTool, ReadSpreadsheetTool) and is left out until it is converted.
         * Add a module here once it is (and any new plugin, from the start).
         */
        val COVERED_MODULES =
            listOf(
                "agentos-git",
                "agentos-bash-plugin",
                "agentos-gradle-plugin",
                "agentos-ktlint-plugin",
                "agentos-http-plugin",
                "agentos-mcp-plugin",
            )

        /** `logger.<info|warn|error>(` whose first argument is an identifier or a property chain (group 2), not a string nor a lambda. */
        val THROWABLE_FIRST = Regex("""\blogger\.(info|warn|error)\(\s*([a-zA-Z_][\w.]*)\s*[,)]""")

        /** `logger.<info|warn|error>("message", throwable)`: a string literal or template, then one identifier or property chain. */
        val STRING_FIRST = Regex("""\blogger\.(info|warn|error)\(\s*"(?:[^"\\\n]|\\.)*"\s*,\s*[a-zA-Z_][\w.]*\s*,?\s*\)""")

        /** `val name = {` or `val name: () -> Any = {`: a name the file initialises with a lambda, which a throwable never is. */
        val FUNCTION_VALUE = Regex("""\b(?:val|var)\s+([A-Za-z_]\w*)\s*(?::[^=\n]*)?=\s*\{""")
    }
}
