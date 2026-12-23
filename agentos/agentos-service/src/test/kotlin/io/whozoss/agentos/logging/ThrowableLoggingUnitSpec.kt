package io.whozoss.agentos.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import mu.KLogging
import org.slf4j.LoggerFactory
import org.springframework.ai.retry.NonTransientAiException
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.reactive.function.client.WebClientResponseException

class ThrowableLoggingUnitSpec :
    StringSpec({
        val subject = object : KLogging() {}.logger

        fun ILoggingEvent.rendered(): String =
            formattedMessage + " | " + generateSequence(throwableProxy) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

        fun capture(block: () -> Unit): List<ILoggingEvent> {
            val logger = LoggerFactory.getLogger(subject.name) as Logger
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
            return appender.list
        }

        "warnSafe and errorSafe keep the message and the cause chain of the exception out of every event above DEBUG" {
            val failure = IllegalStateException("prompt echoed: SECRET-MARKER", RuntimeException("cause SECRET-MARKER"))

            val events =
                capture {
                    subject.warnSafe(failure) { "Operation failed for case 42" }
                    subject.errorSafe(failure) { "Operation failed for case 42" }
                }

            val aboveDebug = events.filter { it.level.isGreaterOrEqual(Level.INFO) }
            aboveDebug.map { it.level } shouldBe listOf(Level.WARN, Level.ERROR)
            aboveDebug.forEach {
                it.rendered() shouldNotContain "SECRET-MARKER"
                it.throwableProxy shouldBe null
                it.formattedMessage shouldContain "Operation failed for case 42"
                it.formattedMessage shouldContain "IllegalStateException"
            }
        }

        "the detail stays available at DEBUG: the exception message, its causes and the throwable" {
            val failure = IllegalStateException("prompt echoed: SECRET-MARKER", RuntimeException("cause SECRET-MARKER"))

            val events = capture { subject.errorSafe(failure) { "Operation failed for case 42" } }

            val debug = events.single { it.level == Level.DEBUG }
            debug.rendered() shouldContain "prompt echoed: SECRET-MARKER"
            debug.rendered() shouldContain "cause SECRET-MARKER"
            (debug.throwableProxy != null) shouldBe true
        }

        "the HTTP status of a provider failure stays visible above DEBUG, its body does not" {
            val response =
                WebClientResponseException.create(
                    HttpStatus.TOO_MANY_REQUESTS.value(),
                    "Too Many Requests",
                    HttpHeaders.EMPTY,
                    "{\"error\": \"echo of the prompt: SECRET-MARKER\"}".toByteArray(),
                    Charsets.UTF_8,
                )
            val failure = NonTransientAiException("429 from POST https://provider.example/v1", response)

            val events = capture { subject.warnSafe(failure) { "LLM call failed for case 42" } }

            val warn = events.single { it.level == Level.WARN }
            warn.formattedMessage shouldContain "HTTP 429"
            warn.formattedMessage shouldContain "NonTransientAiException"
            warn.rendered() shouldNotContain "SECRET-MARKER"
        }

        "the first line of our own code the failure went through is given, as a file and a line only" {
            val failure = IllegalStateException("boom")

            val events = capture { subject.errorSafe(failure) { "Operation failed" } }

            events.single { it.level == Level.ERROR }.formattedMessage shouldContain "at ThrowableLoggingUnitSpec.kt:"
        }

        "an exception without message nor status is described by its class" {
            val events = capture { subject.warnSafe(NoSuchElementException()) { "Lookup failed" } }

            events.single { it.level == Level.WARN }.formattedMessage shouldContain "Lookup failed (NoSuchElementException"
        }

        "infoSafe keeps the exception message out of the INFO event and a detail-only call reaches DEBUG" {
            val failure = IllegalStateException("prompt echoed: SECRET-MARKER")

            val events =
                capture {
                    subject.infoSafe(failure) { "Operation noted for case 42" }
                    subject.warnSafe(detail = { "raw: SECRET-MARKER" }) { "No exception" }
                }

            val info = events.single { it.level == Level.INFO }
            info.rendered() shouldNotContain "SECRET-MARKER"
            info.throwableProxy shouldBe null
            info.formattedMessage shouldContain "Operation noted for case 42 (IllegalStateException"
            events.single { it.level == Level.WARN }.formattedMessage shouldBe "No exception"
            events.last { it.level == Level.DEBUG }.rendered() shouldContain "raw: SECRET-MARKER"
        }

        "the detail (a path, a URL) is evaluated at DEBUG only and never reaches WARN or ERROR" {
            var evaluations = 0
            val failure = java.io.IOException("cannot read /Users/jane.doe/work/file.txt")
            val detail = {
                evaluations++
                "/Users/jane.doe/work/file.txt"
            }

            val events =
                capture {
                    subject.warnSafe(failure, detail = detail) { "Cannot read a file" }
                    subject.errorSafe(failure, detail = { "/Users/jane.doe/work/file.txt" }) { "Cannot read a file" }
                }

            events.filter { it.level.isGreaterOrEqual(Level.INFO) }.forEach { it.rendered() shouldNotContain "jane.doe" }
            events.filter { it.level == Level.DEBUG }.forEach { it.rendered() shouldContain "/Users/jane.doe/work/file.txt" }
            evaluations shouldBe 1
        }
    })
