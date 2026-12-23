package io.whozoss.agentos.exchange

import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exception.ResourceNotFoundException
import io.whozoss.agentos.exception.UnprocessableEntityException
import io.whozoss.agentos.sdk.api.exchange.ExchangeCapability
import io.whozoss.agentos.sdk.api.exchange.ExchangeDirectoryEntry
import io.whozoss.agentos.sdk.api.exchange.ExchangeDirectoryListing
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileContent
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileEntry
import io.whozoss.agentos.sdk.api.exchange.ExchangeManifest
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.sdk.api.exchange.ExchangeDeleteResponse
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.multipart.MultipartFile
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path

/**
 * The operations of an exchange scope on a given root: manifest, listing, content, download, upload, delete, edit,
 * folders and moves, with the translation of the storage failures into HTTP statuses.
 *
 * Extracted from [ExchangeController] so that the case, namespace and project controllers share one implementation
 * and cannot drift apart. It carries no authorization: the caller decides who may call which operation, and gives the
 * [ExchangeCapability] that the listing and the manifest report.
 *
 * Not a Spring bean: each controller creates its own, since it only needs the storage service.
 */
internal class ExchangeScopeOperations(
    private val exchangeStorageService: ExchangeStorageService,
) {
    /**
     * One page of one directory level, with [capability] attached.
     *
     * Bounds the requested page size: an unbounded one would let a client ask for the whole of a
     * repository in a single response, which is the problem this endpoint exists to avoid.
     */
    fun listing(
        root: Path,
        path: String,
        page: Int,
        size: Int,
        sort: ExchangeDirectorySort,
        capability: ExchangeCapability,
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
            capability = capability,
        )
    }

    fun manifest(
        root: Path,
        scope: ExchangeScope,
        capability: ExchangeCapability,
    ): ExchangeManifest = ExchangeManifest(exchangeStorageService.listManifest(root, scope), capability)

    /**
     * Read a file's text content under [root], or, with [archive] (the path of a `.zip` file under [root]), that of
     * the entry [path] of the archive, mapping storage failures to HTTP statuses.
     */
    fun content(
        root: Path,
        path: String,
        archive: String? = null,
    ): ExchangeFileContent =
        mapStorageErrors {
            when {
                archive.isNullOrBlank() -> exchangeStorageService.readContent(root, path)
                else -> exchangeStorageService.readArchiveContent(root, archive, path)
            }
        }

    /** Stream a file's raw bytes under [root], or those of an entry of the archive [archive], as an attachment download. */
    fun download(
        root: Path,
        path: String,
        archive: String? = null,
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

    /** Extract the zip archive [request] into a folder named after it, next to it (see [ExchangeStorageService.extractArchive]). */
    fun extract(
        root: Path,
        request: ExchangeArchiveExtractRequest,
        logTarget: String,
    ): ExchangeDirectoryEntry {
        logger.debug { "Extracting archive '${request.path}' in $logTarget" }
        return mapStorageErrors { exchangeStorageService.extractArchive(root, request.path) }
    }

    /**
     * Validate the upload against the extension allow-list, then create the file in the folder [directory]
     * (the scope root when blank) under [root].
     */
    fun upload(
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

    fun createFolder(
        root: Path,
        request: ExchangeFolderCreateRequest,
        logTarget: String,
    ): ExchangeDirectoryEntry {
        logger.debug { "Creating folder '${request.path}' in $logTarget" }
        return mapStorageErrors { exchangeStorageService.createDirectory(root, request.path) }
    }

    fun move(
        root: Path,
        request: ExchangeMoveRequest,
        logTarget: String,
    ): ExchangeDirectoryEntry {
        logger.debug { "Moving '${request.from}' to '${request.to}' in $logTarget" }
        return mapStorageErrors { exchangeStorageService.move(root, request.from, request.to) }
    }

    fun summary(
        root: Path,
        path: String,
    ): ExchangeFolderSummary = mapStorageErrors { exchangeStorageService.folderSummary(root, path) }

    fun deleteFolder(
        root: Path,
        path: String,
        logTarget: String,
    ): ExchangeDeleteResponse {
        val count = mapStorageErrors { exchangeStorageService.deleteDirectory(root, path) }
        logger.debug { "Deleted folder '$path' ($count items) from $logTarget" }
        return ExchangeDeleteResponse(true, "Deleted $count items")
    }

    /** Delete a file under [root], mapping storage failures to HTTP statuses. */
    fun delete(
        root: Path,
        path: String,
        logTarget: String,
    ): ExchangeDeleteResponse {
        mapStorageErrors { exchangeStorageService.delete(root, path) }
        logger.debug { "Deleted file '$path' from $logTarget" }
        return ExchangeDeleteResponse(true, "Deleted $path")
    }

    /** Overwrite a file's text under [root], mapping storage failures to HTTP statuses. */
    fun update(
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
    fun <T> mapStorageErrors(block: () -> T): T =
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
            // Generic message on purpose: NoSuchFileException.message is the absolute server path (OS user name), so
            // it and the throwable stay at DEBUG.
            logger.warnSafe(e) { "Exchange file not found" }
            throw ResourceNotFoundException("File not found")
        } catch (e: CharacterCodingException) {
            logger.warnSafe(e) { "Exchange file encoding error" }
            throw BadRequestException("File is not valid UTF-8 text and cannot be displayed")
        } catch (e: ExchangeFileTooLargeException) {
            logger.warnSafe(e) { "Exchange file too large" }
            throw UnprocessableEntityException(e.message ?: "File is too large to read")
        } catch (e: ExchangeExtractLimitException) {
            logger.warn(e) { "Exchange extraction limit exceeded: ${e.message}" }
            throw UnprocessableEntityException(e.message ?: "Archive exceeds the extraction limits")
        } catch (e: ExchangeArchiveException) {
            logger.warn(e) { "Exchange archive error: ${e.message}" }
            throw BadRequestException(e.message ?: "Not a valid zip archive")
        } catch (e: IOException) {
            // Generic message on purpose: a raw FileSystemException carries the absolute server path.
            logger.warnSafe(e) { "Exchange I/O error" }
            throw BadRequestException("Invalid file operation")
        } catch (e: InvalidExchangePathException) {
            // The message carries the relative path the caller asked for: it is the caller's own input, DEBUG only.
            logger.warnSafe(e) { "Exchange invalid path" }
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
