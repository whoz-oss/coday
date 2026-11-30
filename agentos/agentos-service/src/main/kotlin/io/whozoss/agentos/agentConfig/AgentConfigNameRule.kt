package io.whozoss.agentos.agentConfig

/**
 * Naming rule of WZ-36434 for agent configs: the name may only contain `A-Z`, `a-z`, `0-9`, `-` and `_`,
 * with at least one character.
 *
 * The same pattern is mirrored in the frontend (`AGENT_NAME` in `naming.validators.ts`); keep both in sync.
 * The submitted value is never echoed in [MESSAGE].
 */
internal object AgentConfigNameRule {
    private val PATTERN = Regex("^[A-Za-z0-9_-]+$")

    const val MESSAGE = "Invalid name for field 'name': only A-Z, a-z, 0-9, '-' and '_' are allowed."

    fun isValid(name: String): Boolean = PATTERN.matches(name)
}
