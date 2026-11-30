package io.whozoss.agentos.exchange

import io.swagger.v3.oas.annotations.media.Schema

/**
 * Thrown when [ExchangeStorageService.writeNew] targets a path that already exists.
 * Callers map this to HTTP 409 Conflict.
 */
class FileExistsException(message: String) : RuntimeException(message)

/**
 * Thrown when an exchange relative path is blank, has an over-long segment, or escapes its
 * scope root (path traversal). Callers map this to HTTP 400 Bad Request.
 */
class InvalidExchangePathException(message: String) : RuntimeException(message)

/**
 * Thrown when a read/download targets a file larger than the configured read limit. Callers map
 * this to HTTP 422 Unprocessable Entity rather than loading it into memory.
 */
class ExchangeFileTooLargeException(message: String) : RuntimeException(message)

/**
 * Thrown when [ExchangeStorageService.writeContent] is given an etag that no longer matches the file
 * (it was modified since the editor opened it). Callers map this to HTTP 409 Conflict.
 */
class ExchangeEditConflictException(message: String) : RuntimeException(message)

/**
 * Body of the `PUT .../files/content` endpoints: the full new text of an existing file.
 *
 * [etag] is the one returned when the content was read; when present, the write is refused if the
 * file changed since. Lives in the service, not in the SDK, because the edit endpoints are not part
 * of the `ExchangeApi` contract (see `browseCaseFiles`).
 */
data class ExchangeFileUpdateRequest(
    val path: String,
    val content: String,
    val etag: String? = null,
)

/**
 * Body of the `POST .../folders` endpoints: the folder to create, relative to the scope root.
 * The parent folder must already exist. Service-only, like [ExchangeFileUpdateRequest].
 */
data class ExchangeFolderCreateRequest(
    val path: String,
)

/**
 * Body of the `POST .../files/move` endpoints: move or rename the file or folder [from] to [to], both
 * relative to the scope root. Create-only: an existing destination is a conflict, never overwritten.
 */
data class ExchangeMoveRequest(
    val from: String,
    val to: String,
)

/**
 * What a folder holds, as answered by `GET .../folders/summary`: the figures a client shows before it
 * asks to delete the folder. The folder itself is not counted.
 */
@Schema(description = "The number of files and sub-folders held by a folder, at any depth. The folder itself is not counted.")
data class ExchangeFolderSummary(
    val path: String,
    val files: Int,
    val directories: Int,
)
