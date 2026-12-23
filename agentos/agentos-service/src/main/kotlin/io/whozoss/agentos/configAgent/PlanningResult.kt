package io.whozoss.agentos.configAgent

sealed interface PlanningResult {
    data class Planned(
        val plan: ConfigChangePlan,
    ) : PlanningResult

    /** One message per offending operation (prefixed by its ref), so the LLM can fix its call. */
    data class Invalid(
        val errors: List<String>,
    ) : PlanningResult

    /** The proposal asks for something the platform does not let an agent do: not to be retried as is. */
    data class Refused(
        val reasons: List<String>,
        val errors: List<String> = emptyList(),
    ) : PlanningResult
}
