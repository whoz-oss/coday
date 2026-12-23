package io.whozoss.agentos.plugins.mcp

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class StderrTailUnitSpec :
    StringSpec({

        "keeps the lines in order" {
            val tail = StderrTail()

            tail.add("first")
            tail.add("second")

            tail.lines() shouldBe listOf("first", "second")
        }

        "keeps only the last 20 lines by default, the oldest dropping first" {
            val tail = StderrTail()

            (1..50).forEach { tail.add("line $it") }

            tail.lines() shouldHaveSize 20
            tail.lines().first() shouldBe "line 31"
            tail.lines().last() shouldBe "line 50"
        }

        "cuts each line to the limit" {
            val tail = StderrTail(maxLines = 5, maxLineChars = 10)

            tail.add("x".repeat(500))
            tail.add("short")

            tail.lines()[0] shouldBe "x".repeat(10) + "..."
            tail.lines()[1] shouldBe "short"
        }

        "cuts a line to 500 characters by default" {
            val tail = StderrTail()

            tail.add("y".repeat(5_000))

            tail.lines().single().length shouldBe 503
            tail.lines().single() shouldEndWith "..."
        }

        "is bounded and loses nothing it should keep under concurrent writers" {
            val tail = StderrTail(maxLines = 20)
            val start = CountDownLatch(1)
            val writers =
                (1..8).map { writer ->
                    thread {
                        start.await()
                        repeat(500) { tail.add("w$writer-$it") }
                    }
                }

            start.countDown()
            writers.forEach { it.join() }

            tail.lines() shouldHaveSize 20
        }

        "appendedTo leaves the message alone when the server wrote nothing" {
            StderrTail().appendedTo("Failed to initialise") shouldBe "Failed to initialise"
        }

        "appendedTo adds the kept lines after the message" {
            val tail = StderrTail()
            tail.add("Error: TOKEN is not set")
            tail.add("exiting")

            val text = tail.appendedTo("Failed to initialise")

            text shouldContain "Failed to initialise"
            text shouldContain "Server stderr (last 2 line(s))"
            text shouldContain "  Error: TOKEN is not set"
            text shouldContain "  exiting"
        }

        "rejects a non-positive bound" {
            shouldThrow<IllegalArgumentException> { StderrTail(maxLines = 0) }
            shouldThrow<IllegalArgumentException> { StderrTail(maxLineChars = 0) }
        }
    })
