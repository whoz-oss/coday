package io.whozoss.agentos.sdk.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.slf4j.LoggerFactory

class SafeLoggingSpec :
    StringSpec({
        val marker = "SECRET-MARKER"
        val loggerName = "io.whozoss.agentos.sdk.logging.SafeLoggingSpec.subject"
        val subject = LoggerFactory.getLogger(loggerName)

        fun ILoggingEvent.rendered(): String =
            formattedMessage + " | " + generateSequence(throwableProxy) { it.cause }.joinToString(" | ") { it.message.orEmpty() }

        fun capture(block: () -> Unit): List<ILoggingEvent> {
            val logger = LoggerFactory.getLogger(loggerName) as Logger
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

        fun failure() = IllegalStateException("prompt echoed: $marker", RuntimeException("cause $marker"))

        "warnSafe and errorSafe keep the message and the cause chain out of every event above DEBUG" {
            val events =
                capture {
                    subject.warnSafe(failure()) { "Operation failed for case 42" }
                    subject.errorSafe(failure()) { "Operation failed for case 42" }
                }

            val aboveDebug = events.filter { it.level.isGreaterOrEqual(Level.INFO) }
            aboveDebug.map { it.level } shouldBe listOf(Level.WARN, Level.ERROR)
            aboveDebug.forEach {
                it.rendered() shouldNotContain marker
                it.throwableProxy shouldBe null
                it.formattedMessage shouldContain "Operation failed for case 42 (IllegalStateException <- RuntimeException"
            }
        }

        "the exception message, its causes and the throwable stay available at DEBUG" {
            val events = capture { subject.errorSafe(failure()) { "Operation failed for case 42" } }

            val debug = events.single { it.level == Level.DEBUG }
            debug.rendered() shouldContain "prompt echoed: $marker"
            debug.rendered() shouldContain "cause $marker"
            (debug.throwableProxy != null) shouldBe true
        }

        "the detail is evaluated at DEBUG only and never reaches WARN or ERROR" {
            var evaluations = 0

            val events =
                capture {
                    subject.warnSafe(failure(), detail = { evaluations++.let { "/Users/jane.doe/file.txt" } }) { "Cannot read" }
                    subject.errorSafe(failure(), detail = { "/Users/jane.doe/file.txt" }) { "Cannot read" }
                }

            events.filter { it.level.isGreaterOrEqual(Level.INFO) }.forEach { it.rendered() shouldNotContain "jane.doe" }
            events.filter { it.level == Level.DEBUG }.forEach { it.rendered() shouldContain "/Users/jane.doe/file.txt" }
            evaluations shouldBe 1
        }

        "nothing is evaluated for a level that is off" {
            val logger = LoggerFactory.getLogger(loggerName) as Logger
            val previous = logger.level
            logger.level = Level.OFF
            var evaluations = 0
            try {
                subject.warnSafe(failure(), detail = { evaluations++ }) { evaluations++ }
                subject.errorSafe(failure(), detail = { evaluations++ }) { evaluations++ }
            } finally {
                logger.level = previous
            }

            evaluations shouldBe 0
        }

        "without an exception the message is logged as is, and the detail only at DEBUG" {
            val events = capture { subject.warnSafe(detail = { "reason: $marker" }) { "Document not available" } }

            val warn = events.single { it.level == Level.WARN }
            warn.formattedMessage shouldBe "Document not available"
            val debug = events.single { it.level == Level.DEBUG }
            debug.formattedMessage shouldBe "Document not available: reason: $marker"
            debug.throwableProxy shouldBe null
        }

        "without exception nor detail there is no DEBUG line repeating the WARN one" {
            val events = capture { subject.errorSafe { "Plain failure" } }

            events.map { it.level } shouldBe listOf(Level.ERROR)
        }

        "a custom description replaces the default one above DEBUG" {
            val events =
                capture { subject.warnSafe(failure(), describe = { "HTTP 429" }) { "Provider call failed" } }

            events.single { it.level == Level.WARN }.formattedMessage shouldBe "Provider call failed (HTTP 429)"
        }

        "safeDescription gives the class, the root class and the first frame of our own code" {
            val description = failure().safeDescription()

            description shouldContain "IllegalStateException <- RuntimeException"
            description shouldContain "at SafeLoggingSpec.kt:"
            description shouldNotContain marker
        }

        "classWithRoot is the class alone when the root is the same class, or there is no cause" {
            IllegalStateException("a").classWithRoot() shouldBe "IllegalStateException"
            IllegalStateException("a", IllegalStateException("b")).classWithRoot() shouldBe "IllegalStateException"
        }

        "classWithRoot terminates on a cause that points back to the exception" {
            val a = RuntimeException("a")
            val b = IllegalArgumentException("b", a)
            a.initCause(b)

            a.classWithRoot() shouldBe "RuntimeException <- IllegalArgumentException"
        }

        "classWithRoot stops at ten throwables of a long chain" {
            // top, then 8 RuntimeException, then a 10th that is a RuntimeException too, then deeper IllegalArgumentException
            val deep = (1..20).fold<Int, Throwable?>(null) { cause, _ -> IllegalArgumentException("deep", cause) }
            val shallow = (1..9).fold(deep) { cause, _ -> RuntimeException("mid", cause) }
            val top = IllegalStateException("top", shallow)

            top.classWithRoot() shouldBe "IllegalStateException <- RuntimeException"
        }

        "infoSafe logs the message and the class at INFO, without the exception message nor the throwable" {
            val events = capture { subject.infoSafe(failure()) { "Operation failed for case 42" } }

            val info = events.single { it.level == Level.INFO }
            info.rendered() shouldNotContain marker
            info.throwableProxy shouldBe null
            info.formattedMessage shouldContain "Operation failed for case 42 (IllegalStateException <- RuntimeException"
        }

        "infoSafe keeps the exception message and the throwable at DEBUG" {
            val events = capture { subject.infoSafe(failure()) { "Operation failed for case 42" } }

            val debug = events.single { it.level == Level.DEBUG }
            debug.rendered() shouldContain "prompt echoed: $marker"
            (debug.throwableProxy != null) shouldBe true
        }

        "urlForLog keeps scheme, host and port and masks the letters and digits of the path, query and fragment" {
            "https://user:pw@auth.example.com:8443/tenant-42/.well-known/oauth?token=s3cret#frag".urlForLog() shouldBe
                "https://auth.example.com:8443/xxxxxx-xx/.xxxx-xxxxx/xxxxx?xxxxx=xxxxxx#xxxx"
            "https://mcp.example.com".urlForLog() shouldBe "https://mcp.example.com"
            "https://h.io/".urlForLog() shouldBe "https://h.io/"
        }

        "urlForLog never shows the userinfo" {
            val rendered = "https://admin:$marker@h.io/a".urlForLog()

            rendered shouldBe "https://h.io/x"
            rendered shouldNotContain marker
        }

        "urlForLog gives a constant for a text that is not an absolute URL with a host" {
            "/just/a/path?token=secret".urlForLog() shouldBe INVALID_URL_FOR_LOG
            "mailto:someone@example.com".urlForLog() shouldBe INVALID_URL_FOR_LOG
            "https://exa mple.com/?token=secret".urlForLog() shouldBe INVALID_URL_FOR_LOG
        }

        "forLog gives the count and the first items, and says how many more" {
            (1..25).toList().forLog() shouldBe "25 item(s): 1, 2, 3, 4, 5, 6, 7, 8, 9, 10 (+15 more)"
            listOf("a", "b").forLog() shouldBe "2 item(s): a, b"
            emptyList<String>().forLog() shouldBe "0 item(s)"
            (1..5).toList().forLog(max = 2) shouldBe "5 item(s): 1, 2 (+3 more)"
        }

        "cutForLog keeps a short text and cuts a long one" {
            "short".cutForLog() shouldBe "short"
            ("x".repeat(600)).cutForLog().length shouldBe 501
            ("x".repeat(600)).cutForLog(max = 3) shouldBe "xxx\u2026"
        }
    })
