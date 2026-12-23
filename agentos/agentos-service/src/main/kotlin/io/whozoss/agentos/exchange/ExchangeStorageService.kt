package io.whozoss.agentos.exchange

import io.whozoss.agentos.sdk.api.exchange.ExchangeDirectoryEntry
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileContent
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileEntry
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.logging.errorSafe
import io.whozoss.agentos.logging.warnSafe
import mu.KLogging
import org.springframework.stereotype.Service
import java.io.IOException
import java.net.URLConnection
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID

/**
 * Filesystem-backed storage for the AgentOS file exchange.
 *
 * The exchange is split into two physically separate roots per namespace so that
 * the namespace-shared manifest never sees case-private folders:
 * - [caseRoot]      = `<mountRoot>/<namespaceId>/cases/<YYYY>/<MM>/<DD>/<caseId>` (sharded by creation date)
 * - [namespaceRoot] = `<mountRoot>/<namespaceId>/shared`, or the namespace's own
 *   [io.whozoss.agentos.namespace.Namespace.sharedExchangePath] when a super-admin set one
 *
 * Relative-path resolution only guards against traversal (the resolved path must stay within the
 * scope root). Unlike the LLM-facing file tools, the user-driven exchange applies no sensitive-file
 * deny-list — users manage their own files.
 */
@Service
class ExchangeStorageService(
    private val config: ExchangeStorageConfigProperties,
    private val reservedEntries: List<ExchangeReservedEntries>,
    /**
     * Where a namespace's own shared directory is read from. Absent in the specs that only exercise the
     * default layout; every running service has it.
     */
    private val namespaceRepository: NamespaceRepository? = null,
) {
    companion object : KLogging() {
        private const val MAX_SEGMENT_LENGTH = 255

        // Cap manifest traversal depth (matches the file-plugin's SearchFilesTool) so a deeply
        // nested exchange tree can't turn a manifest request into an unbounded walk.
        private const val MANIFEST_MAX_DEPTH = 20

        private const val DELETE_PROTECTED_MESSAGE = "Folder contains protected entries and cannot be deleted"

        private const val ZIP_EXTENSION = ".zip"
    }

    private val mountRoot: Path = Path.of(config.mountRoot)

    private val archives = ExchangeArchive(config, reservedEntries, this::mimeTypeFor)

    /**
     * Whether an upload with this relative path passes the configured extension allow-list.
     * An empty [ExchangeStorageConfigProperties.allowedUploadExtensions] allows any extension.
     *
     * This gate covers human uploads only (the two `POST /files` endpoints). Files produced by an
     * agent during a run go through the file-plugin tools, not this path, and are intentionally not
     * subject to the allow-list: they are trusted run output, not user-supplied uploads.
     */
    fun isUploadAllowed(relativePath: String): Boolean {
        // Normalise the configured allow-list (trim + lowercase) so an operator override like
        // "PDF, DOCX" still matches; the comparison extension below is already lowercased.
        val allowed = config.allowedUploadExtensions.mapTo(mutableSetOf()) { it.trim().lowercase() }
        // Derive the extension from the leaf filename only: a dot in a parent segment
        // (e.g. "v1.2/report") must not be mistaken for the file extension.
        val leaf = relativePath.substringAfterLast('/').substringAfterLast('\\')
        val extension = leaf.substringAfterLast('.', "").lowercase()
        return allowed.isEmpty() || (extension.isNotEmpty() && extension in allowed)
    }

    /**
     * Root holding files private to [caseId] within [namespaceId].
     *
     * Sharded by the case's creation date (UTC) — `cases/<YYYY>/<MM>/<DD>/<caseId>` — to keep the
     * per-directory child count well under filesystem limits as cases accumulate. [createdAt] must
     * be the case's immutable creation timestamp so the resolved path is stable across resolutions.
     */
    fun caseRoot(
        namespaceId: UUID,
        caseId: UUID,
        createdAt: Instant,
    ): Path {
        val day = createdAt.atOffset(ZoneOffset.UTC)
        return mountRoot
            .resolve(namespaceId.toString())
            .resolve("cases")
            .resolve("%04d".format(day.year))
            .resolve("%02d".format(day.monthValue))
            .resolve("%02d".format(day.dayOfMonth))
            .resolve(caseId.toString())
    }

    /**
     * The namespace's own directory under the mount root, parent of everything the service keeps for it
     * (its default shared root, its cases, its internal Git repository). It never follows
     * [io.whozoss.agentos.namespace.Namespace.sharedExchangePath]: that setting moves the shared
     * documents only, and the layout built on this directory must not move with it.
     */
    fun namespaceDirectory(namespaceId: UUID): Path = mountRoot.resolve(namespaceId.toString())

    /** The shared root a namespace has when nobody configured another one. */
    fun defaultNamespaceRoot(namespaceId: UUID): Path = namespaceDirectory(namespaceId).resolve("shared")

    /**
     * The directory holding everything the service keeps for [projectId]: `<namespaceDirectory>/projects/<projectId>`.
     * [projectRoot] is its `shared` child, so removing this directory removes the project files and nothing else.
     */
    fun projectDirectory(
        namespaceId: UUID,
        projectId: UUID,
    ): Path = namespaceDirectory(namespaceId).resolve("projects").resolve(projectId.toString())

    /**
     * Root holding the files shared by the members of [projectId], a project of [namespaceId]:
     * `<mountRoot>/<namespaceId>/projects/<projectId>/shared`. It lives under [namespaceDirectory], so it never follows
     * [io.whozoss.agentos.namespace.Namespace.sharedExchangePath], and it is disjoint from the namespace shared root and
     * from the case roots. The project memory is `MEMORY.md` at its root. Created by the first writer or grant.
     */
    fun projectRoot(
        namespaceId: UUID,
        projectId: UUID,
    ): Path = projectDirectory(namespaceId, projectId).resolve("shared")

    /**
     * Root holding files shared across [namespaceId]: the directory its super-admin configured as
     * [io.whozoss.agentos.namespace.Namespace.sharedExchangePath] when there is one, else
     * [defaultNamespaceRoot].
     *
     * Every consumer resolves the shared root through this method (REST endpoints, agent tools, the
     * `{{NAMESPACE_EXCHANGE}}` token), so they cannot disagree. The directory is not created here: like
     * the default one it is created by the first writer or grant.
     */
    fun namespaceRoot(namespaceId: UUID): Path = configuredSharedRoot(namespaceId) ?: defaultNamespaceRoot(namespaceId)

    /**
     * The configured path, or null when none is set or it cannot be used. A relative path would name a
     * different place for every process working directory, so it is refused rather than guessed: the
     * service layer rejects it on save, which makes this a guard against data written by other means.
     */
    private fun configuredSharedRoot(namespaceId: UUID): Path? =
        namespaceRepository
            ?.findByIds(listOf(namespaceId))
            ?.firstOrNull()
            ?.sharedExchangePath
            ?.takeIf { it.isNotBlank() }
            ?.let { raw ->
                runCatching { Path.of(raw) }.getOrNull()?.takeIf { it.isAbsolute }?.normalize()
                    ?: run {
                        logger.warn { "Namespace $namespaceId has an unusable sharedExchangePath, using the default root" }
                        null
                    }
            }

    /**
     * List every regular file under [root].
     *
     * Returns an empty list if [root] does not exist (no scope has been written yet).
     * Paths are relative to [root] with forward slashes.
     */
    fun listManifest(
        root: Path,
        scope: ExchangeScope,
    ): List<ExchangeFileEntry> {
        if (!Files.exists(root)) return emptyList()
        val entries = mutableListOf<ExchangeFileEntry>()
        var rootFailure: IOException? = null
        // walkFileTree (not Files.walk) so an unreadable file OR subdirectory encountered mid-walk is
        // skipped via visitFileFailed rather than aborting the whole listing with an UncheckedIOException
        // (a 500 that would also leak the absolute server path). Symlinks are not followed.
        Files.walkFileTree(
            root,
            emptySet(),
            MANIFEST_MAX_DEPTH,
            object : SimpleFileVisitor<Path>() {
                /**
                 * Skip reserved entries wholesale. Besides keeping them out of a listing that users
                 * can act on, this avoids walking a repository's object store, which is where the
                 * overwhelming majority of its files live.
                 */
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult =
                    when {
                        reservedEntries.reserves(dir.fileName?.toString()) -> FileVisitResult.SKIP_SUBTREE
                        else -> FileVisitResult.CONTINUE
                    }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    // A reserved entry can be a file, such as a linked worktree's `.git`.
                    if (reservedEntries.reserves(file.fileName?.toString())) {
                            logger.debug { "Skipping reserved file entry in manifest: $file" }
                        return FileVisitResult.CONTINUE
                    }
                    if (attrs.isRegularFile) {
                        // A concurrent delete can make the file vanish before toEntry stats it: skip it.
                        // Any other stat failure is unexpected — skip it too, but log it (don't swallow silently).
                        runCatching { entries += toEntry(root, file, scope) }
                            .onFailure { e ->
                                if (e !is NoSuchFileException) {
                                    // The path holds the OS user name: DEBUG only.
                                    logger.warnSafe(e, detail = { "file: $file" }) { "Skipping an exchange file in manifest" }
                                }
                            }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult {
                    // A failure to open the scope root itself (it exists but is unreadable: bad perms,
                    // broken mount, stale handle) must NOT be reported as an empty manifest — surface it
                    // below. Failures deeper in the tree are skipped so one bad file/dir can't hide the rest.
                    if (file == root) {
                        rootFailure = exc
                        logger.errorSafe(exc, detail = { "root: $root" }) { "Exchange scope root is unreadable" }
                    } else {
                        logger.warnSafe(exc, detail = { "path: $file" }) { "Skipping an unreadable exchange path in manifest" }
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
        // Generic message on purpose (no absolute-path leak); the log above carries the details.
        if (rootFailure != null) throw IOException("Failed to list exchange files")
        return entries
    }

    /**
     * The regular files under [root] to copy to another exchange, with their size, in path order.
     *
     * The walk of [listManifest], with the differences a copy needs: links are never followed nor listed, reserved
     * entries are skipped, and the top-level entries named in [excludedTopLevel] (compared without case, so `Repo/` is
     * excluded on a case-insensitive filesystem too) are skipped **without being walked**: a repository checkout holds
     * tens of thousands of files. A nested entry of the same name (`docs/repo/x.md`) is an ordinary one.
     *
     * Returns an empty list if [root] does not exist.
     *
     * @throws IOException if [root] exists but cannot be read.
     */
    fun listFilesForCopy(
        root: Path,
        excludedTopLevel: Set<String>,
    ): List<ExchangeFileEntry> {
        if (!Files.exists(root)) return emptyList()
        val excluded = excludedTopLevel.mapTo(mutableSetOf()) { it.lowercase() }
        val entries = mutableListOf<ExchangeFileEntry>()
        var rootFailure: IOException? = null
        fun isExcludedTopLevel(path: Path): Boolean = path.parent == root && path.fileName?.toString()?.lowercase() in excluded
        Files.walkFileTree(
            root,
            emptySet(),
            MANIFEST_MAX_DEPTH,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult =
                    when {
                        reservedEntries.reserves(dir.fileName?.toString()) || isExcludedTopLevel(dir) -> FileVisitResult.SKIP_SUBTREE
                        else -> FileVisitResult.CONTINUE
                    }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    // Reserved entries can be files (a linked worktree's `.git`); a link is neither followed nor copied.
                    if (reservedEntries.reserves(file.fileName?.toString()) || isExcludedTopLevel(file)) return FileVisitResult.CONTINUE
                    if (attrs.isRegularFile) {
                        runCatching { entries += toEntry(root, file, ExchangeScope.CASE) }
                            .onFailure { e ->
                                if (e !is NoSuchFileException) {
                                    logger.warnSafe(e, detail = { "file: $file" }) { "Skipping an exchange file in copy" }
                                }
                            }
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(
                    file: Path,
                    exc: IOException,
                ): FileVisitResult {
                    if (file == root) {
                        rootFailure = exc
                        logger.errorSafe(exc, detail = { "root: $root" }) { "Exchange scope root is unreadable" }
                    } else {
                        logger.warnSafe(exc, detail = { "path: $file" }) { "Skipping an unreadable exchange path in copy" }
                    }
                    return FileVisitResult.CONTINUE
                }
            },
        )
        if (rootFailure != null) throw IOException("Failed to list exchange files")
        return entries.sortedBy { it.path }
    }

    /**
     * Copy the regular file [sourcePath] of [sourceRoot] to [targetPath] under [targetRoot], creating the folders on
     * the way. Create-only like [writeNew]: an existing target is never replaced. The content is streamed, never held
     * in memory, and a link is refused rather than followed.
     *
     * @throws InvalidExchangePathException if a path escapes its root or reaches a reserved entry.
     * @throws NoSuchFileException if the source does not exist or is not a regular file (a link included).
     * @throws FileExistsException if the target already exists.
     * @param scope scope reported by the returned entry: the scope of [targetRoot]. [ExchangeScope.CASE] by default.
     * @return metadata of the new file.
     */
    fun copyFile(
        sourceRoot: Path,
        sourcePath: String,
        targetRoot: Path,
        targetPath: String,
        scope: ExchangeScope = ExchangeScope.CASE,
    ): ExchangeFileEntry {
        val source = resolveWithin(sourceRoot, sourcePath)
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) throw NoSuchFileException(sourcePath)
        Files.createDirectories(targetRoot)
        val target = resolveWithin(targetRoot, targetPath)
        target.parent?.let { Files.createDirectories(it) }
        try {
            Files.copy(source, target, LinkOption.NOFOLLOW_LINKS)
        } catch (e: FileAlreadyExistsException) {
            // A name the caller chose and a path with the OS user name in the exception: DEBUG only.
            logger.warnSafe(e, detail = { "target: $targetPath" }) { "A file already exists at the copy target" }
            throw FileExistsException("File already exists: $targetPath")
        }
        return toEntry(targetRoot.toRealPath(), target, scope)
    }

    /**
     * Read the UTF-8 text content of [relativePath] under [root].
     *
     * @throws InvalidExchangePathException if the path escapes the scope boundary.
     * @throws java.nio.file.NoSuchFileException if the file does not exist.
     */
    fun readContent(
        root: Path,
        relativePath: String,
    ): ExchangeFileContent {
        val resolved = resolveWithin(root, relativePath)
        val bytes = readWithinLimit(resolved)
        val lastModified = Files.getLastModifiedTime(resolved).toInstant()
        val size = bytes.size.toLong()
        return ExchangeFileContent(
            content = decodeUtf8Strict(bytes),
            etag = computeEtag(size, lastModified),
            mimeType = mimeTypeFor(resolved.fileName.toString()),
            size = size,
        )
    }

    /**
     * Read the raw bytes of [relativePath] under [root] for download, with its MIME type.
     *
     * @throws InvalidExchangePathException if the path escapes the scope boundary.
     * @throws java.nio.file.NoSuchFileException if the file does not exist.
     */
    fun readBytes(
        root: Path,
        relativePath: String,
    ): Pair<ByteArray, String?> {
        val resolved = resolveWithin(root, relativePath)
        return readWithinLimit(resolved) to mimeTypeFor(resolved.fileName.toString())
    }

    /**
     * Create a new file at [relativePath] under [root]. Create-only: fails if the target already
     * exists (callers map to 409).
     *
     * @throws FileExistsException if the target already exists.
     * @throws InvalidExchangePathException if the path escapes the boundary.
     * @return metadata for the newly created file.
     */
    fun writeNew(
        root: Path,
        relativePath: String,
        bytes: ByteArray,
        scope: ExchangeScope,
    ): ExchangeFileEntry {
        Files.createDirectories(root)
        val resolved = resolveWithin(root, relativePath)
        resolved.parent?.let { Files.createDirectories(it) }

        // Write straight to the target with CREATE_NEW: the open atomically fails with
        // FileAlreadyExistsException when the file already exists (create-only, with no exists-check
        // TOCTOU). A mid-write failure is left to propagate as-is: deleting `resolved` here would race a
        // concurrent writer that just won CREATE_NEW on the same path and unlink ITS file.
        try {
            Files.write(resolved, bytes, StandardOpenOption.CREATE_NEW)
        } catch (e: FileAlreadyExistsException) {
            logger.warnSafe(e, detail = { "file: $relativePath" }) { "A file already exists at the write target" }
            throw FileExistsException("File already exists: $relativePath")
        }

        // `resolved` is canonical (built from the resolver's real root), so relativize
        // against the canonical root to obtain the stored relative path.
        return toEntry(root.toRealPath(), resolved, scope)
    }

    /**
     * Read the UTF-8 text content of the entry [path] of the zip archive [archive] under [root]. The
     * archive is read in place and never modified; [path] is relative to the archive root.
     *
     * @throws InvalidExchangePathException if a path escapes its boundary or reaches a reserved entry.
     * @throws ExchangeArchiveException if [archive] is not a `.zip` regular file, or not a valid zip.
     * @throws NoSuchFileException if the archive or the entry does not exist.
     * @throws ExchangeFileTooLargeException if the decompressed entry exceeds the read limit.
     */
    fun readArchiveContent(
        root: Path,
        archive: String,
        path: String,
    ): ExchangeFileContent {
        val archiveFile = resolveArchive(root, archive)
        val entry = archives.readBytes(archiveFile, path)
        val lastModified = entry.lastModified ?: Files.getLastModifiedTime(archiveFile).toInstant()
        val size = entry.bytes.size.toLong()
        return ExchangeFileContent(
            content = decodeUtf8Strict(entry.bytes),
            etag = computeEtag(size, lastModified),
            mimeType = mimeTypeFor(entry.name),
            size = size,
        )
    }

    /**
     * Read the raw bytes of the entry [path] of the zip archive [archive] under [root] for download, with
     * its MIME type. See [readArchiveContent] for the failures.
     */
    fun readArchiveBytes(
        root: Path,
        archive: String,
        path: String,
    ): Pair<ByteArray, String?> {
        val entry = archives.readBytes(resolveArchive(root, archive), path)
        return entry.bytes to mimeTypeFor(entry.name)
    }

    /**
     * List one directory level of the zip archive [archive] under [root], sorted and paginated like
     * [listDirectory]. [path] is relative to the archive root (empty means the root) and so are the paths of
     * the entries returned. The archive is read in place and never modified; folders the zip does not name
     * explicitly are synthesized, and archiver noise and unsafe entry names are hidden.
     *
     * @return the page of entries and the total number of entries at this level.
     * @throws InvalidExchangePathException if a path escapes its boundary or reaches a reserved entry.
     * @throws ExchangeArchiveException if [archive] is not a `.zip` regular file, or not a valid zip.
     * @throws NoSuchFileException if the archive or [path] does not exist.
     * @throws NotDirectoryException if [path] names a file of the archive.
     */
    fun listArchiveDirectory(
        root: Path,
        archive: String,
        path: String,
        page: Int,
        pageSize: Int,
        sort: ExchangeDirectorySort = ExchangeDirectorySort.NAME,
    ): Pair<List<ExchangeDirectoryEntry>, Int> =
        archives.list(resolveArchive(root, archive), path, page, pageSize, comparatorFor(sort))

    /**
     * Extract the zip archive [path] under [root] into a folder named after it (without `.zip`), next to it.
     * The archive is kept. Create-only and all or nothing: an existing folder of that name is a conflict, and
     * a failure leaves nothing behind. See [ExchangeArchive.extract] for the guarantees and limits.
     *
     * @throws InvalidExchangePathException if the path escapes the scope or reaches a reserved entry, or the archive
     *   has no name besides its extension.
     * @throws ExchangeArchiveException if the path is not a `.zip` regular file, or the archive is invalid or unsafe.
     * @throws ExchangeExtractLimitException if a configured extraction limit is exceeded.
     * @throws NoSuchFileException if the archive does not exist.
     * @throws FileExistsException if the target folder already exists.
     * @return the created folder.
     */
    fun extractArchive(
        root: Path,
        path: String,
    ): ExchangeDirectoryEntry {
        val archiveFile = resolveArchive(root, path)
        val name = archiveFile.fileName.toString().dropLast(ZIP_EXTENSION.length)
        requireSafeName(name)
        val target = archiveFile.resolveSibling(name)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw FileExistsException("A folder named \"$name\" already exists")
        }
        archives.extract(archiveFile, target)
        return directoryEntryOf(root.toRealPath(), target)
    }

    /**
     * The canonical file of the zip archive [archivePath] under [root].
     *
     * @throws NoSuchFileException if it does not exist.
     * @throws ExchangeArchiveException if it is not a regular file (a link is not followed) named `*.zip`.
     */
    private fun resolveArchive(
        root: Path,
        archivePath: String,
    ): Path {
        val resolved = resolveWithin(root, archivePath.trim().trim('/'))
        if (!Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) throw NoSuchFileException(archivePath)
        val isZip =
            Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS) &&
                resolved.fileName.toString().endsWith(ZIP_EXTENSION, ignoreCase = true)
        if (!isZip) throw ExchangeArchiveException("Not a zip archive")
        return resolved
    }

    /**
     * Replace the UTF-8 text content of the existing file [relativePath] under [root].
     *
     * The counterpart of [writeNew]: the file must already exist. When [expectedEtag] is not null it
     * must match the file's current etag, so an edit made from a stale copy is refused instead of
     * silently overwriting a concurrent change (an agent may be editing the same file). The new
     * content is written to a temporary file in the same directory and moved over the target, so a
     * reader never sees a half-written file.
     *
     * @throws InvalidExchangePathException if the path escapes the scope boundary.
     * @throws java.nio.file.NoSuchFileException if the file does not exist (or is not a regular file).
     * @throws ExchangeEditConflictException if [expectedEtag] differs from the current etag.
     * @throws ExchangeFileTooLargeException if the content exceeds the configured read limit.
     * @return the content metadata of the file as now stored.
     */
    fun writeContent(
        root: Path,
        relativePath: String,
        content: String,
        expectedEtag: String?,
    ): ExchangeFileContent {
        val resolved = resolveWithin(root, relativePath)
        // NOFOLLOW_LINKS: a symlink is not a regular file here, so it is never replaced.
        if (!Files.isRegularFile(resolved, LinkOption.NOFOLLOW_LINKS)) throw NoSuchFileException(relativePath)

        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        // Refuse what could not be read back: the editor loads through the same cap.
        if (bytes.size.toLong() > config.readMaxSizeBytes) {
            throw ExchangeFileTooLargeException(
                "Content is too large to save (exceeds the ${config.readMaxSizeBytes}-byte limit)",
            )
        }
        if (expectedEtag != null && expectedEtag != currentEtag(resolved)) {
            throw ExchangeEditConflictException("The file was modified since it was opened")
        }

        val temp = Files.createTempFile(resolved.parent, ".", ".edit.tmp")
        try {
            Files.write(temp, bytes)
            // createTempFile is owner-only: keep the permissions the file had, as an in-place write would.
            runCatching { Files.setPosixFilePermissions(temp, Files.getPosixFilePermissions(resolved)) }
                .onFailure { e -> if (e !is UnsupportedOperationException) logger.debug(e) { "Could not copy permissions" } }
            try {
                Files.move(temp, resolved, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: AtomicMoveNotSupportedException) {
                Files.move(temp, resolved, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            // No-op after a successful move; removes the staging file when the write or move failed.
            Files.deleteIfExists(temp)
        }

        val lastModified = Files.getLastModifiedTime(resolved).toInstant()
        val size = bytes.size.toLong()
        return ExchangeFileContent(
            content = content,
            etag = computeEtag(size, lastModified),
            mimeType = mimeTypeFor(resolved.fileName.toString()),
            size = size,
        )
    }

    /** The etag [readContent] would report for [file] right now. */
    private fun currentEtag(file: Path): String =
        computeEtag(Files.size(file), Files.getLastModifiedTime(file).toInstant())

    /**
     * Delete [relativePath] under [root].
     *
     * @throws InvalidExchangePathException if the path escapes the scope boundary.
     * @throws java.nio.file.NoSuchFileException if the file does not exist.
     */
    fun delete(
        root: Path,
        relativePath: String,
    ) {
        val resolved = resolveWithin(root, relativePath)
        Files.delete(resolved)
    }

    /**
     * Create a new file named [filename] in the existing folder [directory] under [root]; a blank
     * [directory] means the scope root, which is created when it does not exist yet (as [writeNew] does).
     *
     * Create-only like [writeNew]. Unlike [writeNew], the folder is never created on the way: uploading
     * "into the folder I am looking at" must not resurrect a folder that was removed meanwhile.
     *
     * @throws InvalidExchangePathException if [filename] is not a plain, non-reserved name, or [directory] escapes
     *   the scope or reaches a reserved entry.
     * @throws NoSuchFileException if [directory] does not exist.
     * @throws NotDirectoryException if [directory] is not a directory (a link is not followed).
     * @throws FileExistsException if the target already exists.
     */
    fun writeNewIn(
        root: Path,
        directory: String,
        filename: String,
        bytes: ByteArray,
        scope: ExchangeScope,
    ): ExchangeFileEntry {
        requireSafeName(filename)
        val normalizedDirectory = directory.trim().trim('/')
        if (normalizedDirectory.isEmpty()) return writeNew(root, filename, bytes, scope)

        Files.createDirectories(root)
        val resolvedDirectory = resolveWithin(root, normalizedDirectory)
        if (!Files.exists(resolvedDirectory, LinkOption.NOFOLLOW_LINKS)) throw NoSuchFileException(normalizedDirectory)
        if (!Files.isDirectory(resolvedDirectory, LinkOption.NOFOLLOW_LINKS)) throw NotDirectoryException(normalizedDirectory)
        return writeNew(root, "$normalizedDirectory/$filename", bytes, scope)
    }

    /**
     * Create the folder [relativePath] under [root]. Its parent must already exist: no folder is created
     * on the way, so a typo in the path cannot scatter folders.
     *
     * @throws InvalidExchangePathException if the last segment is not a plain, non-reserved name, or the path
     *   escapes the scope or reaches a reserved entry.
     * @throws NoSuchFileException if the parent folder does not exist.
     * @throws FileAlreadyExistsException if something already has this name.
     */
    fun createDirectory(
        root: Path,
        relativePath: String,
    ): ExchangeDirectoryEntry {
        requireSafeName(relativePath.trimEnd('/').substringAfterLast('/'))
        Files.createDirectories(root)
        val resolved = resolveWithin(root, relativePath)
        Files.createDirectory(resolved)
        return directoryEntryOf(root.toRealPath(), resolved)
    }

    /**
     * Move or rename [from] to [to], both under [root]. Create-only: an existing destination is never replaced.
     *
     * The destination's parent must exist, and no folder is created on the way. A folder is refused, before
     * anything is changed, when it holds a reserved entry at any depth or any symbolic link (this service cannot
     * reuse the file tools' link projection, so a link is refused rather than relocated: fail-closed).
     *
     * @throws InvalidExchangePathException if a path escapes the scope or reaches a reserved entry, the source
     *   is the scope root or a link, the destination is the source or inside it, or the folder holds protected
     *   entries or links.
     * @throws NoSuchFileException if the source or the destination's parent does not exist.
     * @throws NotDirectoryException if the destination's parent is not a directory.
     * @throws FileExistsException if the destination already exists (a case-only rename of the same entry is not a conflict).
     */
    fun move(
        root: Path,
        from: String,
        to: String,
    ): ExchangeDirectoryEntry {
        // The raw last segment: a trailing ".." would be folded away by the resolution below.
        requireSafeName(to.trimEnd('/').substringAfterLast('/'))
        val source = resolveWithin(root, from)
        val target = resolveWithin(root, to)
        val canonicalRoot = root.toRealPath()
        if (source == canonicalRoot || target == canonicalRoot) {
            throw InvalidExchangePathException("Invalid path: the scope root cannot be moved")
        }
        if (source == target) throw InvalidExchangePathException("Invalid path: the destination is the source")

        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) throw NoSuchFileException(from)
        if (Files.isSymbolicLink(source)) throw InvalidExchangePathException("Invalid path: a symbolic link cannot be moved")

        val targetName = target.fileName.toString()
        requireSafeName(targetName)
        val targetParent = target.parent ?: throw InvalidExchangePathException("Invalid path: no destination folder")
        if (!Files.exists(targetParent)) throw NoSuchFileException(to)
        if (!Files.isDirectory(targetParent)) throw NotDirectoryException(to)

        if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            if (targetParent.toRealPath().resolve(targetName).startsWith(source.toRealPath())) {
                throw InvalidExchangePathException("Invalid path: Cannot move a folder inside itself")
            }
            inspectTree(source, refuseLinks = true, protectedMessage = "Folder contains protected entries and cannot be moved")
        }

        // The same entry under a name that differs by case only (a case-insensitive filesystem) is a rename, not a
        // collision. That one needs rename(2) itself: a plain move would see "the same file" and do nothing.
        val caseOnlyRename =
            source.parent == targetParent &&
                source.fileName.toString().equals(targetName, ignoreCase = true) &&
                runCatching { Files.isSameFile(source, target) }.getOrDefault(false)
        if (!caseOnlyRename && Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
            throw FileExistsException("An item with this name already exists: $to")
        }

        try {
            // Never REPLACE_EXISTING. ATOMIC_MOVE is reserved for the case-only rename because rename(2) silently
            // replaces a file that appeared meanwhile, whereas the plain move refuses to.
            when {
                caseOnlyRename -> Files.move(source, target, StandardCopyOption.ATOMIC_MOVE)
                else -> Files.move(source, target)
            }
        } catch (e: FileAlreadyExistsException) {
            logger.warnSafe(e, detail = { "target: $to" }) { "A move target appeared meanwhile" }
            throw FileExistsException("An item with this name already exists: $to")
        }
        return directoryEntryOf(canonicalRoot, target)
    }

    /**
     * Count what the folder [relativePath] holds, at any depth, without changing anything.
     *
     * @throws InvalidExchangePathException if the path is the scope root, escapes it, or the folder holds
     *   reserved entries (it could not be deleted, so there is nothing to confirm).
     * @throws NoSuchFileException if it does not exist.
     * @throws NotDirectoryException if it is not a directory (a link is not followed).
     */
    fun folderSummary(
        root: Path,
        relativePath: String,
    ): ExchangeFolderSummary {
        val directory = resolveFolderTarget(root, relativePath)
        val (files, directories) = inspectTree(directory, refuseLinks = false, protectedMessage = DELETE_PROTECTED_MESSAGE)
        return ExchangeFolderSummary(path = relativePath.trim('/'), files = files, directories = directories)
    }

    /**
     * Delete the folder [relativePath] and everything under it.
     *
     * The whole tree is inspected first and nothing is removed when it holds a reserved entry, so a refusal never
     * leaves a half-deleted folder. Links are deleted as links, never followed.
     *
     * @return the number of items removed, the folder itself excluded.
     * @throws InvalidExchangePathException see [folderSummary].
     * @throws NoSuchFileException if it does not exist.
     * @throws NotDirectoryException if it is not a directory.
     */
    fun deleteDirectory(
        root: Path,
        relativePath: String,
    ): Int {
        val directory = resolveFolderTarget(root, relativePath)
        val (files, directories) = inspectTree(directory, refuseLinks = false, protectedMessage = DELETE_PROTECTED_MESSAGE)
        deleteTree(directory)
        return files + directories
    }

    /**
     * Count what the files of [projectId] hold, at any depth, the scope root excluded, without changing anything. A
     * project that never had a file has none: nothing to count, not an error. Reserved entries and links are counted like
     * any other, since this is the figure shown before the whole project is deleted.
     */
    fun projectFileSummary(
        namespaceId: UUID,
        projectId: UUID,
    ): ExchangeFolderSummary {
        val root = projectRoot(namespaceId, projectId)
        var files = 0
        var directories = 0
        if (Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (dir != root) directories++
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        files++
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }
        return ExchangeFolderSummary(path = "", files = files, directories = directories)
    }

    /**
     * Delete everything the service keeps for [projectId]: its whole directory, files included. Unlike
     * [deleteDirectory], nothing is protected: the project is going away, so a reserved entry (a `.git` an agent created)
     * goes with it. Links are removed as links, never followed. Idempotent: a project with no directory removes nothing.
     *
     * The path is built from the two ids, and checked to be a direct child of `<namespaceDirectory>/projects`, so no value
     * can point it anywhere else.
     *
     * @return the number of files and folders removed, the project directory included.
     * @throws IOException when an entry cannot be deleted: what was removed stays removed, and a second call finishes.
     */
    fun deleteProjectDirectory(
        namespaceId: UUID,
        projectId: UUID,
    ): Int {
        val projects = namespaceDirectory(namespaceId).resolve("projects").normalize()
        val directory = projectDirectory(namespaceId, projectId).normalize()
        check(directory.parent == projects && directory.fileName.toString() == projectId.toString()) {
            "Refusing to delete a directory that is not a project directory: $directory"
        }
        var removed = 0
        if (Files.exists(directory, LinkOption.NOFOLLOW_LINKS)) {
            Files.walkFileTree(
                directory,
                object : SimpleFileVisitor<Path>() {
                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        // A concurrent delete already did the job.
                        runCatching { Files.delete(file) }.onFailure { if (it !is NoSuchFileException) throw it }
                        removed++
                        return FileVisitResult.CONTINUE
                    }

                    override fun postVisitDirectory(
                        dir: Path,
                        exc: IOException?,
                    ): FileVisitResult {
                        if (exc != null) throw exc
                        runCatching { Files.delete(dir) }.onFailure { if (it !is NoSuchFileException) throw it }
                        removed++
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }
        return removed
    }

    /** The existing folder [relativePath], never the scope root and never a link. */
    private fun resolveFolderTarget(
        root: Path,
        relativePath: String,
    ): Path {
        val resolved = resolveWithin(root, relativePath)
        if (resolved == root.toRealPath()) throw InvalidExchangePathException("Invalid path: the scope root cannot be targeted")
        if (!Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) throw NoSuchFileException(relativePath)
        if (!Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS)) throw NotDirectoryException(relativePath)
        return resolved
    }

    /**
     * Walk [start] without following links and return its number of files (links count as files) and of
     * sub-folders, [start] excluded.
     *
     * Throws [InvalidExchangePathException] with [protectedMessage] on the first reserved entry, at any depth,
     * and when [refuseLinks] on the first symbolic link. A failure to read an entry propagates as an
     * [IOException]: a tree that cannot be inspected completely is not touched.
     */
    private fun inspectTree(
        start: Path,
        refuseLinks: Boolean,
        protectedMessage: String,
    ): Pair<Int, Int> {
        var files = 0
        var directories = 0
        Files.walkFileTree(
            start,
            emptySet(),
            Int.MAX_VALUE,
            object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(
                    dir: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (reservedEntries.reserves(dir.fileName?.toString())) throw InvalidExchangePathException(protectedMessage)
                    if (dir != start) directories++
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(
                    file: Path,
                    attrs: BasicFileAttributes,
                ): FileVisitResult {
                    if (reservedEntries.reserves(file.fileName?.toString())) throw InvalidExchangePathException(protectedMessage)
                    if (refuseLinks && attrs.isSymbolicLink) {
                        throw InvalidExchangePathException("Folder contains symbolic links and cannot be moved")
                    }
                    files++
                    return FileVisitResult.CONTINUE
                }
            },
        )
        return files to directories
    }

    /**
     * Refuse a name that is not one plain path segment: empty, `.`, `..`, holding a separator or a NUL, too
     * long, or reserved. The message does not echo the name.
     */
    private fun requireSafeName(name: String) {
        val unsafe =
            name.isBlank() ||
                name == "." ||
                name == ".." ||
                name.any { it == '/' || it == '\\' || it == '\u0000' } ||
                name.length > MAX_SEGMENT_LENGTH ||
                reservedEntries.reserves(name)
        if (unsafe) throw InvalidExchangePathException("Invalid name: it must be a single, non-reserved name")
    }

    private fun directoryEntryOf(
        canonicalRoot: Path,
        path: Path,
    ): ExchangeDirectoryEntry = toDirectoryEntry(canonicalRoot, path) ?: throw IOException("Entry is not available")

    /**
     * Read [resolved] fully into memory but never allocate more than the configured read cap: reads
     * at most [ExchangeStorageConfigProperties.readMaxSizeBytes] + 1 bytes, so a file that grows past
     * the cap *during* the read cannot cause an OutOfMemoryError (no size-check-then-read-all TOCTOU).
     * Throws [ExchangeFileTooLargeException] when the file exceeds the cap. Propagates
     * [java.nio.file.NoSuchFileException] (missing → 404) and other [IOException] (e.g. a directory →
     * 400) so the controller error mapping is unchanged.
     */
    private fun readWithinLimit(resolved: Path): ByteArray {
        val limit = config.readMaxSizeBytes
        val probe = (limit + 1).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val bytes = Files.newInputStream(resolved).use { it.readNBytes(probe) }
        if (bytes.size.toLong() > limit) {
            throw ExchangeFileTooLargeException("File is too large to read (exceeds the $limit-byte limit)")
        }
        return bytes
    }

    /**
     * Decode [bytes] as strict UTF-8, throwing [java.nio.charset.CharacterCodingException]
     * ([java.nio.charset.MalformedInputException]) on invalid input — matching [Files.readString] so
     * the controller keeps mapping a non-UTF-8 read to 400.
     */
    private fun decodeUtf8Strict(bytes: ByteArray): String =
        StandardCharsets.UTF_8
            .newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()

    /**
     * Resolve [relativePath] under [root], guarding only against path traversal (the resolved
     * path must stay within [root]). No sensitive-file deny-list is applied — this is the
     * user-driven exchange, not LLM file access.
     */
    private fun resolveWithin(
        root: Path,
        relativePath: String,
    ): Path {
        if (relativePath.isBlank()) {
            throw InvalidExchangePathException("Invalid path: path must not be blank")
        }
        if (relativePath.split('/', '\\').any { it.length > MAX_SEGMENT_LENGTH }) {
            throw InvalidExchangePathException("Invalid path: path segment too long ($relativePath)")
        }
        assertNotReserved(relativePath.split('/', '\\'), relativePath)
        // Does not create [root]: reads/deletes of a never-written scope surface as
        // NoSuchFileException (→ 404) instead of materialising empty shard directories. Writers
        // create the root before calling this (see writeNew).
        val canonicalRoot = root.toRealPath()
        val resolved =
            try {
                canonicalRoot.resolve(relativePath).normalize()
            } catch (e: java.nio.file.InvalidPathException) {
                // e.g. a NUL byte or other OS-illegal character in the path: a client bad-input case,
                // not a server error. InvalidPathException extends IllegalArgumentException, so map it
                // to the same 400 as the other path validations rather than letting it surface as 500.
                throw InvalidExchangePathException("Invalid path: illegal characters in '$relativePath'")
            }
        if (!resolved.startsWith(canonicalRoot)) {
            throw InvalidExchangePathException("Invalid path: path traversal not allowed ($relativePath)")
        }
        // normalize() is lexical and does not follow symlinks, so a symlink *inside* the root could
        // still point outside it. Canonicalize the deepest existing ancestor (the file itself for a
        // read/delete, the parent dir for a create) and require it to stay within the canonical root.
        val deepestExisting = generateSequence(resolved) { it.parent }.first(Files::exists)
        val canonicalTarget = deepestExisting.toRealPath()
        if (!canonicalTarget.startsWith(canonicalRoot)) {
            throw InvalidExchangePathException("Invalid path: path traversal not allowed ($relativePath)")
        }
        // Re-check on the canonical path, not just the requested one: a symlink inside the root
        // (`docs -> .git`) resolves to a target that is legitimately within the root, so the
        // lexical check above would not see the reserved entry it aliases.
        assertNotReserved(canonicalRoot.relativize(canonicalTarget).map { it.toString() }, relativePath)
        return resolved
    }

    /**
     * Refuse any path that reaches an entry reserved by a feature (see [ExchangeReservedEntries]).
     *
     * Applied to every scope: nothing legitimately manages such an entry through this API, so the
     * rule needs no knowledge of whether the feature is configured.
     */
    private fun assertNotReserved(
        segments: List<String>,
        relativePath: String,
    ) {
        if (segments.any { reservedEntries.reserves(it) }) {
            throw InvalidExchangePathException("Invalid path: reserved entry is not accessible ($relativePath)")
        }
    }

    /**
     * List one directory level under [root], sorted and paginated.
     *
     * The companion to [listManifest], and the only listing usable on a repository: a checkout with
     * its dependencies holds tens of thousands of files, which is neither readable as a flat list
     * nor cheap to walk on every open. Here the cost is bounded by the size of one directory.
     *
     * [relativePath] is the directory to list; empty (or `/`) means the scope root itself. Entries
     * are sorted with directories first, then by name or, with [ExchangeDirectorySort.MODIFIED], by
     * last modification time, most recent first (ties by name). The sort is applied before the
     * pagination, so every page follows the requested order.
     *
     * Symlinks are skipped, matching [listManifest]: attributes are read without following them, so
     * an entry that is neither a regular file nor a directory is dropped rather than followed out
     * of the scope. Reserved entries are excluded, as everywhere else in this API.
     *
     * @return the page of entries and the total number of entries in the directory.
     * @throws InvalidExchangePathException if the path escapes the scope or reaches a reserved entry.
     * @throws java.nio.file.NoSuchFileException if the directory does not exist.
     * @throws java.nio.file.NotDirectoryException if the path denotes a file.
     */
    fun listDirectory(
        root: Path,
        relativePath: String,
        page: Int,
        pageSize: Int,
        sort: ExchangeDirectorySort = ExchangeDirectorySort.NAME,
    ): Pair<List<ExchangeDirectoryEntry>, Int> {
        val normalizedRequest = relativePath.trim().trim('/')
        val directory =
            when {
                normalizedRequest.isEmpty() -> root
                else -> resolveWithin(root, normalizedRequest)
            }

        // A scope nobody has written to yet is empty, not an error — same contract as the manifest.
        if (!Files.exists(root)) return emptyList<ExchangeDirectoryEntry>() to 0
        if (!Files.exists(directory)) throw NoSuchFileException(normalizedRequest)
        if (!Files.isDirectory(directory)) throw NotDirectoryException(normalizedRequest)

        // Both sides must be canonical, and the stream must come from the canonical directory:
        // on macOS `/var` is a symlink to `/private/var`, so relativising entries yielded by a
        // non-canonical directory against a canonical root produces a path full of `..`.
        val canonicalRoot = root.toRealPath()
        val canonicalDirectory = directory.toRealPath()
        val all =
            Files.newDirectoryStream(canonicalDirectory).use { stream ->
                stream.mapNotNull { entry -> toDirectoryEntry(canonicalRoot, entry) }
            }

        val sorted = all.sortedWith(comparatorFor(sort))
        val from = (page.coerceAtLeast(0).toLong() * pageSize.coerceAtLeast(1)).coerceAtMost(sorted.size.toLong()).toInt()
        return sorted.drop(from).take(pageSize.coerceAtLeast(1)) to sorted.size
    }

    /** Directories first, then the requested order; the name breaks every tie so the order is stable across pages. */
    private fun comparatorFor(sort: ExchangeDirectorySort): Comparator<ExchangeDirectoryEntry> =
        when (sort) {
            ExchangeDirectorySort.NAME ->
                compareByDescending<ExchangeDirectoryEntry> { it.directory }.thenBy { it.name.lowercase() }
            ExchangeDirectorySort.MODIFIED ->
                compareByDescending<ExchangeDirectoryEntry> { it.directory }
                    .thenByDescending(nullsFirst()) { it.lastModified }
                    .thenBy { it.name.lowercase() }
        }

    /**
     * Map one directory child, or null when it must not be listed.
     *
     * Attributes are read with [LinkOption.NOFOLLOW_LINKS] so a symlink is recognised as such and
     * dropped, rather than silently resolved — possibly to a target outside the scope.
     */
    private fun toDirectoryEntry(
        canonicalRoot: Path,
        entry: Path,
    ): ExchangeDirectoryEntry? {
        val name = entry.fileName?.toString() ?: return null
        if (reservedEntries.reserves(name)) return null

        val attributes =
            runCatching {
                Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrElse { e ->
                // A concurrent delete is expected; anything else is worth a line but not a failure
                // of the whole listing.
                if (e !is NoSuchFileException) logger.warnSafe(e, detail = { "entry: $entry" }) { "Skipping an exchange entry" }
                return null
            }
        if (!attributes.isRegularFile && !attributes.isDirectory) return null

        val relative = canonicalRoot.relativize(entry).joinToString("/") { it.toString() }
        return ExchangeDirectoryEntry(
            path = relative,
            name = name,
            directory = attributes.isDirectory,
            size = attributes.size().takeUnless { attributes.isDirectory },
            lastModified = attributes.lastModifiedTime().toInstant(),
            mimeType = if (attributes.isDirectory) null else mimeTypeFor(name),
        )
    }

    /** Map a regular file to an [ExchangeFileEntry], with its path relative to [baseRoot]. */
    private fun toEntry(
        baseRoot: Path,
        file: Path,
        scope: ExchangeScope,
    ): ExchangeFileEntry {
        val size = Files.size(file)
        val lastModified = Files.getLastModifiedTime(file).toInstant()
        val relativePath = baseRoot.relativize(file).joinToString("/") { it.toString() }
        return ExchangeFileEntry(
            path = relativePath,
            filename = file.fileName.toString(),
            size = size,
            lastModified = lastModified,
            mimeType = mimeTypeFor(file.fileName.toString()),
            scope = scope,
            etag = computeEtag(size, lastModified),
        )
    }

    /** A display/Content-Type hint derived from the filename extension (no per-file I/O). */
    private fun mimeTypeFor(filename: String): String? = URLConnection.guessContentTypeFromName(filename) ?: textMimeFallback(filename)

    /** Fallback for common text formats `guessContentTypeFromName` doesn't recognise (md/csv/yaml/log…). */
    private fun textMimeFallback(filename: String): String? =
        when (filename.substringAfterLast('.', "").lowercase()) {
            "md", "markdown", "csv", "tsv", "yaml", "yml", "log", "txt" -> "text/plain"
            "json" -> "application/json"
            else -> null
        }

    /** Short, stable entity tag derived from a file's size and modification time. */
    private fun computeEtag(
        size: Long,
        lastModified: Instant,
    ): String = Integer.toHexString("$size:${lastModified.toEpochMilli()}".hashCode())
}
