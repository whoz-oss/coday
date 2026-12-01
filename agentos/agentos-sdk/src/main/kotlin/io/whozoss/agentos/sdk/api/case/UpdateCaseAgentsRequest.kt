package io.whozoss.agentos.sdk.api.case

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema

/**
 * Body of `PUT /api/cases/{caseId}/agents`: replaces the agents invited into the case.
 */
@Schema(name = "UpdateCaseAgentsRequest")
@JsonIgnoreProperties(ignoreUnknown = true)
data class UpdateCaseAgentsRequest(
    @field:Schema(
        description =
            "The complete list of invited agents, by exact name. Replaces the current one: an empty list " +
                "empties the room. Duplicates are ignored, at most 10 agents, each of them must be available " +
                "to the caller in the namespace of the case.",
    )
    val agentNames: List<String>,
)
