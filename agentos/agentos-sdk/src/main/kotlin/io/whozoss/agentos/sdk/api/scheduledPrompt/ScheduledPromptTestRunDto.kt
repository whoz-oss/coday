package io.whozoss.agentos.sdk.api.scheduledPrompt

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.databind.JsonNode
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull
import jakarta.validation.constraints.Size
import java.util.UUID

/**
 * Request body for `POST /api/scheduled-prompts/run-test`: a real run, on a small sample, of a scheduled prompt that
 * drives a LOOP agent, from what an unsaved form holds. The search runs and the loop starts REAL cases (at most
 * [maxCases]) whose conversations can be read. The scheduled prompt itself is not touched.
 *
 * **Namespace resolution:** provide exactly one of [namespaceId] or [namespaceExternalId], like
 * [ScheduledPromptEffectiveRequest].
 *
 * @param agentConfigId The LOOP agent of the scheduled prompt.
 * @param promptContent The content of the scheduled prompt: the scheduler sets it as `act.prompt` of the flow
 *   configuration at run time, and so does the test run.
 * @param flowConfiguration The flow configuration of the scheduled prompt, `{ search: { tool, params }, act: { agentName } }`.
 * @param name The name of the scheduled prompt, shown in the title of the case that holds the result. Optional.
 * @param maxCases The maximum number of cases the test run starts, between 1 and [MAX_CASES_LIMIT]. The run stops as
 *   soon as that many cases were started. Optional: [DEFAULT_MAX_CASES] when absent.
 */
@Schema(name = "ScheduledPromptTestRunRequest")
data class ScheduledPromptTestRunRequest(
    @field:Schema(types = ["string", "null"], format = "uuid")
    val namespaceId: UUID? = null,
    @field:Schema(types = ["string", "null"])
    val namespaceExternalId: String? = null,
    @field:NotNull(message = "agentConfigId must not be null")
    val agentConfigId: UUID,
    @field:NotBlank(message = "promptContent must not be blank")
    @field:Size(max = MAX_PROMPT_LENGTH, message = "promptContent must be at most $MAX_PROMPT_LENGTH characters")
    val promptContent: String,
    @field:Schema(
        ref = "#/components/schemas/JsonNode",
        description = "Flow configuration of the scheduled prompt, a JSON object: `{ search: { tool, params }, act: { agentName } }`.",
    )
    val flowConfiguration: JsonNode,
    @field:Size(max = MAX_NAME_LENGTH, message = "name must be at most $MAX_NAME_LENGTH characters")
    @field:Schema(types = ["string", "null"], description = "Name of the scheduled prompt, shown in the title of the case.")
    val name: String? = null,
    @field:Min(value = 1, message = "maxCases must be at least 1")
    @field:Max(value = MAX_CASES_LIMIT.toLong(), message = "maxCases must be at most $MAX_CASES_LIMIT")
    @field:Schema(
        types = ["integer", "null"],
        description = "Maximum number of cases the test run starts (1 to $MAX_CASES_LIMIT, $DEFAULT_MAX_CASES when absent).",
    )
    val maxCases: Int? = null,
) {
    @get:AssertTrue(message = "Provide exactly one of namespaceId or namespaceExternalId")
    @get:JsonIgnore
    val isNamespaceIdentifierValid: Boolean
        get() = (namespaceId == null) != (namespaceExternalId == null)

    /** A JSON object (a JSON null is not one), bounded: it is stored in the case. */
    @get:AssertTrue(
        message = "flowConfiguration must be a JSON object of at most $MAX_FLOW_CONFIGURATION_LENGTH characters",
    )
    @get:JsonIgnore
    val isFlowConfigurationValid: Boolean
        get() = flowConfiguration.isObject && flowConfiguration.toString().length <= MAX_FLOW_CONFIGURATION_LENGTH

    companion object {
        const val MAX_PROMPT_LENGTH = 4000
        const val MAX_NAME_LENGTH = 200
        const val MAX_FLOW_CONFIGURATION_LENGTH = 10_000

        /** Cases a test run starts at most when the request gives no [maxCases]. */
        const val DEFAULT_MAX_CASES = 5

        /** The highest [maxCases] a request may ask for. */
        const val MAX_CASES_LIMIT = 10
    }
}

/**
 * Response body for `POST /api/scheduled-prompts/run-test`.
 *
 * @param caseId The case that holds the run, which the caller can open like any case: the message that started it
 *   with the flow configuration, the search and start calls and their results, and the summary listing the ids of the
 *   cases that were started.
 * @param completed False when the run could not proceed (for example the search tool is not available to the loop
 *   agent) or failed midway: the case then holds the reason as a warning, which is also in [warnings]. Cases already
 *   started are real and keep running.
 * @param warnings Why the run could not proceed, when [completed] is false.
 */
@Schema(name = "ScheduledPromptTestRunResult")
data class ScheduledPromptTestRunResult(
    val caseId: UUID,
    val completed: Boolean = true,
    val warnings: List<String> = emptyList(),
)
