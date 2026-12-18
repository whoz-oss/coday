package io.whozoss.agentos.exchange

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.enums.ParameterIn
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.media.SchemaProperty
import io.swagger.v3.oas.annotations.parameters.RequestBody as SwaggerRequestBody
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.sdk.api.exchange.ExchangeApi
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
import mu.KLogging
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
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
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.util.UUID

/**
 * REST API for the AgentOS file exchange: case-private and namespace-shared files.
 *
 * A standalone `@RestController` (no class-level `@RequestMapping`) so the case and
 * namespace resources keep their own URL trees (`/api/cases/...`, `/api/namespaces/...`).
 *
 * Implements [ExchangeApi] so external consumers can declare a Feign client against the SDK
 * interface. Spring MVC annotations (`@GetMapping`, `@PreAuthorize`, etc.) live here and are
 * intentionally absent from the interface.
 *
 * Authorization is declared per method via `@PreAuthorize`:
 * - case reads gate on Case READ, case writes on Case WRITE
 * - namespace reads gate on Namespace READ, namespace writes on Namespace WRITE (= namespace admin)
 *
 * Read (`GET`) endpoints carry [HideOnAccessDenied] so a denied check returns 404 (hide
 * existence) instead of 403, matching the read endpoints on the entity controllers.
 *
 * Every manifest embeds a server-computed [ExchangeCapability] (fail-closed). The caller
 * already holds READ (guaranteed by `@PreAuthorize`); the capability service upgrades to `READ_WRITE`
 * only when the permission model grants write. Clients must read `manifest.capability`
 * rather than infer it.
 */
@RestController
class ExchangeController(
    private val exchangeStorageService: ExchangeStorageService,
    private val caseService: CaseService,
    private val exchangeCapabilityService: ExchangeCapabilityService,
    private val userService: UserService,
    private val exchangeRootResolver: ExchangeRootResolver,
) : ExchangeApi {
    // ========================================
    // Case scope
    // ========================================

    @GetMapping("/api/cases/{caseId}/files/manifest", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    override fun getCaseFilesManifest(
        @PathVariable caseId: UUID,
    ): ExchangeManifest {
        val root = resolvedCase(caseId)
        val manifest = manifestFor(root.requireUsable(), ExchangeScope.CASE, EntityType.CASE, caseId)
        return if (root.ownerCaseId == caseId) manifest else manifest.copy(capability = sharedCapability(caseId, root))
    }

    /**
     * Browse one directory level of a case's files.
     *
     * Additive, and deliberately not part of the [ExchangeApi] contract: adding an abstract method
     * to an interface that external consumers implement would break them at startup.
     *
     * With [archive] (the path of a `.zip` file of the case), [path] is read inside the archive, which is
     * browsed read-only as if it were a folder.
     */
    @GetMapping("/api/cases/{caseId}/files/directory", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun browseCaseFiles(
        @PathVariable caseId: UUID,
        @RequestParam(required = false, defaultValue = "") path: String,
        @RequestParam(required = false, defaultValue = "0") page: Int,
        @RequestParam(required = false, defaultValue = "200") size: Int,
        @RequestParam(required = false, defaultValue = "NAME") sort: ExchangeDirectorySort,
        @RequestParam(required = false) archive: String?,
    ): ExchangeDirectoryListing {
        val root = resolvedCase(caseId)
        val listing = listingFor(root.requireUsable(), path, page, size, sort, EntityType.CASE, caseId, archive)
        return if (root.ownerCaseId == caseId) listing else listing.copy(capability = sharedCapability(caseId, root))
    }

    /**
     * The [ExchangeApi] read, kept without any mapping so the SDK contract and its operation id do not change.
     * The HTTP route is the overload with `archive` below. The check is repeated here because a call from
     * the overload to this method would not go through the security proxy.
     */
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    override fun getCaseFileContent(
        caseId: UUID,
        path: String,
    ): ExchangeFileContent = contentFor(caseRootFor(caseId), path, null)

    /**
     * Read the text of a case file, or, with [archive] (the path of a `.zip` file of the case), of an entry
     * of that archive. Additive, and deliberately not part of the [ExchangeApi] contract (same reasoning as
     * [browseCaseFiles]).
     */
    @GetMapping("/api/cases/{caseId}/files/content", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Read case exchange file content",
        description = "GET /api/cases/{caseId}/files/content — read the UTF-8 text content of a case exchange file.",
    )
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun getCaseFileContent(
        @PathVariable caseId: UUID,
        @RequestParam path: String,
        @RequestParam(required = false) archive: String?,
    ): ExchangeFileContent = contentFor(caseRootFor(caseId), path, archive)

    @GetMapping("/api/cases/{caseId}/files/download", produces = [MediaType.APPLICATION_OCTET_STREAM_VALUE])
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun downloadCaseFile(
        @PathVariable caseId: UUID,
        @RequestParam path: String,
        @RequestParam(required = false) archive: String?,
    ): ResponseEntity<ByteArray> = downloadFor(caseRootFor(caseId), path, archive)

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
        "/api/cases/{caseId}/files",
        consumes = [MediaType.MULTIPART_FORM_DATA_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun uploadCaseFile(
        @PathVariable caseId: UUID,
        @RequestParam("file") file: MultipartFile,
        @Parameter(name = "path", `in` = ParameterIn.QUERY, description = "Folder to upload into; the scope root when blank.")
        @RequestParam("path", required = false, defaultValue = "") path: String,
    ): ExchangeFileEntry =
        withFileMutation(caseId) { root -> uploadTo(root, ExchangeScope.CASE, file, path, "case $caseId") }

    @DeleteMapping("/api/cases/{caseId}/files", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    override fun deleteCaseFile(
        @PathVariable caseId: UUID,
        @RequestParam path: String,
    ): ExchangeDeleteResponse = withFileMutation(caseId) { root -> deleteFrom(root, path, "case $caseId") }

    /**
     * Replace the text of an existing case file (the exchange editor's save).
     *
     * Additive, and deliberately not part of the [ExchangeApi] contract (same reasoning as
     * [browseCaseFiles]). Not [HideOnAccessDenied]: like upload and delete, a denied write is a 403.
     */
    @PutMapping(
        "/api/cases/{caseId}/files/content",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun updateCaseFileContent(
        @PathVariable caseId: UUID,
        @RequestBody request: ExchangeFileUpdateRequest,
    ): ExchangeFileContent = withFileMutation(caseId) { root -> updateIn(root, request, "case $caseId") }

    /**
     * Create a folder in a case's files. Its parent must exist.
     *
     * Additive, and deliberately not part of the [ExchangeApi] contract (same reasoning as
     * [browseCaseFiles]). A denied write is a 403.
     */
    @PostMapping(
        "/api/cases/{caseId}/folders",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun createCaseFolder(
        @PathVariable caseId: UUID,
        @RequestBody request: ExchangeFolderCreateRequest,
    ): ExchangeDirectoryEntry = withFileMutation(caseId) { root -> createFolderIn(root, request, "case $caseId") }

    /**
     * Move or rename a file or folder of a case. Create-only: an existing destination is a 409.
     *
     * Additive, and deliberately not part of the [ExchangeApi] contract (same reasoning as [browseCaseFiles]).
     */
    @PostMapping(
        "/api/cases/{caseId}/files/move",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun moveCaseFile(
        @PathVariable caseId: UUID,
        @RequestBody request: ExchangeMoveRequest,
    ): ExchangeDirectoryEntry = withFileMutation(caseId) { root -> moveIn(root, request, "case $caseId") }

    /**
     * What a case folder holds, for the confirmation shown before it is deleted.
     *
     * Additive, and deliberately not part of the [ExchangeApi] contract (same reasoning as [browseCaseFiles]).
     */
    @GetMapping("/api/cases/{caseId}/folders/summary", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#caseId, 'Case', 'READ')")
    @HideOnAccessDenied
    fun getCaseFolderSummary(
        @PathVariable caseId: UUID,
        @RequestParam path: String,
    ): ExchangeFolderSummary = summaryFor(caseRootFor(caseId), path)

    /**
     * Delete a case folder and everything in it. Everything is checked before anything is removed.
     *
     * Additive, and deliberately not part of the [ExchangeApi] contract (same reasoning as [browseCaseFiles]).
     */
    @DeleteMapping("/api/cases/{caseId}/folders", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun deleteCaseFolder(
        @PathVariable caseId: UUID,
        @RequestParam path: String,
    ): ExchangeDeleteResponse = withFileMutation(caseId) { root -> deleteFolderFrom(root, path, "case $caseId") }

    /**
     * Extract a zip archive of a case into a folder named after it (without `.zip`), next to it. The archive is
     * kept; an existing folder of that name is a 409 and a failure leaves nothing behind.
     *
     * Additive, and deliberately not part of the [ExchangeApi] contract (same reasoning as [browseCaseFiles]).
     */
    @PostMapping(
        "/api/cases/{caseId}/files/extract",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#caseId, 'Case', 'WRITE')")
    fun extractCaseArchive(
        @PathVariable caseId: UUID,
        @RequestBody request: ExchangeArchiveExtractRequest,
    ): ExchangeDirectoryEntry = withFileMutation(caseId) { root -> extractIn(root, request, "case $caseId") }

    // ========================================
    // Namespace scope (reads for any member; writes gated on Namespace WRITE = namespace admin / super-admin)
    // ========================================

    @GetMapping("/api/namespaces/{namespaceId}/files/manifest", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    @HideOnAccessDenied
    override fun getNamespaceFilesManifest(
        @PathVariable namespaceId: UUID,
    ): ExchangeManifest =
        manifestFor(
            exchangeStorageService.namespaceRoot(namespaceId),
            ExchangeScope.NAMESPACE,
            EntityType.NAMESPACE,
            namespaceId,
        )

    /**
     * Browse one directory level of a namespace's shared files, or, with [archive] (the path of a `.zip` file
     * of the namespace), of that archive, read-only.
     */
    @GetMapping("/api/namespaces/{namespaceId}/files/directory", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    @HideOnAccessDenied
    fun browseNamespaceFiles(
        @PathVariable namespaceId: UUID,
        @RequestParam(required = false, defaultValue = "") path: String,
        @RequestParam(required = false, defaultValue = "0") page: Int,
        @RequestParam(required = false, defaultValue = "200") size: Int,
        @RequestParam(required = false, defaultValue = "NAME") sort: ExchangeDirectorySort,
        @RequestParam(required = false) archive: String?,
    ): ExchangeDirectoryListing =
        listingFor(
            exchangeStorageService.namespaceRoot(namespaceId),
            path,
            page,
            size,
            sort,
            EntityType.NAMESPACE,
            namespaceId,
            archive,
        )

    /** The [ExchangeApi] read, without mapping (see [getCaseFileContent]); the HTTP route is the overload below. */
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    @HideOnAccessDenied
    override fun getNamespaceFileContent(
        namespaceId: UUID,
        path: String,
    ): ExchangeFileContent = contentFor(exchangeStorageService.namespaceRoot(namespaceId), path, null)

    /** Read the text of a namespace file, or, with [archive], of an entry of that `.zip` file. */
    @GetMapping("/api/namespaces/{namespaceId}/files/content", produces = [MediaType.APPLICATION_JSON_VALUE])
    @Operation(
        summary = "Read namespace exchange file content",
        description = "GET /api/namespaces/{namespaceId}/files/content — read the UTF-8 text content of a namespace exchange file.",
    )
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    @HideOnAccessDenied
    fun getNamespaceFileContent(
        @PathVariable namespaceId: UUID,
        @RequestParam path: String,
        @RequestParam(required = false) archive: String?,
    ): ExchangeFileContent = contentFor(exchangeStorageService.namespaceRoot(namespaceId), path, archive)

    @GetMapping("/api/namespaces/{namespaceId}/files/download", produces = [MediaType.APPLICATION_OCTET_STREAM_VALUE])
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    @HideOnAccessDenied
    fun downloadNamespaceFile(
        @PathVariable namespaceId: UUID,
        @RequestParam path: String,
        @RequestParam(required = false) archive: String?,
    ): ResponseEntity<ByteArray> = downloadFor(exchangeStorageService.namespaceRoot(namespaceId), path, archive)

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
        "/api/namespaces/{namespaceId}/files",
        consumes = [MediaType.MULTIPART_FORM_DATA_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    fun uploadNamespaceFile(
        @PathVariable namespaceId: UUID,
        @RequestParam("file") file: MultipartFile,
        @Parameter(name = "path", `in` = ParameterIn.QUERY, description = "Folder to upload into; the scope root when blank.")
        @RequestParam("path", required = false, defaultValue = "") path: String,
    ): ExchangeFileEntry =
        uploadTo(
            exchangeStorageService.namespaceRoot(namespaceId),
            ExchangeScope.NAMESPACE,
            file,
            path,
            "namespace $namespaceId",
        )

    @DeleteMapping("/api/namespaces/{namespaceId}/files", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    override fun deleteNamespaceFile(
        @PathVariable namespaceId: UUID,
        @RequestParam path: String,
    ): ExchangeDeleteResponse =
        deleteFrom(exchangeStorageService.namespaceRoot(namespaceId), path, "namespace $namespaceId")

    /** Replace the text of an existing namespace-shared file (the exchange editor's save). */
    @PutMapping(
        "/api/namespaces/{namespaceId}/files/content",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    fun updateNamespaceFileContent(
        @PathVariable namespaceId: UUID,
        @RequestBody request: ExchangeFileUpdateRequest,
    ): ExchangeFileContent =
        updateIn(exchangeStorageService.namespaceRoot(namespaceId), request, "namespace $namespaceId")

    /** Create a folder in a namespace's shared files. Its parent must exist. */
    @PostMapping(
        "/api/namespaces/{namespaceId}/folders",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    fun createNamespaceFolder(
        @PathVariable namespaceId: UUID,
        @RequestBody request: ExchangeFolderCreateRequest,
    ): ExchangeDirectoryEntry =
        createFolderIn(exchangeStorageService.namespaceRoot(namespaceId), request, "namespace $namespaceId")

    /** Move or rename a file or folder of a namespace's shared files. Create-only: an existing destination is a 409. */
    @PostMapping(
        "/api/namespaces/{namespaceId}/files/move",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    fun moveNamespaceFile(
        @PathVariable namespaceId: UUID,
        @RequestBody request: ExchangeMoveRequest,
    ): ExchangeDirectoryEntry =
        moveIn(exchangeStorageService.namespaceRoot(namespaceId), request, "namespace $namespaceId")

    /** What a namespace folder holds, for the confirmation shown before it is deleted. */
    @GetMapping("/api/namespaces/{namespaceId}/folders/summary", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'READ')")
    @HideOnAccessDenied
    fun getNamespaceFolderSummary(
        @PathVariable namespaceId: UUID,
        @RequestParam path: String,
    ): ExchangeFolderSummary = summaryFor(exchangeStorageService.namespaceRoot(namespaceId), path)

    /** Delete a namespace folder and everything in it. Everything is checked before anything is removed. */
    @DeleteMapping("/api/namespaces/{namespaceId}/folders", produces = [MediaType.APPLICATION_JSON_VALUE])
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    fun deleteNamespaceFolder(
        @PathVariable namespaceId: UUID,
        @RequestParam path: String,
    ): ExchangeDeleteResponse =
        deleteFolderFrom(exchangeStorageService.namespaceRoot(namespaceId), path, "namespace $namespaceId")

    /**
     * Extract a zip archive of a namespace's shared files into a folder named after it, next to it. See
     * [extractCaseArchive].
     */
    @PostMapping(
        "/api/namespaces/{namespaceId}/files/extract",
        consumes = [MediaType.APPLICATION_JSON_VALUE],
        produces = [MediaType.APPLICATION_JSON_VALUE],
    )
    @PreAuthorize("hasPermission(#namespaceId, 'Namespace', 'WRITE')")
    fun extractNamespaceArchive(
        @PathVariable namespaceId: UUID,
        @RequestBody request: ExchangeArchiveExtractRequest,
    ): ExchangeDirectoryEntry =
        extractIn(exchangeStorageService.namespaceRoot(namespaceId), request, "namespace $namespaceId")

    // ========================================
    // Helpers
    // ========================================

    /**
     * One page of one directory level, with the caller's capability attached.
     *
     * Bounds the requested page size: an unbounded one would let a client ask for the whole of a
     * repository in a single response, which is the problem this endpoint exists to avoid.
     */
    private fun listingFor(
        root: Path,
        path: String,
        page: Int,
        size: Int,
        sort: ExchangeDirectorySort,
        entityType: EntityType,
        entityId: UUID,
        archive: String? = null,
    ): ExchangeDirectoryListing {
        val pageSize = size.coerceIn(1, MAX_PAGE_SIZE)
        val safePage = page.coerceAtLeast(0)
        val (entries, total) =
            mapStorageErrors {
                try {
                    when {
                        archive.isNullOrBlank() -> exchangeStorageService.listDirectory(root, path, safePage, pageSize, sort)
                        else -> exchangeStorageService.listArchiveDirectory(root, archive, path, safePage, pageSize, sort)
                    }
                } catch (e: NotDirectoryException) {
                    throw BadRequestException("Not a directory")
                }
            }
        return ExchangeDirectoryListing(
            path = path.trim().trim('/'),
            entries = entries,
            totalEntries = total,
            page = safePage,
            pageSize = pageSize,
            hasMore = (safePage.toLong() + 1) * pageSize < total,
            capability = exchangeCapabilityService.capability(currentUserId(), entityType, entityId.toString()),
        )
    }

    private fun manifestFor(
        root: Path,
        scope: ExchangeScope,
        entityType: EntityType,
        entityId: UUID,
    ): ExchangeManifest =
        ExchangeManifest(
            exchangeStorageService.listManifest(root, scope),
            exchangeCapabilityService.capability(currentUserId(), entityType, entityId.toString()),
        )

    /** Read a file's text content under [root], or that of an entry of the archive [archive], mapping storage failures. */
    private fun contentFor(
        root: Path,
        path: String,
        archive: String?,
    ): ExchangeFileContent =
        mapStorageErrors {
            when {
                archive.isNullOrBlank() -> exchangeStorageService.readContent(root, path)
                else -> exchangeStorageService.readArchiveContent(root, archive, path)
            }
        }

    /** Stream a file's raw bytes under [root], or those of an archive entry, as an attachment download. */
    private fun downloadFor(
        root: Path,
        path: String,
        archive: String?,
    ): ResponseEntity<ByteArray> =
        downloadResponse(
            mapStorageErrors {
                when {
                    archive.isNullOrBlank() -> exchangeStorageService.readBytes(root, path)
                    else -> exchangeStorageService.readArchiveBytes(root, archive, path)
                }
            },
            path,
        )

    /**
     * Validate the upload against the extension allow-list, then create the file in the folder [directory]
     * (the scope root when blank) under [root].
     */
    private fun uploadTo(
        root: Path,
        scope: ExchangeScope,
        file: MultipartFile,
        directory: String,
        logTarget: String,
    ): ExchangeFileEntry {
        val filename = uploadFilename(file)
        if (!exchangeStorageService.isUploadAllowed(filename)) {
            throw BadRequestException("File type not allowed for upload: '$filename'")
        }
        logger.debug { "Uploading file '$filename' to '$directory' of $logTarget" }
        return mapStorageErrors { exchangeStorageService.writeNewIn(root, directory, filename, file.bytes, scope) }
    }

    private fun createFolderIn(
        root: Path,
        request: ExchangeFolderCreateRequest,
        logTarget: String,
    ): ExchangeDirectoryEntry {
        logger.debug { "Creating folder '${request.path}' in $logTarget" }
        return mapStorageErrors { exchangeStorageService.createDirectory(root, request.path) }
    }

    private fun moveIn(
        root: Path,
        request: ExchangeMoveRequest,
        logTarget: String,
    ): ExchangeDirectoryEntry {
        logger.debug { "Moving '${request.from}' to '${request.to}' in $logTarget" }
        return mapStorageErrors { exchangeStorageService.move(root, request.from, request.to) }
    }

    private fun extractIn(
        root: Path,
        request: ExchangeArchiveExtractRequest,
        logTarget: String,
    ): ExchangeDirectoryEntry {
        logger.debug { "Extracting archive '${request.path}' in $logTarget" }
        return mapStorageErrors { exchangeStorageService.extractArchive(root, request.path) }
    }

    private fun summaryFor(
        root: Path,
        path: String,
    ): ExchangeFolderSummary = mapStorageErrors { exchangeStorageService.folderSummary(root, path) }

    private fun deleteFolderFrom(
        root: Path,
        path: String,
        logTarget: String,
    ): ExchangeDeleteResponse {
        val count = mapStorageErrors { exchangeStorageService.deleteDirectory(root, path) }
        logger.debug { "Deleted folder '$path' ($count items) from $logTarget" }
        return ExchangeDeleteResponse(true, "Deleted $count items")
    }

    /** Delete a file under [root], mapping storage failures to HTTP statuses. */
    private fun deleteFrom(
        root: Path,
        path: String,
        logTarget: String,
    ): ExchangeDeleteResponse {
        mapStorageErrors { exchangeStorageService.delete(root, path) }
        logger.debug { "Deleted file '$path' from $logTarget" }
        return ExchangeDeleteResponse(true, "Deleted $path")
    }

    /** Overwrite a file's text under [root], mapping storage failures to HTTP statuses. */
    private fun updateIn(
        root: Path,
        request: ExchangeFileUpdateRequest,
        logTarget: String,
    ): ExchangeFileContent {
        logger.debug { "Updating file '${request.path}' in $logTarget" }
        return mapStorageErrors {
            exchangeStorageService.writeContent(root, request.path, request.content, request.etag)
        }
    }

    /**
     * Where this case's files live; 404 when the case does not exist.
     *
     * Goes through [ExchangeRootResolver] so REST and the agent tools always agree. `@PreAuthorize`
     * already checked the case itself; a directory owned by another case (shared storage) also
     * requires access to that owner, since sharing a directory never grants its owner's rights.
     */
    private fun resolvedCase(caseId: UUID): ResolvedExchangeRoot =
        exchangeRootResolver.resolve(findCase(caseId)).also { requireOwnerAccess(caseId, it, Action.READ) }

    private fun <T> withFileMutation(
        caseId: UUID,
        action: (Path) -> T,
    ): T =
        exchangeRootResolver.withFileMutation(findCase(caseId)) { root ->
            requireOwnerAccess(caseId, root, Action.WRITE)
            action(root.requireUsable())
        }

    private fun findCase(caseId: UUID) = caseService.findById(caseId) ?: throw ResourceNotFoundException("Case not found: $caseId")

    private fun caseRootFor(caseId: UUID): Path = resolvedCase(caseId).requireUsable()

    private fun requireOwnerAccess(
        caseId: UUID,
        root: ResolvedExchangeRoot,
        action: Action,
    ) {
        if (root.ownerCaseId != caseId) exchangeCapabilityService.requireCaseAccess(currentUserId(), caseId, root, action)
    }

    private fun sharedCapability(
        caseId: UUID,
        root: ResolvedExchangeRoot,
    ) = exchangeCapabilityService.caseCapability(currentUserId(), caseId, root)

    private fun currentUserId(): String = userService.getCurrentUser().id.toString()

    /**
     * The name the uploaded file is stored under: the multipart filename cleaned to plain ASCII (accents and
     * special characters replaced, see [ExchangeUploadNames]) so the agent tools can reach it. The response
     * carries the stored name. It is a name, not a path: the cleaned name never holds a separator, and the target
     * folder comes from the `path` query parameter.
     */
    private fun uploadFilename(file: MultipartFile): String =
        file.originalFilename
            ?.takeIf { it.isNotBlank() }
            ?.let { ExchangeUploadNames.clean(it) }
            ?: throw BadRequestException("Uploaded file must have a filename")

    /**
     * Translate storage-layer failures into the project's `@ResponseStatus` exceptions:
     * - [FileExistsException] / [FileAlreadyExistsException] (create-only collision) -> 409 [ConflictException]
     * - [ExchangeEditConflictException] (the file changed since the editor opened it) -> 409 [ConflictException]
     * - a missing target -> 404 [ResourceNotFoundException] ([NoSuchFileException]).
     * - a non-UTF-8 file read -> 400 [BadRequestException] ([CharacterCodingException]).
     * - a file above the read limit -> 422 [UnprocessableEntityException] ([ExchangeFileTooLargeException]).
     * - an invalid, corrupt or unsafe zip archive -> 400 [BadRequestException] ([ExchangeArchiveException]).
     * - an extraction above a configured limit -> 422 [UnprocessableEntityException] ([ExchangeExtractLimitException]).
     * - an invalid path (traversal, over-long segment, blank, illegal chars) -> 400 [BadRequestException]
     *   ([InvalidExchangePathException]).
     * - any other I/O failure -> 400 [BadRequestException] ([IOException]; generic message, since the
     *   raw one carries the absolute path).
     */
    private fun <T> mapStorageErrors(block: () -> T): T =
        try {
            block()
        } catch (e: FileExistsException) {
            logger.debug(e) { "Exchange conflict (FileExistsException): ${e.message}" }
            throw ConflictException(e.message ?: "File already exists", e)
        } catch (e: ExchangeEditConflictException) {
            logger.debug(e) { "Exchange edit conflict: ${e.message}" }
            throw ConflictException(e.message ?: "The file was modified since it was opened", e)
        } catch (e: FileAlreadyExistsException) {
            // Generic message on purpose: a raw FileAlreadyExistsException carries the absolute server
            // path and must not leak in the 409 body.
            logger.debug(e) { "Exchange conflict (FileAlreadyExistsException): ${e.message}" }
            throw ConflictException("File already exists", e)
        } catch (e: NoSuchFileException) {
            // Generic message on purpose: NoSuchFileException.message is the absolute server path.
            logger.warn(e) { "Exchange file not found (NoSuchFileException): ${e.message}" }
            throw ResourceNotFoundException("File not found")
        } catch (e: CharacterCodingException) {
            logger.warn(e) { "Exchange file encoding error (CharacterCodingException)" }
            throw BadRequestException("File is not valid UTF-8 text and cannot be displayed")
        } catch (e: ExchangeFileTooLargeException) {
            logger.warn(e) { "Exchange file too large: ${e.message}" }
            throw UnprocessableEntityException(e.message ?: "File is too large to read")
        } catch (e: ExchangeExtractLimitException) {
            logger.warn(e) { "Exchange extraction limit exceeded: ${e.message}" }
            throw UnprocessableEntityException(e.message ?: "Archive exceeds the extraction limits")
        } catch (e: ExchangeArchiveException) {
            logger.warn(e) { "Exchange archive error: ${e.message}" }
            throw BadRequestException(e.message ?: "Not a valid zip archive")
        } catch (e: IOException) {
            // Generic message on purpose: a raw FileSystemException carries the absolute server path.
            logger.warn(e) { "Exchange I/O error (${e::class.simpleName}): ${e.message}" }
            throw BadRequestException("Invalid file operation")
        } catch (e: InvalidExchangePathException) {
            logger.warn(e) { "Exchange invalid path: ${e.message}" }
            throw BadRequestException(e.message ?: "Invalid path")
        }

    /** Build an attachment download response, deriving a header-safe filename from [path]. */
    private fun downloadResponse(
        payload: Pair<ByteArray, String?>,
        path: String,
    ): ResponseEntity<ByteArray> {
        val (bytes, mimeType) = payload
        val contentType =
            mimeType?.let { runCatching { MediaType.parseMediaType(it) }.getOrNull() }
                ?: MediaType.APPLICATION_OCTET_STREAM
        // Keep a clean `filename="report.txt"` for ASCII names (interoperable everywhere); only
        // switch to RFC 5987 `filename*=UTF-8''...` for names with non-ASCII chars.
        val filename = dispositionFilename(path)
        val isAscii = filename.all { it.code in 0x20..0x7E }
        val disposition =
            ContentDisposition
                .attachment()
                .let { if (isAscii) it.filename(filename) else it.filename(filename, StandardCharsets.UTF_8) }
                .build()
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
            .contentType(contentType)
            .body(bytes)
    }

    /**
     * Leaf filename safe for a `Content-Disposition` header: drop any path components and
     * strip quotes and CR/LF so a crafted path cannot inject header tokens.
     */
    private fun dispositionFilename(path: String): String =
        path
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace("\"", "")
            .replace("\r", "")
            .replace("\n", "")
            .ifBlank { "download" }

    companion object : KLogging() {
        /** Upper bound on a requested page, so one call cannot ask for a whole repository. */
        private const val MAX_PAGE_SIZE = 500
    }
}
