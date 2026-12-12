package io.whozoss.agentos.sdk.api.project

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant
import java.util.UUID

/**
 * A project: a siloed sub-space of a namespace, with its own cases, files and memory.
 *
 * Not related to the Coday local project / worktree (#572, #573).
 *
 * [role], [guest], [canContribute] and [canAdminister] describe the caller, not the project.
 */
@Schema(name = "Project")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ProjectDto(
    val id: UUID,
    val namespaceId: UUID,
    val name: String,
    val description: String? = null,
    @field:Schema(description = "Who can see that the project exists. PUBLIC by default.")
    val visibility: ProjectVisibility = ProjectVisibility.PUBLIC,
    val created: Instant? = null,
    val modified: Instant? = null,
    @field:Schema(
        description = "The caller's effective role on the project: ADMIN (project admin, namespace admin or super-admin), MEMBER or null.",
        allowableValues = ["ADMIN", "MEMBER"],
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val role: String? = null,
    @field:Schema(
        description = "True when the caller is a guest of the project: a member with no role on the namespace.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val guest: Boolean = false,
    @field:Schema(
        description = "True when the caller can create cases and write files in the project (a member who is not a guest).",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val canContribute: Boolean = false,
    @field:Schema(
        description = "True when the caller can edit the project and manage its members.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val canAdminister: Boolean = false,
    @field:Schema(
        description = "True when the caller can delete the project: a project admin, a namespace admin or a super-admin.",
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val canDelete: Boolean = false,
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
)
