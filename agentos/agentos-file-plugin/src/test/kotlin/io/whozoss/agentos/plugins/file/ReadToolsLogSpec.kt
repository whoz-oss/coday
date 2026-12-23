package io.whozoss.agentos.plugins.file

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.plugins.file.tools.ReadAsImageTool
import io.whozoss.agentos.sdk.tool.ToolContext
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * The log rule of `AGENTOS.md` ("Log volume", rule 8) for a read tool: the path of the file and the message of the
 * exception (PDFBox, POI, ImageIO and NIO quote both) stay at DEBUG. The other read tools share the same `warnSafe` shape.
 */
class ReadToolsLogSpec : StringSpec() {
    private val ctx = ToolContext(UUID.randomUUID(), null, null, emptyList())
    private lateinit var tempDir: Path

    /** The events of the plugin's loggers while [block] runs, at DEBUG and above. */
    private suspend fun capture(block: suspend () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger("io.whozoss.agentos.plugins.file") as Logger
        val previous = logger.level
        logger.level = Level.DEBUG
        val appender = ListAppender<ILoggingEvent>().also { it.start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
            appender.stop()
            logger.level = previous
        }
        return appender.list.toList()
    }

    private fun ILoggingEvent.rendered(): String =
        formattedMessage + " | " + generateSequence(throwableProxy) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

    init {
        beforeEach { tempDir = Files.createTempDirectory("read-tools-log-test") }
        afterEach { tempDir.toFile().deleteRecursively() }

        "readAsImage keeps the file path and the exception message out of every log event above DEBUG" {
            val marker = "SECRET-MARKER"
            // Bytes that are not a PDF: PDFBox fails with an IOException, which reaches the generic failure site.
            Files.write(tempDir.resolve("$marker.pdf"), "not a pdf $marker".toByteArray())

            val events = capture { ReadAsImageTool(tempDir).execute(ReadAsImageTool.Input("$marker.pdf"), ctx) }

            events.any { it.level == Level.WARN } shouldBe true
            events.filter { it.level.isGreaterOrEqual(Level.INFO) }.forEach {
                it.rendered().contains(marker) shouldBe false
                (it.throwableProxy == null) shouldBe true
            }
            // the path and the exception are kept for whoever turns DEBUG on
            events.any { it.level == Level.DEBUG && it.rendered().contains(marker) && it.throwableProxy != null } shouldBe true
        }
    }
}
