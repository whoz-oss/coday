package io.whozoss.agentos.plugins.math

import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.sin
import kotlin.math.tan

/**
 * The expression is not valid arithmetic: syntax error, unknown identifier, wrong argument count, too long or nested
 * too deeply. The message carries the 1-based position of the problem when there is one.
 */
class ExpressionException(
    message: String,
) : IllegalArgumentException(message)

/**
 * Evaluates an arithmetic expression, exactly and safely: a hand-written recursive-descent parser, no script engine,
 * no reflection, no side effect.
 *
 * Grammar (lowest to highest precedence):
 * ```
 * expr    := term (('+' | '-') term)*
 * term    := unary (('*' | '/' | '%') unary)*
 * unary   := ('+' | '-') unary | power
 * power   := primary ('^' unary)?          right-associative, so -2^2 is -4 and 2^-1 is 0.5
 * primary := number | '(' expr ')' | identifier ['(' expr (',' expr)* ')']
 * ```
 *
 * Additions, subtractions, multiplications, divisions, remainders and integer powers are computed in [BigDecimal]
 * rounded to [mathContext], so `0.1 + 0.2` is exactly `0.3`. Transcendental functions and non-integer powers go
 * through `double` and are converted back.
 *
 * Failures are reported with two exception families: [ExpressionException] when the text is not a valid expression,
 * [ArithmeticException] when it is valid but cannot be computed (division by zero, square root of a negative number,
 * result out of range...).
 *
 * The evaluation is bounded whatever the input: length, nesting depth, integer exponent and magnitude of every
 * intermediate result are capped. The length cap is [maxLength] characters ([DEFAULT_MAX_LENGTH] by default, and the
 * integration config cannot raise it beyond [MAX_LENGTH_CEILING]).
 */
class ExpressionEvaluator(
    private val mathContext: MathContext = MathContext(DEFAULT_PRECISION),
    private val maxLength: Int = DEFAULT_MAX_LENGTH,
) {
    private val unaryFunctions: Map<String, (BigDecimal) -> BigDecimal> =
        mapOf(
            "sqrt" to { x: BigDecimal -> squareRoot(x) },
            "abs" to { x: BigDecimal -> x.abs() },
            "round" to { x: BigDecimal -> roundToInteger(x, RoundingMode.HALF_UP) },
            "floor" to { x: BigDecimal -> roundToInteger(x, RoundingMode.FLOOR) },
            "ceil" to { x: BigDecimal -> roundToInteger(x, RoundingMode.CEILING) },
            "ln" to { x: BigDecimal -> naturalLog(x) },
            "log10" to { x: BigDecimal -> decimalLog(x) },
            "exp" to { x: BigDecimal -> fromDouble(exp(x.toDouble())) },
            "sin" to { x: BigDecimal -> fromDouble(sin(x.toDouble())) },
            "cos" to { x: BigDecimal -> fromDouble(cos(x.toDouble())) },
            "tan" to { x: BigDecimal -> fromDouble(tan(x.toDouble())) },
        )

    private val constants: Map<String, BigDecimal> =
        mapOf(
            "pi" to BigDecimal(PI_DIGITS).round(mathContext),
            "e" to BigDecimal(E_DIGITS).round(mathContext),
        )

    /**
     * @throws ExpressionException when [expression] is not a valid expression
     * @throws ArithmeticException when it is valid but cannot be computed
     */
    fun evaluate(expression: String): BigDecimal {
        when {
            expression.isBlank() -> throw ExpressionException("Expression is empty")
            expression.length > maxLength ->
                throw ExpressionException("Expression is too long (${expression.length} characters, max $maxLength)")
        }
        return Parser(expression).parse()
    }

    private inner class Parser(
        private val text: String,
    ) {
        private var pos = 0
        private var depth = 0

        fun parse(): BigDecimal {
            val value = parseExpression()
            peek()
            when {
                pos < text.length -> throw unexpected()
            }
            return value
        }

        private fun parseExpression(): BigDecimal {
            var left = parseTerm()
            var operator = peek()
            while (operator == '+' || operator == '-') {
                pos++
                val right = parseTerm()
                left =
                    checked(
                        when (operator) {
                            '+' -> left.add(right, mathContext)
                            else -> left.subtract(right, mathContext)
                        },
                    )
                operator = peek()
            }
            return left
        }

        private fun parseTerm(): BigDecimal {
            var left = parseUnary()
            var operator = peek()
            while (operator == '*' || operator == '/' || operator == '%') {
                pos++
                val right = parseUnary()
                left =
                    checked(
                        when (operator) {
                            '*' -> left.multiply(right, mathContext)
                            '/' -> divide(left, right)
                            else -> remainder(left, right)
                        },
                    )
                operator = peek()
            }
            return left
        }

        private fun parseUnary(): BigDecimal =
            when (peek()) {
                '+' -> {
                    pos++
                    nested { parseUnary() }
                }
                '-' -> {
                    pos++
                    nested { parseUnary().negate() }
                }
                else -> parsePower()
            }

        private fun parsePower(): BigDecimal {
            val base = parsePrimary()
            return when (peek()) {
                '^' -> {
                    pos++
                    val exponent = nested { parseUnary() }
                    checked(power(base, exponent))
                }
                else -> base
            }
        }

        private fun parsePrimary(): BigDecimal {
            val current = peek() ?: throw unexpected()
            return when {
                current.isAsciiDigit() || current == '.' -> parseNumber()
                current == '(' -> {
                    pos++
                    val value = nested { parseExpression() }
                    expect(')')
                    value
                }
                current.isLetter() -> parseIdentifier()
                else -> throw unexpected()
            }
        }

        private fun parseNumber(): BigDecimal {
            val start = pos
            skipDigits()
            when {
                text.getOrNull(pos) == '.' -> {
                    pos++
                    skipDigits()
                }
            }
            when {
                text.substring(start, pos).none { it.isAsciiDigit() } -> throw fail("Invalid number", start)
            }
            when {
                hasExponent() -> {
                    pos++
                    when (text[pos]) {
                        '+', '-' -> pos++
                    }
                    skipDigits()
                }
            }
            val value =
                try {
                    BigDecimal(text.substring(start, pos))
                } catch (e: NumberFormatException) {
                    throw ArithmeticException("Number out of range at position ${start + 1}")
                }
            return checked(value.round(mathContext))
        }

        /** True when the number being read continues with an exponent such as `e3`, `E-2` or `e+10`. */
        private fun hasExponent(): Boolean {
            val marker = text.getOrNull(pos)
            val next = text.getOrNull(pos + 1)
            val afterSign = text.getOrNull(pos + 2)
            val signedDigits = (next == '+' || next == '-') && afterSign.isAsciiDigit()
            return (marker == 'e' || marker == 'E') && (next.isAsciiDigit() || signedDigits)
        }

        private fun parseIdentifier(): BigDecimal {
            val start = pos
            while (pos < text.length && (text[pos].isLetterOrDigit() || text[pos] == '_')) pos++
            val name = text.substring(start, pos).lowercase()
            return when (peek()) {
                '(' -> parseCall(name, start)
                else -> constants[name] ?: throw fail("Unknown identifier '$name'", start)
            }
        }

        private fun parseCall(
            name: String,
            start: Int,
        ): BigDecimal {
            when {
                name !in unaryFunctions && name !in VARIADIC_FUNCTIONS -> throw fail("Unknown function '$name'", start)
            }
            pos++
            val arguments = nested { parseArguments() }
            return when (name) {
                "min" -> arguments.reduce { a, b -> if (a <= b) a else b }
                "max" -> arguments.reduce { a, b -> if (a >= b) a else b }
                else ->
                    when (arguments.size) {
                        1 -> checked(unaryFunctions.getValue(name)(arguments[0]))
                        else -> throw fail("Function '$name' expects 1 argument but got ${arguments.size}", start)
                    }
            }
        }

        private fun parseArguments(): List<BigDecimal> {
            val arguments = mutableListOf(parseExpression())
            while (peek() == ',') {
                pos++
                arguments.add(parseExpression())
            }
            expect(')')
            return arguments
        }

        private fun expect(expected: Char) {
            when (peek()) {
                expected -> pos++
                else -> throw fail("Expected '$expected'")
            }
        }

        /** Runs [block] one nesting level deeper, failing when the expression nests too deeply. */
        private fun <T> nested(block: () -> T): T {
            depth++
            return try {
                when {
                    depth > MAX_DEPTH -> throw ExpressionException("Expression is nested too deeply (max $MAX_DEPTH levels)")
                    else -> block()
                }
            } finally {
                depth--
            }
        }

        /** Skips the whitespace and returns the next character without consuming it, null at the end. */
        private fun peek(): Char? {
            while (pos < text.length && text[pos].isWhitespace()) pos++
            return text.getOrNull(pos)
        }

        private fun skipDigits() {
            while (pos < text.length && text[pos].isAsciiDigit()) pos++
        }

        private fun unexpected(): ExpressionException =
            when (val current = text.getOrNull(pos)) {
                null -> fail("Unexpected end of expression")
                else -> fail("Unexpected '$current'")
            }

        private fun fail(
            message: String,
            at: Int = pos,
        ): ExpressionException = ExpressionException("$message at position ${at + 1}")
    }

    private fun divide(
        dividend: BigDecimal,
        divisor: BigDecimal,
    ): BigDecimal =
        when {
            divisor.signum() == 0 -> throw ArithmeticException("Division by zero")
            else -> dividend.divide(divisor, mathContext)
        }

    /** The remainder keeps the sign of the dividend, and its integer quotient must fit in the precision. */
    private fun remainder(
        dividend: BigDecimal,
        divisor: BigDecimal,
    ): BigDecimal =
        when {
            divisor.signum() == 0 -> throw ArithmeticException("Remainder by zero")
            else -> dividend.remainder(divisor, mathContext)
        }

    private fun power(
        base: BigDecimal,
        exponent: BigDecimal,
    ): BigDecimal =
        when {
            !isInteger(exponent) -> fromDouble(Math.pow(base.toDouble(), exponent.toDouble()))
            exponent.abs() > MAX_EXPONENT -> throw ArithmeticException("Exponent too large (max $MAX_EXPONENT in absolute value)")
            // BigDecimal.pow refuses an exponent with more digits than the precision: compute wide, then round
            else -> base.pow(exponent.intValueExact(), MathContext(maxOf(mathContext.precision, EXPONENT_DIGITS))).round(mathContext)
        }

    private fun isInteger(value: BigDecimal): Boolean = value.signum() == 0 || value.stripTrailingZeros().scale() <= 0

    private fun squareRoot(x: BigDecimal): BigDecimal =
        when {
            x.signum() < 0 -> throw ArithmeticException("Square root of a negative number")
            else -> x.sqrt(mathContext)
        }

    private fun naturalLog(x: BigDecimal): BigDecimal =
        when {
            x.signum() <= 0 -> throw ArithmeticException("Logarithm of a non-positive number")
            else -> fromDouble(ln(x.toDouble()))
        }

    private fun decimalLog(x: BigDecimal): BigDecimal =
        when {
            x.signum() <= 0 -> throw ArithmeticException("Logarithm of a non-positive number")
            else -> fromDouble(log10(x.toDouble()))
        }

    private fun roundToInteger(
        x: BigDecimal,
        mode: RoundingMode,
    ): BigDecimal =
        when {
            x.scale() <= 0 -> x
            else -> x.setScale(0, mode)
        }

    private fun fromDouble(value: Double): BigDecimal =
        when {
            value.isNaN() || value.isInfinite() -> throw ArithmeticException("Result is not a finite number")
            else -> BigDecimal(value.toString()).round(mathContext)
        }

    /**
     * Normalizes zero and refuses a magnitude beyond [MAX_MAGNITUDE] decimal digits, which keeps every later
     * operation (rounding, powers, conversions) cheap whatever the expression.
     */
    private fun checked(value: BigDecimal): BigDecimal {
        val magnitude = value.precision().toLong() - value.scale() - 1
        return when {
            value.signum() == 0 -> BigDecimal.ZERO
            abs(magnitude) > MAX_MAGNITUDE -> throw ArithmeticException("Result is out of range")
            else -> value
        }
    }

    private fun Char?.isAsciiDigit(): Boolean = this != null && this in '0'..'9'

    companion object {
        const val DEFAULT_PRECISION = 34
        const val DEFAULT_MAX_LENGTH = 10_000
        const val MAX_LENGTH_CEILING = 100_000
        const val MAX_DEPTH = 100
        const val MAX_MAGNITUDE = 99_999L

        private val MAX_EXPONENT = BigDecimal(9999)
        private const val EXPONENT_DIGITS = 4
        private val VARIADIC_FUNCTIONS = setOf("min", "max")

        private const val PI_DIGITS =
            "3.1415926535897932384626433832795028841971693993751058209749445923078164062862089986280348253421170679"
        private const val E_DIGITS =
            "2.7182818284590452353602874713526624977572470936999595749669676277240766303535475945713821785251664274"
    }
}
