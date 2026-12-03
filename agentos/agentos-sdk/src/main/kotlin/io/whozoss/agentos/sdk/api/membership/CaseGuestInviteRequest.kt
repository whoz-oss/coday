package io.whozoss.agentos.sdk.api.membership

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema

/**
 * Body of `POST /api/cases/{id}/guests`: invites a user who may hold no role on the case's namespace to a case,
 * as a MEMBER-only guest.
 */
@Schema(name = "CaseGuestInviteRequest")
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseGuestInviteRequest(
    @field:Schema(description = "External id of the user to invite, usually their email. The user must already exist.")
    val externalId: String,
    @field:Schema(
        description =
            "Must be true: the caller acknowledges that the guest can read the whole conversation and the case " +
                "files, including anything the agents took from the namespace files.",
    )
    val acknowledgedNamespaceRisk: Boolean = false,
)
