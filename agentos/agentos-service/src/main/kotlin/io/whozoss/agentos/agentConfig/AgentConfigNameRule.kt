package io.whozoss.agentos.agentConfig

import io.whozoss.agentos.caseEvent.ALL_MENTION_HANDLE

/**
 * Naming rule of WZ-36434 for agent configs: the name may only contain `A-Z`, `a-z`, `0-9`, `-` and `_`,
 * with at least one character. The name `all` (any case) is reserved: it is the `@all` mention of a shared case.
 *
 * The same rules are mirrored in the frontend (`AGENT_NAME` and the reserved-name check in `naming.validators.ts`);
 * keep both in sync. The submitted value is never echoed in [MESSAGE] or [RESERVED_MESSAGE].
 */
internal object AgentConfigNameRule {
    private val PATTERN = Regex("^[A-Za-z0-9_-]+$")

    const val MESSAGE = "Invalid name for field 'name': only A-Z, a-z, 0-9, '-' and '_' are allowed."

    const val RESERVED_MESSAGE = "Invalid name for field 'name': 'all' is reserved for mentioning every member of a case."

    fun isValid(name: String): Boolean = PATTERN.matches(name)

    fun isReserved(name: String): Boolean = name.equals(ALL_MENTION_HANDLE, ignoreCase = true)
}
