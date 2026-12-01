package io.whozoss.agentos.sdk.api.case

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema

/**
 * An agent invited into a case as a silent observer (the "room"), as listed by `GET /api/cases/{caseId}/agents`.
 */
@Schema(name = "CaseInvitedAgentItem")
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseInvitedAgentItem(
    @field:Schema(description = "Exact name of the agent, as in its configuration.")
    val name: String,
    @field:Schema(
        description =
            "Description of the agent, read from its configuration. Null when the agent has none, or when it " +
                "is no longer available in the namespace of the case.",
        nullable = true,
    )
    val description: String? = null,
)
