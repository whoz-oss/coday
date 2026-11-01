package io.whozoss.durable.pipeline

/**
 * Masks personal data and secrets in log text before it is stored, judged or shown. Runs in code,
 * before any LLM call: the judge and the Factory agents never see the raw values.
 */
object Scrubber {
    private val RULES: List<Pair<Regex, String>> = listOf(
        Regex("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9._~+/=-]{8,}") to "$1 <secret>",
        Regex("(?i)\\b(api[_-]?key|token|secret|password|passwd|pwd|authorization)\\b([\"']?\\s*[:=]\\s*[\"']?)[^\\s\"',;&]+") to "$1$2<secret>",
        Regex("\\beyJ[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{5,}\\b") to "<jwt>",
        Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}") to "<email>",
        Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b") to "<ip>",
        // Card-like / phone-like long digit runs (keeps short numbers such as HTTP codes).
        Regex("\\b(?:\\d[ -]?){12,19}\\b") to "<digits>",
    )

    fun scrub(text: String): String = RULES.fold(text) { acc, (regex, replacement) -> regex.replace(acc, replacement) }
}
