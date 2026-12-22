package io.whozoss.agentos.agent.advanced

/**
 * Raw result of [RepetitionStep.detect]: the name of the most-repeated
 * (toolName, args) pair in the detection window and how many times it appeared.
 *
 * No policy is embedded here — the count is compared against thresholds by
 * [RepetitionStep.evaluate].
 */
data class ToolRepetition(val toolName: String, val count: Int)
