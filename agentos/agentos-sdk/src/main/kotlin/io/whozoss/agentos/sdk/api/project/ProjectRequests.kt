package io.whozoss.agentos.sdk.api.project

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

/** Body of `POST /api/projects`. */
@Schema(name = "ProjectCreateRequest")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ProjectCreateRequest(
    val namespaceId: UUID,
    @field:Schema(description = "Required, trimmed, 1 to 100 characters, unique in the namespace (case-insensitive).")
    val name: String,
    @field:Schema(description = "Optional, at most 1000 characters.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
    val description: String? = null,
    @field:Schema(
        description = "Optional: PUBLIC when absent.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val visibility: ProjectVisibility = ProjectVisibility.PUBLIC,
)

/** Body of `PUT /api/projects/{id}`. */
@Schema(name = "ProjectUpdateRequest")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ProjectUpdateRequest(
    @field:Schema(description = "Required, trimmed, 1 to 100 characters, unique in the namespace (case-insensitive).")
    val name: String,
    @field:Schema(description = "Optional, at most 1000 characters.", requiredMode = Schema.RequiredMode.NOT_REQUIRED)
    val description: String? = null,
    @field:Schema(
        description = "Optional: when absent the current visibility is kept.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val visibility: ProjectVisibility? = null,
)

/** Body of `POST /api/projects/{id}/guests`: invites a user who holds no role on the namespace, as a MEMBER-only guest. */
@Schema(name = "ProjectGuestInviteRequest")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ProjectGuestInviteRequest(
    @field:Schema(description = "External id of the user to invite, usually their email. The user must already exist.")
    val externalId: String,
    @field:Schema(
        description =
            "Must be true: the caller acknowledges that the guest can read every case and every file of the " +
                "project, including anything the agents took from the namespace files and wrote there.",
    )
    val acknowledgedRisk: Boolean = false,
)
