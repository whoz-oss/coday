package io.whozoss.agentos.caseEvent

/** Lifecycle of the `LoopToolExecution` node of a queued AgentLoop tool call. It is stored by name. */
enum class LoopToolExecutionStatus {
    /** Waiting for a worker. */
    PENDING,

    /** Claimed by a worker. Once its lease lapses, another worker may claim it again. */
    RUNNING,

    DONE,
    FAILED,
    CANCELLED,
}
