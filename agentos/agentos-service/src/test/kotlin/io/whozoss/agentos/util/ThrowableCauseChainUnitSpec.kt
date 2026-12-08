package io.whozoss.agentos.util

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class ThrowableCauseChainUnitSpec : StringSpec({
    fun chain(size: Int): List<Throwable> =
        (1..size).reversed().fold(emptyList<Throwable>()) { causes, index ->
            listOf(RuntimeException("element $index", causes.firstOrNull())) + causes
        }

    "includes the root even when it has no cause" {
        val root = RuntimeException("root")

        root.causeChain().toList() shouldBe listOf(root)
    }

    "yields causes in order from the root" {
        val causes = chain(3)

        causes.first().causeChain().toList() shouldBe causes
    }

    "includes the tenth element but excludes the eleventh by default" {
        val ten = chain(10)
        val eleven = chain(11)

        ten.first().causeChain().toList() shouldBe ten
        eleven.first().causeChain().toList() shouldBe eleven.take(10)
    }

    "counts the root towards a custom depth" {
        val causes = chain(5)

        causes.first().causeChain(3).toList() shouldBe causes.take(3)
    }

    "rejects zero depth" {
        shouldThrow<IllegalArgumentException> { RuntimeException("root").causeChain(0) }
    }

    "stops at the first repeated throwable in a cycle" {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)

        a.causeChain().toList() shouldBe listOf(a, b)
    }
})
