package io.whozoss.factory.workflow.web

import io.swagger.v3.oas.annotations.media.Schema

@Schema(description = "Human decision on an exhausted correction budget")
data class CorrectionDecisionRequestDto(
    val namespaceId: String,
    val interactionId: String,
    val expectedRevision: Int,
    @field:Schema(allowableValues = ["continue_correction", "stop_correction", "recheck_ci"])
    val decision: String,
    @field:Schema(maxLength = 4000)
    val guidance: String? = null,
)
