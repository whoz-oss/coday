package io.whozoss.agentos.sdk.api.project

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

/**
 * What a member of a namespace sees of a project they can see: its name and description, never its content.
 * Private projects are listed only for the people who can see that they exist.
 */
@Schema(name = "ProjectListItem")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ProjectListItem(
    val id: UUID,
    val namespaceId: UUID,
    val name: String,
    val description: String? = null,
    @field:Schema(description = "Who can see that the project exists. PUBLIC by default.")
    val visibility: ProjectVisibility = ProjectVisibility.PUBLIC,
    @field:Schema(
        description = "The caller's effective role on the project, or null when the caller has none.",
        allowableValues = ["ADMIN", "MEMBER"],
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val role: String? = null,
    @field:Schema(description = "True when the caller can read the content of the project (cases, files).")
    val accessible: Boolean,
    @field:Schema(
        description = "True when the caller starred the project. Per user: another member sees their own flag.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val favorite: Boolean = false,
    @field:Schema(
        description = "True when the project is archived: it is listed under Archives and keeps working.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val archived: Boolean = false,
    @field:Schema(
        description =
            "Last modification of a case of the project, null when it has none or when the caller cannot read the project.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val lastActivityAt: Instant? = null,
)
