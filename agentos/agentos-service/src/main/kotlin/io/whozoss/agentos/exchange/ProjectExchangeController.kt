package io.whozoss.agentos.exchange

import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.media.SchemaProperty
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.project.ProjectService
import io.whozoss.agentos.sdk.api.exchange.ExchangeCapability
import io.whozoss.agentos.sdk.api.exchange.ExchangeDeleteResponse
import io.whozoss.agentos.sdk.api.exchange.ExchangeDirectoryEntry
import io.whozoss.agentos.sdk.api.exchange.ExchangeDirectoryListing
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileContent
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileEntry
import io.whozoss.agentos.sdk.api.exchange.ExchangeManifest
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.security.declarative.HideOnAccessDenied
import io.whozoss.agentos.user.UserService
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.multipart.MultipartFile
import org.springframework.web.server.ResponseStatusException
import java.nio.file.Path
import java.util.UUID

/**
 * REST API of the files shared by the members of a project (`/api/projects/{projectId}/...`), the third exchange
 * scope. The same routes as the namespace tree of [ExchangeController], over the same operations
 * ([ExchangeScopeOperations]), rooted at [ExchangeStorageService.projectRoot].
 *
 * A standalone `@RestController` implementing no SDK interface: external consumers implement the SDK `*Api` interfaces,
 * and a new abstract method would break them.
 *
 * Authorization:
 * - reads gate on Project READ, with `@HideOnAccessDenied` (404 for a user with no relation on the project);
 * - writes gate on Project READ too, then on the right to **contribute** in the body (403 otherwise): a project MEMBER
 *   writes the project files, a guest never does. Project WRITE (admin) would be wrong here, since a plain member
 *   maintains the project memory.
 *
 * Every manifest and listing embeds the caller's [ExchangeCapability]: `READ_WRITE` when they contribute, `READ`
 * otherwise.
 */
@RestController
class ProjectExchangeController(
    private val exchangeStorageService: ExchangeStorageService,
    private val projectService: ProjectService,
    private val projectAccessPolicy: ProjectAccessPolicy,
    private val userService: UserService,
) {
    private val operations = ExchangeScopeOperations(exchangeStorageService)

    @GetMapping("/api/projects/{projectId}/files/manifest", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun getProjectFilesManifest(
        @PathVariable projectId: UUID,
    ): ExchangeManifest = operations.manifest(rootOf(projectId), ExchangeScope.PROJECT, capabilityOf(projectId))

    /** Browse one directory level of a project's shared files. */
    @GetMapping("/api/projects/{projectId}/files/directory", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun browseProjectFiles(
        @PathVariable projectId: UUID,
        @RequestParam(required = false, defaultValue = "") path: String,
        @RequestParam(required = false, defaultValue = "0") page: Int,
        @RequestParam(required = false, defaultValue = "200") size: Int,
        @RequestParam(required = false, defaultValue = "NAME") sort: ExchangeDirectorySort,
    ): ExchangeDirectoryListing = operations.listing(rootOf(projectId), path, page, size, sort, capabilityOf(projectId))

    @GetMapping("/api/projects/{projectId}/files/content", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun getProjectFileContent(
        @PathVariable projectId: UUID,
        @RequestParam path: String,
    ): ExchangeFileContent = operations.content(rootOf(projectId), path)

    @GetMapping("/api/projects/{projectId}/files/download", produces = [MediaType.APPLICATION_OCTET_STREAM_VALUE])
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun downloadProjectFile(
        @PathVariable projectId: UUID,
        @RequestParam path: String,
    ): ResponseEntity<ByteArray> = operations.download(rootOf(projectId), path)

    @SwaggerRequestBody(
        content = [
            Content(
                mediaType = MediaType.MULTIPART_FORM_DATA_VALUE,
                schema = Schema(type = "object", requiredProperties = ["file"]),
                schemaProperties = [SchemaProperty(name = "file", schema = Schema(type = "string", format = "binary"))],
            ),
        ],
    )
    @PostMapping(
        "/api/projects/{projectId}/files",
        consumes = [MediaType.MULTIPART_FORM_DATA_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun uploadProjectFile(
        @PathVariable projectId: UUID,
        @RequestParam("file") file: MultipartFile,
        @Parameter(name = "path", `in` = ParameterIn.QUERY, description = "Folder to upload into; the scope root when blank.")
        @RequestParam("path", required = false, defaultValue = "") path: String,
    ): ExchangeFileEntry {
        requireContributor(projectId)
        return operations.upload(rootOf(projectId), ExchangeScope.PROJECT, file, path, "project $projectId")
    }

    @DeleteMapping("/api/projects/{projectId}/files", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun deleteProjectFile(
        @PathVariable projectId: UUID,
        @RequestParam path: String,
    ): ExchangeDeleteResponse {
        requireContributor(projectId)
        return operations.delete(rootOf(projectId), path, "project $projectId")
    }

    /** Replace the text of an existing project file (the exchange editor's save). */
    @PutMapping(
        "/api/projects/{projectId}/files/content",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun updateProjectFileContent(
        @PathVariable projectId: UUID,
        @RequestBody request: ExchangeFileUpdateRequest,
    ): ExchangeFileContent {
        requireContributor(projectId)
        return operations.update(rootOf(projectId), request, "project $projectId")
    }

    /** Create a folder in a project's shared files. Its parent must exist. */
    @PostMapping(
        "/api/projects/{projectId}/folders",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun createProjectFolder(
        @PathVariable projectId: UUID,
        @RequestBody request: ExchangeFolderCreateRequest,
    ): ExchangeDirectoryEntry {
        requireContributor(projectId)
        return operations.createFolder(rootOf(projectId), request, "project $projectId")
    }

    /** Move or rename a file or folder of a project's shared files. Create-only: an existing destination is a 409. */
    @PostMapping(
        "/api/projects/{projectId}/files/move",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun moveProjectFile(
        @PathVariable projectId: UUID,
        @RequestBody request: ExchangeMoveRequest,
    ): ExchangeDirectoryEntry {
        requireContributor(projectId)
        return operations.move(rootOf(projectId), request, "project $projectId")
    }

    /** What a project folder holds, for the confirmation shown before it is deleted. */
    @GetMapping("/api/projects/{projectId}/folders/summary", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun getProjectFolderSummary(
        @PathVariable projectId: UUID,
        @RequestParam path: String,
    ): ExchangeFolderSummary = operations.summary(rootOf(projectId), path)

    /** Delete a project folder and everything in it. Everything is checked before anything is removed. */
    @DeleteMapping("/api/projects/{projectId}/folders", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#projectId, 'Project', 'READ')")
    @HideOnAccessDenied
    fun deleteProjectFolder(
        @PathVariable projectId: UUID,
        @RequestParam path: String,
    ): ExchangeDeleteResponse {
        requireContributor(projectId)
        return operations.deleteFolder(rootOf(projectId), path, "project $projectId")
    }

    /** Where the files of this project live; 404 when the project does not exist. */
    private fun rootOf(projectId: UUID): Path {
        val project = projectService.findById(projectId) ?: throw ResourceNotFoundException("Project not found: $projectId")
        return exchangeStorageService.projectRoot(project.namespaceId, project.id)
    }

    /**
     * 403 for a reader who cannot write: a guest. The reader's existence is not hidden, they already read the project.
     *
     * ResponseStatusException, not AccessDeniedException: @HideOnAccessDenied on these routes would turn the latter into
     * a 404, hiding from the guest a project they do read.
     */
    private fun requireContributor(projectId: UUID) {
        if (!projectAccessPolicy.canContribute(userService.getCurrentUser().id, projectId)) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "No right to write the files of this project")
        }
    }

    private fun capabilityOf(projectId: UUID): ExchangeCapability =
        if (projectAccessPolicy.canContribute(userService.getCurrentUser().id, projectId)) {
            ExchangeCapability.READ_WRITE
        } else {
            ExchangeCapability.READ
        }
}
