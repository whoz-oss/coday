package io.whozoss.agentos.audit

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.AppenderBase
import org.slf4j.LoggerFactory
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Captures what [AuditLog] writes during a test. The logging context is copied at the moment of the event:
 * logback reads it lazily, and [AuditLog] restores the previous context right after logging.
 */
class AuditCapture : AutoCloseable {
    class Event(val message: String, val fields: Map<String, String>) {
        val event: String? get() = fields["event"]
        val outcome: String? get() = fields["outcome"]
    }

    val events = CopyOnWriteArrayList<Event>()
    private val logger = LoggerFactory.getLogger(AuditLog.LOGGER_NAME) as Logger
    private val previousLevel = logger.level
    private val appender =
        object : AppenderBase<ILoggingEvent>() {
            override fun append(event: ILoggingEvent) {
                events.add(Event(event.formattedMessage, HashMap(event.mdcPropertyMap)))
            }
        }

    init {
        // Outside a Spring context nothing pins the level, and the test root level is WARN.
        logger.level = ch.qos.logback.classic.Level.INFO
        appender.context = logger.loggerContext
        appender.start()
        logger.addAppender(appender)
    }

    fun named(event: String): List<Event> = events.filter { it.event == event }

    /** Everything an event could have leaked a value into: its message and every field. */
    fun everything(): String = events.joinToString("\n") { it.message + " " + it.fields.values.joinToString(" ") }

    override fun close() {
        logger.detachAppender(appender)
        logger.level = previousLevel
        appender.stop()
    }
}
