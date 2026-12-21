package io.whozoss.agentos.sdk.api.project

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema
import java.util.UUID

/**
 * A project the caller holds a direct relation on, whatever its namespace: the entry point of a guest, who sees no
 * namespace.
 */
@Schema(name = "MyProjectItem")
@JsonIgnoreProperties(ignoreUnknown = true)
data class MyProjectItem(
    val id: UUID,
    val namespaceId: UUID,
    val namespaceName: String,
    val name: String,
    val description: String? = null,
    @field:Schema(description = "Who can see that the project exists. PUBLIC by default.")
    val visibility: ProjectVisibility = ProjectVisibility.PUBLIC,
    @field:Schema(description = "The caller's direct role on the project.", allowableValues = ["ADMIN", "MEMBER"])
    val role: String,
    @field:Schema(description = "True when the caller holds no role on the namespace of the project.")
    val guest: Boolean = false,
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
