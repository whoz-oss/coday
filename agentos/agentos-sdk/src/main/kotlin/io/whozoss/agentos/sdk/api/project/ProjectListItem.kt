package io.whozoss.agentos.sdk.api.project

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

/**
 * What every member of a namespace sees of a project: its name and description, never its content.
 */
@Schema(name = "ProjectListItem")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ProjectListItem(
    val id: UUID,
    val namespaceId: UUID,
    val name: String,
    val description: String? = null,
    @field:Schema(
        description = "The caller's effective role on the project, or null when the caller has none.",
        allowableValues = ["ADMIN", "MEMBER"],
        requiredMode = Schema.RequiredMode.NOT_REQUIRED,
    )
    val role: String? = null,
    @field:Schema(description = "True when the caller can read the content of the project (cases, files).")
    val accessible: Boolean,
)
