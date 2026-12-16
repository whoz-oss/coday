package io.whozoss.agentos.agent

/**
 * The fixed wording that tells an agent its case does not allow delegation
 * ([io.whozoss.agentos.caseFlow.Case.delegation] is false) although its own `subAgents` would.
 *
 * Without it, an agent whose instructions are written around delegation finds the tool missing with no reason given,
 * and tends to answer that it cannot do the work instead of doing it. The text is fixed and appended at the end, so a
 * run that is not concerned carries nothing and the cached prefix of the prompt stays unchanged.
 */
internal object DelegationDisabledNotice {
    /** Appends the notice to [instructions] when [applies], returns [instructions] as it is otherwise. */
    fun appendTo(
        instructions: String,
        applies: Boolean,
    ): String =
        if (!applies) {
            instructions
        } else {
            listOfNotNull(instructions.takeUnless { it.isBlank() }, BLOCK).joinToString(separator = "\n")
        }

    internal val BLOCK: String =
        "\n## Delegation disabled\n" +
            "Delegation to sub-agents is disabled in this case: you have no delegation tool. " +
            "Do the work yourself with your own tools, including what your instructions would hand to a sub-agent."
}
