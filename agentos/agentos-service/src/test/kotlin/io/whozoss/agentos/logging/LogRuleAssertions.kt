package io.whozoss.agentos.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import org.slf4j.LoggerFactory
import org.springframework.ai.retry.NonTransientAiException
import org.springframework.http.HttpHeaders
import org.springframework.web.reactive.function.client.WebClientResponseException

/**
 * Test helper for the specs that assert the log rule of `AGENTOS.md` ("Log volume", rule 8): a marker the exception
 * carries must appear in no event at INFO or above, throwable and cause chain included, and must still be at DEBUG.
 */
object LogRuleAssertions {
    /** What a provider answers when it rejects a request: its message and body echo what was sent. */
    fun providerErrorEchoing(marker: String): NonTransientAiException =
        NonTransientAiException(
            "429 from POST https://provider.example/v1: {\"error\": \"rate limit for prompt: $marker\"}",
            WebClientResponseException.create(
                429,
                "Too Many Requests",
                HttpHeaders.EMPTY,
                "echo $marker".toByteArray(),
                Charsets.UTF_8,
            ),
        )

    /** The events [owner] logs while [block] runs, at DEBUG and above. */
    fun <T : Any> capture(
        owner: Class<T>,
        block: () -> Unit,
    ): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(owner) as Logger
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

    /** The message of the event with the messages of its throwable and of every cause, as a stack trace prints them. */
    fun ILoggingEvent.rendered(): String =
        formattedMessage + " | " + generateSequence(throwableProxy) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

    /** Fails unless [marker] is in no event at INFO or above, and in at least one DEBUG event. */
    fun List<ILoggingEvent>.assertMarkerOnlyAtDebug(marker: String) {
        filter { it.level.isGreaterOrEqual(Level.INFO) }.forEach {
            check(!it.rendered().contains(marker)) { "$marker found at ${it.level}: ${it.rendered()}" }
            check(it.throwableProxy == null) { "a throwable was passed at ${it.level}: ${it.formattedMessage}" }
        }
        check(any { it.level == Level.DEBUG && it.rendered().contains(marker) }) { "$marker is at no DEBUG event" }
    }
}
