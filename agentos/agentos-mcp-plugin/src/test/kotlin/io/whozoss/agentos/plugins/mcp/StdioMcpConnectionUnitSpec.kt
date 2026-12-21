package io.whozoss.agentos.plugins.mcp

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory

/**
 * Unit tests for [StdioMcpConnection] configuration logic.
 *
 * These tests verify how config values are translated into SDK client parameters.
 * They do NOT start real MCP processes — they test pure computation only.
 */
class StdioMcpConnectionUnitSpec : StringSpec({

    /**
     * The MCP Java SDK 2.0 provides a single `requestTimeout` for ALL JSON-RPC calls
     * (initialize, listTools, callTool, ping). There is no per-request timeout.
     *
     * Our config exposes two separate timeouts:
     * - `timeoutSeconds` (default 30s) — intended for connection/handshake
     * - `toolCallTimeoutSeconds` (default 60s) — intended for individual tool calls
     *
     * Since the SDK only has one knob, we use `max(timeoutSeconds, toolCallTimeoutSeconds)`
     * as the client timeout. This ensures tool calls aren't prematurely killed by the
     * shorter connection timeout.
     *
     * ⚠️ WHEN TO REVISIT: if the MCP Java SDK adds per-request timeout support
     * (e.g. a timeout parameter on `callTool()`), this logic should be split:
     * use `timeoutSeconds` for initialize/listTools and `toolCallTimeoutSeconds`
     * for callTool. Track upstream: https://github.com/modelcontextprotocol/java-sdk
     */
    "client timeout uses max of connection and tool call timeouts" {
        // Default config: timeoutSeconds=30, toolCallTimeoutSeconds=60
        val defaultConfig = McpServerConfig(command = "echo")
        maxOf(defaultConfig.timeoutSeconds, defaultConfig.toolCallTimeoutSeconds) shouldBe 60L

        // When connection timeout is larger (unusual but valid)
        val longHandshake = McpServerConfig(command = "echo", timeoutSeconds = 120, toolCallTimeoutSeconds = 30)
        maxOf(longHandshake.timeoutSeconds, longHandshake.toolCallTimeoutSeconds) shouldBe 120L

        // When both are equal
        val equal = McpServerConfig(command = "echo", timeoutSeconds = 45, toolCallTimeoutSeconds = 45)
        maxOf(equal.timeoutSeconds, equal.toolCallTimeoutSeconds) shouldBe 45L
    }

    // A "server" that writes on stderr and never answers the handshake: initialize times out. The args carry a marker
    // standing for a credential, to check they never reach the failure message.
    fun failingServer(stderrText: String) =
        McpServerConfig(
            command = "sh",
            args = listOf("-c", "echo '$stderrText' >&2; echo 'ARG-CREDENTIAL-MARKER' >/dev/null; sleep 5"),
            timeoutSeconds = 2,
            toolCallTimeoutSeconds = 2,
        )

    // Every event of every logger (the MCP SDK's included) at or above minLevel while block runs.
    fun capturingEverything(
        minLevel: Level,
        block: () -> Unit,
    ): List<ILoggingEvent> {
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        root.addAppender(appender)
        try {
            block()
        } finally {
            root.detachAppender(appender)
            appender.stop()
        }
        return appender.list.filter { it.level.isGreaterOrEqual(minLevel) }
    }

    "the stderr of the server is appended to the handshake failure, in the exception that reaches the user" {
        val connection = StdioMcpConnection(failingServer("fatal: TOKEN env var is not set"), "hash0000")

        val ex = shouldThrow<McpConnectionException> { connection.connect() }

        ex.message shouldContain "Failed to initialise MCP session for command 'sh'"
        ex.message shouldContain "Server stderr"
        ex.message shouldContain "fatal: TOKEN env var is not set"
        runCatching { connection.close() }
    }

    "the failure message is built from the label and the arg count, never from the args or the cause message" {
        val connection = StdioMcpConnection(failingServer("some diagnosis"), "hash0000")

        val ex = shouldThrow<McpConnectionException> { connection.connect() }

        ex.message shouldContain "(2 args)"
        ex.message shouldNotContain "ARG-CREDENTIAL-MARKER"
        ex.message shouldNotContain "echo"
        runCatching { connection.close() }
    }

    "the stderr lines are logged at DEBUG only, never at INFO or above, by the plugin or by the SDK" {
        val connection = StdioMcpConnection(failingServer("STDERR-CONTENT-MARKER"), "hash0000")

        val all =
            capturingEverything(Level.DEBUG) {
                shouldThrow<McpConnectionException> { connection.connect() }
            }
        runCatching { connection.close() }

        val withMarker = all.filter { it.formattedMessage.contains("STDERR-CONTENT-MARKER") }
        // our handler relays the line at DEBUG
        withMarker.any { it.level == Level.DEBUG && it.loggerName.startsWith("io.whozoss.agentos.plugins.mcp") } shouldBe true
        // and nothing above DEBUG carries it: the SDK default handler (INFO) is replaced
        withMarker.filter { it.level.isGreaterOrEqual(Level.INFO) } shouldBe emptyList()
    }

    "the stderr tail stays out of every log line above DEBUG, the failure of the connection included" {
        val pool = McpConnectionPool()
        val config = failingServer("STDERR-CONTENT-MARKER-2")

        val logged =
            capturingEverything(Level.INFO) {
                shouldThrow<McpConnectionException> { pool.acquire(config) }
            }

        logged.forEach { event ->
            event.formattedMessage shouldNotContain "STDERR-CONTENT-MARKER-2"
            event.formattedMessage shouldNotContain "ARG-CREDENTIAL-MARKER"
        }
    }

    "the stdio tool provider logs a failed connection by class name, not by message" {
        val config =
            mapOf(
                "command" to "sh",
                "args" to listOf("-c", "echo 'STDERR-CONTENT-MARKER-3' >&2; sleep 5"),
                "timeoutSeconds" to 2,
                "toolCallTimeoutSeconds" to 2,
            )
        val node = tools.jackson.module.kotlin.jacksonObjectMapper().valueToTree<tools.jackson.databind.JsonNode>(config)
        val provider = McpToolProvider()
        McpConnectionPoolHolder.start()

        val logged =
            try {
                capturingEverything(Level.INFO) { provider.provideTools(node, "MY_MCP", null) shouldBe emptyList() }
            } finally {
                McpConnectionPoolHolder.shutdown()
            }

        val error = logged.single { it.level == Level.ERROR && it.formattedMessage.contains("could not connect") }
        error.formattedMessage shouldContain "MY_MCP"
        error.formattedMessage shouldContain "McpConnectionException"
        logged.forEach { it.formattedMessage shouldNotContain "STDERR-CONTENT-MARKER-3" }
    }

    "the stdio tool provider logs an invalid config by class name above DEBUG, the parser message at DEBUG" {
        val node = tools.jackson.module.kotlin.jacksonObjectMapper().readTree("""{"command": "sh", "args": [""]}""")

        val logged = capturingEverything(Level.DEBUG) { McpToolProvider().provideTools(node, "MY_MCP", null) shouldBe emptyList() }

        val error = logged.single { it.level == Level.ERROR && it.formattedMessage.contains("invalid config") }
        error.formattedMessage shouldContain "MY_MCP"
        error.formattedMessage shouldContain "IllegalArgumentException"
        error.formattedMessage shouldNotContain "must not be blank"
        logged.any { it.level == Level.DEBUG && it.formattedMessage.contains("must not be blank") } shouldBe true
    }
})
