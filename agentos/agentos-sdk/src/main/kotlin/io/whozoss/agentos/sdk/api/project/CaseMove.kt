package io.whozoss.agentos.sdk.api.project

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import io.whozoss.agentos.sdk.api.membership.MemberItem
import java.util.UUID

/** Body of `POST /api/cases/{caseId}/move` and `POST /api/cases/{caseId}/move/preview`. */
@Schema(name = "CaseMoveRequest")
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseMoveRequest(
    @field:Schema(
        description = "Destination project of the case, or null for the namespace level.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val targetProjectId: UUID? = null,
)

/** What moving a case would do, so that the caller can confirm. Nothing is changed by the preview. */
@Schema(name = "CaseMovePreview")
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseMovePreview(
    val sourceProjectId: UUID? = null,
    val targetProjectId: UUID? = null,
    @field:Schema(description = "Warnings to show before the move, such as references that may break.")
    val warnings: List<String> = emptyList(),
    @field:Schema(description = "Direct members of the case who would lose their access to it.")
    val losingAccess: List<MemberItem> = emptyList(),
    @field:Schema(description = "Direct members of the case who hold no role on the namespace and would stay as case guests.")
    val keptAsCaseGuests: List<MemberItem> = emptyList(),
)
