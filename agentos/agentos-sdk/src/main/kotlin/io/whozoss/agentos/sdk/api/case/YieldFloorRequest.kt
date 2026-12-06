package io.whozoss.agentos.sdk.api.case

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema

/**
 * Optional body of `POST /api/cases/{caseId}/hand-raises/{agentName}/yield-floor`.
 */
@Schema(name = "YieldFloorRequest")
@JsonIgnoreProperties(ignoreUnknown = true)
data class YieldFloorRequest(
    @field:Schema(
        description = "Optional guidance of the person giving the floor, appended to the message that invites the agent.",
        nullable = true,
    )
    val guidance: String? = null,
)
