package io.whozoss.agentos.exchange

import io.whozoss.agentos.logging.warnSafe
import io.whozoss.agentos.sdk.api.exchange.ExchangeDirectoryEntry
import mu.KLogging
import java.io.Closeable
import java.io.IOException
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * Delete [directory] and everything under it. Links are deleted as links, never followed, and an entry
 * that a concurrent delete already removed is not an error.
 */
internal fun deleteTree(directory: Path) {
    Files.walkFileTree(
        directory,
        object : SimpleFileVisitor<Path>() {
            override fun visitFile(
                file: Path,
                attrs: BasicFileAttributes,
            ): FileVisitResult {
                // A concurrent delete already did the job.
                runCatching { Files.delete(file) }.onFailure { if (it !is NoSuchFileException) throw it }
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(
                dir: Path,
                exc: IOException?,
            ): FileVisitResult {
                if (exc != null) throw exc
                runCatching { Files.delete(dir) }.onFailure { if (it !is NoSuchFileException) throw it }
                return FileVisitResult.CONTINUE
            }
        },
    )
}

/** A file of an archive, read into memory: its leaf [name], its [bytes] and its modification time when known. */
internal class ArchiveEntryBytes(
    val name: String,
    val bytes: ByteArray,
    val lastModified: Instant?,
)

/**
 * Everything the file exchange does with a zip archive: list one level of it, read one entry, extract it.
 *
 * Not a Spring bean: [ExchangeStorageService] builds it and hands it paths it already resolved and
 * checked against the scope root, so this class never resolves a user path against a scope itself.
 *
 * Built on [ZipFile] (the JDK, no dependency) rather than the zip file system, because [ZipFile] returns the
 * raw entry names: they are validated here, whereas the file system folds names such as `../x` behind our
 * back. The archive is opened for the duration of one call only.
 *
 * Entry names are decoded as UTF-8 and, when that fails, as CP437 (the historic zip charset); entries that
 * carry the zip UTF-8 flag are decoded as UTF-8 in both cases. An entry whose name is unsafe (absolute, `..`,
 * a reserved name such as `.git`, ...) is invisible while browsing and refuses an extraction. Archiver noise
 * (`__MACOSX`, `.DS_Store`) is hidden while browsing and skipped when extracting. Nested archives are plain
 * files: they are never opened.
 */
internal class ExchangeArchive(
    private val config: ExchangeStorageConfigProperties,
    private val reservedEntries: List<ExchangeReservedEntries>,
    private val mimeTypeFor: (String) -> String?,
) {
    companion object : KLogging() {
        private const val MAX_SEGMENT_LENGTH = 255
        private const val STAGING_PREFIX = ".extract-"
        private const val INVALID_ARCHIVE_MESSAGE = "Not a valid zip archive"
        private const val UNSAFE_ENTRY_MESSAGE = "Archive contains an unsafe entry name"
        private const val CONFLICT_MESSAGE = "Archive contains conflicting entries"
        private const val COPY_BUFFER_SIZE = 8 * 1024
        private val CP437: Charset = Charset.forName("IBM437")
        private val DRIVE_PREFIX = Regex("^[A-Za-z]:")
    }

    private enum class Kind { SAFE, UNSAFE, NOISE }

    private class ArchiveEntry(
        val entry: ZipEntry,
        val segments: List<String>,
        val kind: Kind,
        val directory: Boolean,
    )

    /** An opened archive and its classified entries. */
    private class Scanned(
        val zip: ZipFile,
        val entries: List<ArchiveEntry>,
    ) : Closeable {
        override fun close() = zip.close()
    }

    /**
     * List one directory level of [archive], sorted by [comparator] and paginated like a real directory.
     * [path] is relative to the archive root; empty means the root.
     *
     * @return the page of entries (paths relative to the archive root) and the total number of entries.
     * @throws InvalidExchangePathException if [path] is unsafe or reaches a reserved entry.
     * @throws ExchangeArchiveException if the archive is not a valid zip.
     * @throws NoSuchFileException if [path] names nothing in the archive.
     * @throws NotDirectoryException if [path] names a file.
     */
    fun list(
        archive: Path,
        path: String,
        page: Int,
        pageSize: Int,
        comparator: Comparator<ExchangeDirectoryEntry>,
    ): Pair<List<ExchangeDirectoryEntry>, Int> {
        val requested = normalizeRequestPath(path)
        val children = open(archive).use { childrenOf(it.entries, requested) }

        val all =
            children.map { (name, child) ->
                val childPath = (requested + name).joinToString("/")
                when {
                    child.directory ->
                        ExchangeDirectoryEntry(
                            path = childPath,
                            name = name,
                            directory = true,
                            size = null,
                            lastModified = child.entry?.lastModifiedTime?.toInstant(),
                            mimeType = null,
                        )
                    else ->
                        ExchangeDirectoryEntry(
                            path = childPath,
                            name = name,
                            directory = false,
                            size = child.entry?.size?.takeIf { it >= 0 },
                            lastModified = child.entry?.lastModifiedTime?.toInstant(),
                            mimeType = mimeTypeFor(name),
                        )
                }
            }
        val sorted = all.sortedWith(comparator)
        val from = (page.coerceAtLeast(0).toLong() * pageSize.coerceAtLeast(1)).coerceAtMost(sorted.size.toLong()).toInt()
        return sorted.drop(from).take(pageSize.coerceAtLeast(1)) to sorted.size
    }

    private class Child(
        val directory: Boolean,
        /** The zip entry to take the size and time from: the file itself, or an explicit directory entry. */
        val entry: ZipEntry?,
    )

    /** The children of [requested], directories winning over a file of the same name. */
    private fun childrenOf(
        entries: List<ArchiveEntry>,
        requested: List<String>,
    ): Map<String, Child> {
        val children = linkedMapOf<String, Child>()
        var exists = requested.isEmpty()
        var isFile = false
        for (e in entries) {
            if (e.kind != Kind.SAFE) continue
            if (e.segments == requested) {
                // The requested path itself: a directory entry makes the (maybe empty) folder exist.
                if (e.directory) exists = true else isFile = true
            } else if (e.segments.startsWith(requested)) {
                exists = true
                val name = e.segments[requested.size]
                val isLeaf = e.segments.size == requested.size + 1
                val directory = !isLeaf || e.directory
                val explicit = e.entry.takeIf { isLeaf }
                val previous = children[name]
                if (previous == null || (directory && !previous.directory) || (directory && previous.entry == null && explicit != null)) {
                    children[name] = Child(directory, explicit)
                }
            }
        }
        when {
            exists -> Unit
            isFile -> throw NotDirectoryException(requested.joinToString("/"))
            else -> throw NoSuchFileException(requested.joinToString("/"))
        }
        return children
    }

    /**
     * Read the file [path] of [archive] fully into memory, never more than the configured read cap: the
     * entry is read through a probe of the cap plus one byte, and its declared size is never trusted, so a
     * highly compressed entry cannot exhaust the memory.
     *
     * @throws InvalidExchangePathException if [path] is unsafe or reaches a reserved entry.
     * @throws ExchangeArchiveException if the archive is not a valid zip.
     * @throws NoSuchFileException if the archive holds no such entry.
     * @throws IOException (generic, mapped to 400) if [path] names a folder.
     * @throws ExchangeFileTooLargeException if the decompressed entry exceeds the cap.
     */
    fun readBytes(
        archive: Path,
        path: String,
    ): ArchiveEntryBytes {
        val requested = normalizeRequestPath(path)
        if (requested.isEmpty()) throw InvalidExchangePathException("Invalid path: path must not be blank")
        return open(archive).use { scanned ->
            val safe = scanned.entries.filter { it.kind == Kind.SAFE }
            val file = safe.firstOrNull { it.segments == requested && !it.directory }
            val isDirectory = safe.any { it.segments.startsWith(requested) && (it.segments.size > requested.size || it.directory) }
            when {
                file != null && !isDirectory -> readEntry(scanned.zip, file, requested.last())
                isDirectory -> throw IOException("Entry is a directory")
                else -> throw NoSuchFileException(requested.joinToString("/"))
            }
        }
    }

    private fun readEntry(
        zip: ZipFile,
        archiveEntry: ArchiveEntry,
        name: String,
    ): ArchiveEntryBytes {
        val limit = config.readMaxSizeBytes
        val probe = (limit + 1).coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val bytes =
            try {
                zip.getInputStream(archiveEntry.entry).use { it.readNBytes(probe) }
            } catch (e: ZipException) {
                logger.warnSafe(e) { "Unreadable archive entry" }
                throw ExchangeArchiveException(INVALID_ARCHIVE_MESSAGE)
            }
        if (bytes.size.toLong() > limit) {
            throw ExchangeFileTooLargeException("File is too large to read (exceeds the $limit-byte limit)")
        }
        return ArchiveEntryBytes(name, bytes, archiveEntry.entry.lastModifiedTime?.toInstant())
    }

    /**
     * Extract [archive] into the new folder [target], all or nothing.
     *
     * The whole archive is validated before anything is written (entry names, count, depth, conflicts). It is
     * then unpacked into a hidden staging folder next to [target], and that folder is renamed to [target] in
     * one step, so nothing partial is ever visible under [target]. On any failure the staging folder is deleted.
     * Every entry becomes a regular file or a folder: no link is ever created, and the number of bytes
     * actually written (never the declared sizes) is held under the configured limit.
     *
     * @throws ExchangeArchiveException if the archive is not valid, has an unsafe entry name, or conflicting entries.
     * @throws ExchangeExtractLimitException if a configured limit is exceeded.
     * @throws FileExistsException if [target] appeared meanwhile.
     */
    fun extract(
        archive: Path,
        target: Path,
    ) {
        open(archive).use { scanned ->
            val entries = validateForExtraction(scanned.entries)
            val parent = target.parent ?: throw IOException("Entry is not available")
            val staging = Files.createTempDirectory(parent, STAGING_PREFIX)
            try {
                // createTempDirectory is owner-only: keep the permissions the surrounding folder has.
                runCatching { Files.setPosixFilePermissions(staging, Files.getPosixFilePermissions(parent)) }
                    .onFailure { e -> if (e !is UnsupportedOperationException) logger.debug(e) { "Could not copy permissions" } }
                writeEntries(scanned.zip, entries, staging)
                moveIntoPlace(staging, target)
            } catch (t: Throwable) {
                runCatching { deleteTree(staging) }
                    .onFailure { e -> logger.warnSafe(e) { "Could not remove the staging folder of a failed extraction" } }
                throw t
            }
        }
    }

    /** The entries to write, or the refusal of the whole archive. Nothing is written yet. */
    private fun validateForExtraction(entries: List<ArchiveEntry>): List<ArchiveEntry> {
        val limits = config.extract
        val kept = mutableListOf<ArchiveEntry>()
        for (e in entries) {
            if (e.kind == Kind.UNSAFE) throw ExchangeArchiveException(UNSAFE_ENTRY_MESSAGE)
            if (e.kind == Kind.NOISE) continue
            if (e.segments.size > limits.maxDepth) {
                throw ExchangeExtractLimitException("Archive exceeds the extraction depth of ${limits.maxDepth} folders")
            }
            kept += e
            if (kept.size > limits.maxEntries) {
                throw ExchangeExtractLimitException("Archive exceeds the extraction limit of ${limits.maxEntries} entries")
            }
        }

        // Two files of the same name, or a file that is also a folder (explicit or implied by a deeper entry).
        val files = hashSetOf<String>()
        val directories = hashSetOf<String>()
        for (e in kept) {
            val key = e.segments.joinToString("/")
            for (depth in 1 until e.segments.size) directories.add(e.segments.take(depth).joinToString("/"))
            if (e.directory) {
                directories.add(key)
            } else if (!files.add(key)) {
                throw ExchangeArchiveException(CONFLICT_MESSAGE)
            }
        }
        if (files.any { it in directories }) throw ExchangeArchiveException(CONFLICT_MESSAGE)
        return kept
    }

    private fun writeEntries(
        zip: ZipFile,
        entries: List<ArchiveEntry>,
        staging: Path,
    ) {
        val limit = config.extract.maxTotalSizeBytes
        var written = 0L
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        for (e in entries) {
            val destination =
                try {
                    staging.resolve(e.segments.joinToString("/")).normalize()
                } catch (ex: InvalidPathException) {
                    throw ExchangeArchiveException(UNSAFE_ENTRY_MESSAGE)
                }
            // Defence in depth: the names were validated, the destination must still be inside the staging folder.
            if (!destination.startsWith(staging) || destination == staging) throw ExchangeArchiveException(UNSAFE_ENTRY_MESSAGE)

            if (e.directory) {
                Files.createDirectories(destination)
                continue
            }
            destination.parent?.let { Files.createDirectories(it) }
            zip.getInputStream(e.entry).use { input ->
                Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        written += read
                        if (written > limit) {
                            throw ExchangeExtractLimitException("Archive exceeds the extraction limit of $limit bytes")
                        }
                        output.write(buffer, 0, read)
                    }
                }
            }
            e.entry.lastModifiedTime?.let { time -> runCatching { Files.setLastModifiedTime(destination, time) } }
        }
    }

    /**
     * A plain rename, never `ATOMIC_MOVE` nor `REPLACE_EXISTING`: rename(2) would silently replace an empty
     * folder that appeared meanwhile, whereas the plain move refuses to.
     */
    private fun moveIntoPlace(
        staging: Path,
        target: Path,
    ) {
        try {
            Files.move(staging, target)
        } catch (e: FileAlreadyExistsException) {
            logger.warnSafe(e) { "Extraction target appeared meanwhile" }
            throw FileExistsException("A folder named \"${target.fileName}\" already exists")
        }
    }

    /**
     * Open [archive] and classify its entries: names decoded as UTF-8 first, then as CP437 when that fails.
     *
     * @throws ExchangeArchiveException if neither decoding gives a readable zip.
     */
    private fun open(archive: Path): Scanned =
        try {
            scan(archive, StandardCharsets.UTF_8)
        } catch (e: ZipException) {
            reopenAsCp437(archive, e)
        } catch (e: IllegalArgumentException) {
            reopenAsCp437(archive, e)
        }

    private fun reopenAsCp437(
        archive: Path,
        first: Exception,
    ): Scanned =
        try {
            scan(archive, CP437)
        } catch (e: ZipException) {
            logger.warnSafe(e, detail = { "first attempt: ${first.message}" }) { "Not a valid zip archive" }
            throw ExchangeArchiveException(INVALID_ARCHIVE_MESSAGE)
        } catch (e: IllegalArgumentException) {
            logger.warnSafe(e, detail = { "first attempt: ${first.message}" }) { "Not a valid zip archive" }
            throw ExchangeArchiveException(INVALID_ARCHIVE_MESSAGE)
        }

    private fun scan(
        archive: Path,
        charset: Charset,
    ): Scanned {
        val zip = ZipFile(archive.toFile(), charset)
        try {
            return Scanned(zip, zip.entries().asSequence().map { classify(it) }.toList())
        } catch (t: Throwable) {
            zip.close()
            throw t
        }
    }

    /**
     * Normalize an entry name: backslashes become separators, one trailing separator (a folder) is dropped, empty
     * segments are ignored. A name is unsafe when it is absolute, drive-prefixed, holds a NUL, a `.` or `..`
     * segment, a segment that is too long, or a reserved one; it is noise when it belongs to archiver metadata.
     */
    private fun classify(entry: ZipEntry): ArchiveEntry {
        val raw = entry.name.replace('\\', '/')
        val segments = raw.removeSuffix("/").split('/').filter { it.isNotEmpty() }
        val unsafe =
            raw.startsWith("/") ||
                DRIVE_PREFIX.containsMatchIn(raw) ||
                raw.contains('\u0000') ||
                segments.isEmpty() ||
                segments.any { it == "." || it == ".." || it.length > MAX_SEGMENT_LENGTH || reservedEntries.reserves(it) }
        val noise = segments.any { it == "__MACOSX" } || segments.lastOrNull() == ".DS_Store"
        val kind =
            when {
                unsafe -> Kind.UNSAFE
                noise -> Kind.NOISE
                else -> Kind.SAFE
            }
        return ArchiveEntry(entry, segments, kind, raw.endsWith("/"))
    }

    /**
     * Normalize a request path inside the archive. Empty means the archive root.
     *
     * @throws InvalidExchangePathException if a segment is `.` or `..`, reserved, too long, or holds a backslash or NUL.
     */
    private fun normalizeRequestPath(path: String): List<String> {
        val trimmed = path.trim().trim('/')
        val segments = trimmed.split('/').filter { it.isNotEmpty() }
        when {
            trimmed.any { it == '\\' || it == '\u0000' } ->
                throw InvalidExchangePathException("Invalid path: illegal characters")
            segments.any { it == "." || it == ".." } ->
                throw InvalidExchangePathException("Invalid path: path traversal not allowed")
            segments.any { it.length > MAX_SEGMENT_LENGTH } ->
                throw InvalidExchangePathException("Invalid path: path segment too long")
            segments.any { reservedEntries.reserves(it) } ->
                throw InvalidExchangePathException("Invalid path: reserved entry is not accessible")
        }
        return segments
    }

    private fun List<String>.startsWith(prefix: List<String>): Boolean = size >= prefix.size && subList(0, prefix.size) == prefix
}
