package io.whozoss.agentos.plugins.bash

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.file.Files

/**
 * Unit tests for [BashCommandExecutor], focused on the working-directory capture
 * (EXIT trap + marker) and on how it degrades when the trap cannot run.
 */
class BashCommandExecutorUnitSpec : StringSpec({

    val dir: File = Files.createTempDirectory("bash-executor-spec").toRealPath().toFile()

    fun run(
        command: String,
        timeoutSeconds: Long = 10L,
        maxOutputChars: Int = 100_000,
        environment: Map<String, String> = emptyMap(),
    ): BashExecutionResult =
        BashCommandExecutor.execute(command, dir, timeoutSeconds, maxOutputChars, environment)

    fun completed(command: String, maxOutputChars: Int = 100_000): BashExecutionResult.Completed =
        run(command, maxOutputChars = maxOutputChars).shouldBeInstanceOf<BashExecutionResult.Completed>()

    "should report the starting directory and leave stdout verbatim" {
        val result = completed("echo hello")
        result.stdout shouldBe "hello\n"
        result.workingDirectory shouldBe dir.path
        result.exitCode shouldBe 0
    }

    "should report the directory reached after a cd" {
        val result = completed("cd / && echo moved")
        result.stdout shouldBe "moved\n"
        result.workingDirectory shouldBe "/"
    }

    "should keep stdout without trailing newline intact" {
        val result = completed("printf abc")
        result.stdout shouldBe "abc"
        result.workingDirectory shouldBe dir.path
    }

    "should return empty stdout and the directory for a silent command" {
        val result = completed("true")
        result.stdout shouldBe ""
        result.workingDirectory shouldBe dir.path
    }

    "should report the directory on a non-zero exit" {
        val result = completed("exit 3")
        result.exitCode shouldBe 3
        result.stdout shouldBe ""
        result.workingDirectory shouldBe dir.path
    }

    "should strip the marker before truncating stdout" {
        val result = completed("printf abcdefghij", maxOutputChars = 4)
        result.stdout shouldBe "abcd"
        result.stdout shouldNotContain "__AGENTOS_PWD_"
        result.workingDirectory shouldBe dir.path
    }

    "should not shift line numbers of the user command" {
        val result = completed("echo \$LINENO")
        result.stdout shouldBe "1\n"
    }

    "exec should degrade cleanly: output intact, no marker, null directory" {
        val result = completed("exec echo replaced")
        result.stdout shouldBe "replaced\n"
        result.stdout shouldNotContain "__AGENTOS_PWD_"
        result.workingDirectory shouldBe null
    }

    "a user EXIT trap should degrade cleanly: output intact, no marker, null directory" {
        val result = completed("trap 'echo bye' EXIT; echo hi")
        result.stdout shouldBe "hi\nbye\n"
        result.stdout shouldNotContain "__AGENTOS_PWD_"
        result.workingDirectory shouldBe null
    }

    "a command with a syntax error should not leak the marker" {
        val result = completed("echo (")
        result.stdout shouldNotContain "__AGENTOS_PWD_"
        result.workingDirectory shouldBe null
        (result.exitCode != 0) shouldBe true
    }

    "an environment variable passed to the executor should be visible to the command" {
        val result =
            run("echo \$FOO-\$BAR", environment = mapOf("FOO" to "foo value", "BAR" to "bar"))
                .shouldBeInstanceOf<BashExecutionResult.Completed>()
        result.stdout shouldBe "foo value-bar\n"
    }

    "an environment variable should not leak into the next execution" {
        run("true", environment = mapOf("LEAKY_VAR" to "x"))
        val result = completed("printf %s \"\${LEAKY_VAR-unset}\"")
        result.stdout shouldBe "unset"
    }

    "a command holding single and double quotes should run verbatim" {
        val result = completed("""echo "double" 'single' "it's" 'say "hi"'""")
        result.stdout shouldBe "double single it's say \"hi\"\n"
        result.workingDirectory shouldBe dir.path
    }

    "a command with an inline variable and a quoted substitution should run" {
        val result = completed("""X="two words"; echo "${'$'}X" "${'$'}(echo nested)"""")
        result.stdout shouldBe "two words nested\n"
    }

    "a multi-line command should run line by line" {
        val result = completed("echo one\necho \"two\"\necho three")
        result.stdout shouldBe "one\ntwo\nthree\n"
    }

    "the script file should be deleted once the command is done" {
        fun scripts(): Set<String> =
            File(System.getProperty("java.io.tmpdir")).list { _, name -> name.startsWith("agentos-bash-") }
                .orEmpty()
                .toSet()
        val before = scripts()
        completed("echo done")
        run("sleep 10", timeoutSeconds = 1L)
        scripts() shouldBe before
    }

    "a command exceeding the timeout should return Timeout" {
        val result = run("sleep 10", timeoutSeconds = 1L)
        result.shouldBeInstanceOf<BashExecutionResult.Timeout>().timeoutSeconds shouldBe 1L
    }

    "a command reading stdin should get end of file instead of waiting for the timeout" {
        // The shape seen in a delegated run: the file list came back empty, so grep read stdin.
        val result = run("grep -n needle -A2 \$(true) | head -3; echo exit=\${PIPESTATUS[0]}", timeoutSeconds = 5L)
        val completed = result.shouldBeInstanceOf<BashExecutionResult.Completed>()
        completed.stdout shouldBe "exit=1\n"
    }

    "cat without a file should end at once with empty output" {
        val result = run("cat; echo after", timeoutSeconds = 5L)
        result.shouldBeInstanceOf<BashExecutionResult.Completed>().stdout shouldBe "after\n"
    }

    /** The events [BashCommandExecutor] logs while [block] runs, with DEBUG enabled so that a DEBUG-only line is seen. */
    fun captureLogs(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(BashCommandExecutor::class.java) as Logger
        val previousLevel = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
            logger.level = previousLevel
        }
        return appender.list.toList()
    }

    /** The message of the event and the messages of its throwable and of every cause, as a stack trace prints them. */
    fun ILoggingEvent.rendered(): String =
        formattedMessage + " | " + generateSequence(throwableProxy) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

    "a command that cannot be started is logged by its length, never by its text, above DEBUG" {
        val marker = "ghp_COMMAND-TOKEN-MARKER-1234567890"
        val command = "curl -H 'Authorization: Bearer $marker' https://api.example.com"
        val logged =
            captureLogs {
                // a working directory that does not exist makes ProcessBuilder.start() throw
                val missing = File(dir, "does-not-exist")
                BashCommandExecutor.execute(command, missing, timeoutSeconds = 5L).shouldBeInstanceOf<BashExecutionResult.Error>()
            }

        val aboveDebug = logged.filter { it.level.isGreaterOrEqual(Level.INFO) }
        // the test would pass vacuously on an empty list: the error is there, with the length
        aboveDebug.any { it.level == Level.ERROR && it.formattedMessage.contains("${command.length} chars") } shouldBe true
        // message, throwable and cause chain: a stack trace prints them all
        aboveDebug.forEach { it.rendered() shouldNotContain marker }
    }

    "the command text is logged at DEBUG only" {
        val logged = captureLogs { completed("echo DEBUG-ONLY-MARKER") }

        // the DEBUG line exists (the level was enabled explicitly) and nothing above DEBUG carries the marker
        logged.any { it.level == Level.DEBUG && it.formattedMessage.contains("DEBUG-ONLY-MARKER") } shouldBe true
        logged.filter { it.level.isGreaterOrEqual(Level.INFO) }.forEach { it.rendered() shouldNotContain "DEBUG-ONLY-MARKER" }
    }
})
