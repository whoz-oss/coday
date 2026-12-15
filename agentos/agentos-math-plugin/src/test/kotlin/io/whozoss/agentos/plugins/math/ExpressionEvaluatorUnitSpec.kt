package io.whozoss.agentos.plugins.math

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.math.BigDecimal
import java.math.MathContext

private val defaultEvaluator = ExpressionEvaluator()

private fun evaluate(
    expression: String,
    subject: ExpressionEvaluator = defaultEvaluator,
): BigDecimal = subject.evaluate(expression)

/** Numeric equality, whatever the scale: 2.0 equals 2. */
private infix fun String.shouldEvaluateTo(expected: String) {
    evaluate(this).compareTo(BigDecimal(expected)) shouldBe 0
}

class ExpressionEvaluatorUnitSpec :
    StringSpec({

        // --- arithmetic ---

        "multiplication binds tighter than addition" {
            "1 + 2 * 3" shouldEvaluateTo "7"
        }

        "parentheses change the order" {
            "(1 + 2) * 3" shouldEvaluateTo "9"
        }

        "decimal addition is exact" {
            "0.1 + 0.2" shouldEvaluateTo "0.3"
        }

        "division gives a decimal result" {
            "10 / 4" shouldEvaluateTo "2.5"
        }

        "division is rounded to 34 significant digits by default" {
            evaluate("1 / 3").precision() shouldBe 34
        }

        "division is rounded to the given precision" {
            evaluate("1 / 3", ExpressionEvaluator(MathContext(5))).precision() shouldBe 5
        }

        "remainder" {
            "7 % 3" shouldEvaluateTo "1"
        }

        "subtraction is left-associative" {
            "10 - 4 - 3" shouldEvaluateTo "3"
        }

        "unary plus and minus" {
            "+3 - -2" shouldEvaluateTo "5"
        }

        "power is right-associative" {
            "2 ^ 3 ^ 2" shouldEvaluateTo "512"
        }

        "power binds tighter than unary minus" {
            "-2 ^ 2" shouldEvaluateTo "-4"
        }

        "negative exponent" {
            "2 ^ -1" shouldEvaluateTo "0.5"
        }

        "fractional exponent" {
            "4 ^ 0.5" shouldEvaluateTo "2"
        }

        // --- numbers, constants, whitespace ---

        "numbers with leading dot and exponent" {
            "1e3 + .5" shouldEvaluateTo "1000.5"
        }

        "signed exponent" {
            "2E-2 * 100" shouldEvaluateTo "2"
        }

        "whitespace is ignored" {
            "  1+\t2 *\n3  " shouldEvaluateTo "7"
        }

        "constants pi and e, in any case" {
            evaluate("pi").toDouble() shouldBe Math.PI
            evaluate("PI").toDouble() shouldBe Math.PI
            evaluate("E").toDouble() shouldBe Math.E
        }

        // --- functions ---

        "sqrt" {
            "sqrt(16)" shouldEvaluateTo "4"
        }

        "abs" {
            "abs(-3.5)" shouldEvaluateTo "3.5"
        }

        "round rounds half up" {
            "round(2.5)" shouldEvaluateTo "3"
        }

        "floor" {
            "floor(-1.5)" shouldEvaluateTo "-2"
        }

        "ceil" {
            "ceil(1.2)" shouldEvaluateTo "2"
        }

        "min" {
            "min(3, 1, 2)" shouldEvaluateTo "1"
        }

        "max" {
            "max(3, 1, 2)" shouldEvaluateTo "3"
        }

        "natural logarithm and exponential" {
            "ln(e)" shouldEvaluateTo "1"
            evaluate("exp(0)").compareTo(BigDecimal.ONE) shouldBe 0
        }

        "decimal logarithm" {
            "log10(1000)" shouldEvaluateTo "3"
        }

        "trigonometric functions" {
            "sin(0)" shouldEvaluateTo "0"
            "cos(0)" shouldEvaluateTo "1"
            "tan(0)" shouldEvaluateTo "0"
        }

        "functions are case-insensitive and nest" {
            "MAX(Sqrt(9), abs(-2)) * 2" shouldEvaluateTo "6"
        }

        // --- computation errors ---

        "division by zero" {
            shouldThrow<ArithmeticException> { evaluate("1 / 0") }.message shouldContain "zero"
        }

        "remainder by zero" {
            shouldThrow<ArithmeticException> { evaluate("5 % 0") }
        }

        "square root of a negative number" {
            shouldThrow<ArithmeticException> { evaluate("sqrt(-1)") }
        }

        "logarithm of zero" {
            shouldThrow<ArithmeticException> { evaluate("ln(0)") }
            shouldThrow<ArithmeticException> { evaluate("log10(-5)") }
        }

        "integer power works with a very low precision" {
            evaluate("2 ^ 10", ExpressionEvaluator(MathContext(1))).compareTo(BigDecimal(1000)) shouldBe 0
        }

        "integer exponent beyond the bound" {
            shouldThrow<ArithmeticException> { evaluate("2 ^ 100000") }
        }

        "non-finite double result" {
            shouldThrow<ArithmeticException> { evaluate("(-8) ^ 0.5") }
        }

        "result out of range" {
            shouldThrow<ArithmeticException> { evaluate("1e99999 * 10") }
            shouldThrow<ArithmeticException> { evaluate("1e99999999 * 10") }
        }

        // --- syntax errors ---

        "dangling operator" {
            shouldThrow<ExpressionException> { evaluate("1 +") }.message shouldContain "position"
        }

        "unclosed parenthesis" {
            shouldThrow<ExpressionException> { evaluate("(1") }
        }

        "unmatched closing parenthesis" {
            shouldThrow<ExpressionException> { evaluate("1)") }.message shouldContain "position 2"
        }

        "unknown function and identifier" {
            shouldThrow<ExpressionException> { evaluate("foo(1)") }.message shouldContain "foo"
            shouldThrow<ExpressionException> { evaluate("foo + 1") }.message shouldContain "foo"
        }

        "wrong argument count" {
            shouldThrow<ExpressionException> { evaluate("sqrt(1, 2)") }
            shouldThrow<ExpressionException> { evaluate("min()") }
        }

        "two numbers in a row" {
            shouldThrow<ExpressionException> { evaluate("2 3") }
        }

        "lone dot is not a number" {
            shouldThrow<ExpressionException> { evaluate("1 + .") }
        }

        "empty and blank expressions" {
            shouldThrow<ExpressionException> { evaluate("") }
            shouldThrow<ExpressionException> { evaluate("   ") }
        }

        // --- bounds ---

        "expression longer than the default limit of 10000 characters" {
            val tooLong = "1" + "+1".repeat(4999) + "  "
            tooLong.length shouldBe 10_001
            val message = shouldThrow<ExpressionException> { evaluate(tooLong) }.message
            message shouldContain "too long"
            message shouldContain "max 10000"
        }

        "expression of exactly 10000 characters is accepted" {
            val atTheLimit = "1" + "+1".repeat(4999) + " "
            atTheLimit.length shouldBe 10_000
            evaluate(atTheLimit).compareTo(BigDecimal(5000)) shouldBe 0
        }

        "expression of about 6000 characters is accepted by default" {
            val sixThousand = "1" + " + 1".repeat(1500)
            sixThousand.length shouldBe 6001
            evaluate(sixThousand).compareTo(BigDecimal(1501)) shouldBe 0
        }

        "custom limit accepts an expression of exactly that length" {
            val atTheLimit = "1" + "+1".repeat(24) + " "
            atTheLimit.length shouldBe 50
            evaluate(atTheLimit, ExpressionEvaluator(maxLength = 50)).compareTo(BigDecimal(25)) shouldBe 0
        }

        "custom limit rejects an expression one character over and states the limit" {
            val tooLong = "1" + "+1".repeat(24) + "  "
            tooLong.length shouldBe 51
            val message = shouldThrow<ExpressionException> { evaluate(tooLong, ExpressionEvaluator(maxLength = 50)) }.message
            message shouldContain "too long"
            message shouldContain "max 50"
        }

        "nesting beyond 100 levels" {
            val tooDeep = "(".repeat(101) + "1" + ")".repeat(101)
            shouldThrow<ExpressionException> { evaluate(tooDeep) }.message shouldContain "nested"
        }

        "nesting of 100 levels is accepted" {
            val atTheLimit = "(".repeat(100) + "1" + ")".repeat(100)
            atTheLimit shouldEvaluateTo "1"
        }

        "long chain of unary minus is bounded" {
            shouldThrow<ExpressionException> { evaluate("-".repeat(500) + "1") }
        }
    })
