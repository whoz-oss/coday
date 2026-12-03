package io.whozoss.agentos.sdk.api.membership

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

/**
 * A user of the platform who can be invited to a case as a guest (see `GET /api/cases/{id}/guest-candidates`).
 *
 * Deliberately minimal: nothing else of the user (admin flag, bio, preferences) is exposed.
 */
@Schema(name = "CaseGuestCandidate")
@JsonIgnoreProperties(ignoreUnknown = true)
data class CaseGuestCandidate(
    val id: UUID,
    @field:Schema(description = "External id of the user: what `POST /api/cases/{id}/guests` takes.")
    val externalId: String,
    val email: String,
    val firstname: String? = null,
    val lastname: String? = null,
)
