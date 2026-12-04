package io.whozoss.agentos.caseEvent

/**
 * `errorType` of the results that the AgentLoop tool queue produces itself, as opposed to the results of the tools
 * it runs. A result carries the [name] of its code.
 */
enum class LoopToolErrorCode {
    /** The tool may have run but its result is lost. Replaying it could duplicate its effects. */
    OUTCOME_UNKNOWN,

    /** The deadline expired before the tool was invoked. */
    TIMEOUT,

    /** The turn stopped before a worker started the tool. */
    CANCELLED,
}
