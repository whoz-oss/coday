package io.whozoss.agentos.sdk.api.project

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.swagger.v3.oas.annotations.media.Schema

/**
 * What deleting a project would remove, as answered by `GET /api/projects/{id}/deletion-preview`: the figures a client
 * shows before it asks to delete. Nothing is changed by asking.
 *
 * A project with a running or pending case cannot be deleted: [runningCases] names (at most 20) the cases to stop first.
 */
@Schema(name = "ProjectDeletionPreview")
@JsonIgnoreProperties(ignoreUnknown = true)
data class ProjectDeletionPreview(
    @field:Schema(description = "Cases of the project that would be deleted, sub-cases included.")
    val caseCount: Int = 0,
    @field:Schema(description = "Cases of the project that are running or waiting to run: the project cannot be deleted while any exists.")
    val runningCaseCount: Int = 0,
    @field:Schema(description = "The running or pending cases, at most 20.")
    val runningCases: List<ReferencingCase> = emptyList(),
    @field:Schema(description = "Members of the project who hold a role on its namespace; they lose their role on the project.")
    val memberCount: Int = 0,
    @field:Schema(description = "Guests of the project (no role on its namespace); they lose their only access.")
    val guestCount: Int = 0,
    @field:Schema(description = "Files of the project files, which would be permanently deleted.")
    val fileCount: Int = 0,
    @field:Schema(description = "Folders of the project files, which would be permanently deleted.")
    val folderCount: Int = 0,
)
