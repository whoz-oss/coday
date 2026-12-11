package io.whozoss.agentos.plugins.file

import io.whozoss.agentos.sdk.util.SensitiveFileDetector
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.absolute
import kotlin.io.path.pathString

/**
 * Default deny-list of sensitive file patterns.
 * Delegates to [SensitiveFileDetector.DEFAULT_SENSITIVE_PATTERNS] as the single source of truth.
 */
object SensitiveFilePatterns {
    val DEFAULT_PATTERNS: List<String> get() = SensitiveFileDetector.DEFAULT_SENSITIVE_PATTERNS
}

/**
 * Boundary-safe path resolver with segment-by-segment traversal.
 *
 * Accepts plain relative paths (e.g. "src/main.ts", "a/b/c.txt").
 * The configured [rootPath] is an internal implementation detail — callers
 * and the LLM agent never see it.
 *
 * Security features:
 * - Segment-by-segment traversal with lstat() at each step
 * - Symlink resolution with boundary validation
 * - Deny-list for sensitive file patterns
 * - Path traversal attack prevention
 * - Null byte and URL encoding rejection
 *
 * A segment not found byte-for-byte is looked up by Unicode equivalence (NFC, with U+202F and U+00A0
 * folded to a space) among the entries of its parent: a unique match resolves to the real on-disk name,
 * several matches are an error. Names on disk are never changed.
 *
 * @property rootPath The root directory for boundary enforcement
 * @property denyPatterns List of glob-style patterns to block (e.g., "*.key", ".env")
 */
class BoundaryPathResolver(
    private val rootPath: Path,
    private val denyPatterns: List<String> = SensitiveFilePatterns.DEFAULT_PATTERNS,
) {
    private val rootCanonical = rootPath.toRealPath()

    /**
     * Resolve a relative path with boundary enforcement and symlink validation.
     *
     * @param relativePath Relative path (e.g. "src/main.ts" or "dir/") to resolve
     * @param createIntent If true, allows missing path segments (for file creation)
     * @return Canonicalized absolute path that is guaranteed to be within the root
     * @throws IllegalArgumentException if path escapes boundary, contains dangerous sequences,
     *         matches deny-list, or doesn't exist (when createIntent=false)
     */
    fun resolve(
        relativePath: String,
        createIntent: Boolean = false,
    ): Path {
        // 1. Reject dangerous sequences
        if (relativePath.contains('\u0000') || relativePath.contains("%00") ||
            relativePath.contains("%2F", ignoreCase = true) ||
            relativePath.contains("%5C", ignoreCase = true)
        ) {
            throw IllegalArgumentException("Invalid path: illegal characters detected in $relativePath")
        }

        // 2. Normalize and validate path traversal
        val normalized = Path.of(relativePath).normalize()
        val normalizedStr = normalized.pathString

        // Check for path traversal attempts
        if (normalizedStr.startsWith("..") || normalizedStr.contains("${Path.of("").fileSystem.separator}..")) {
            throw IllegalArgumentException("Invalid path: path traversal not allowed ($relativePath)")
        }

        // 3. Split into segments
        val segments = normalized.map { it.pathString }

        // Empty path resolves to root
        if (segments.isEmpty()) {
            return rootCanonical
        }

        // 4. Validate segment lengths
        segments.forEach { segment ->
            if (segment.length > 255) {
                throw IllegalArgumentException("Invalid path: segment exceeds 255 characters in $relativePath")
            }
        }

        // Deny lexical aliases too, including case variants on case-insensitive volumes.
        segments.forEach(::validateSegment)

        // 5. Segment-by-segment traversal with symlink validation
        var canonicalCursor = rootCanonical
        var lexicalCursor = rootPath.absolute().normalize()

        for ((idx, requestedSegment) in segments.withIndex()) {
            var segment = requestedSegment
            lexicalCursor = lexicalCursor.resolve(segment)

            // Use lstat to detect symlinks without following them. The exact lookup always comes first.
            var lstat = readLinkAttributes(lexicalCursor)

            // Not found byte-for-byte: look for a Unicode-equivalent entry among its siblings.
            if (lstat == null) {
                val realName = findEquivalentEntry(lexicalCursor.parent, segment, relativePath)
                if (realName != null) {
                    segment = realName
                    lexicalCursor = lexicalCursor.parent.resolve(realName)
                    lstat = readLinkAttributes(lexicalCursor)
                }
            }

            if (lstat == null) {
                // File doesn't exist
                if (createIntent) {
                    // For create intent, append remaining segments to canonical cursor
                    val missingSuffix = segments.drop(idx)
                    canonicalCursor = missingSuffix.fold(canonicalCursor) { acc, s -> acc.resolve(s) }
                    break
                } else {
                    throw IllegalArgumentException("Path does not exist: $relativePath")
                }
            }

            // Handle symlinks: resolve and validate target
            if (lstat.isSymbolicLink) {
                val linkTarget = Files.readSymbolicLink(lexicalCursor)
                val linkAbsolute = lexicalCursor.parent.resolve(linkTarget).normalize()

                // Resolve symlink chain completely
                val linkCanonical =
                    try {
                        linkAbsolute.toRealPath()
                    } catch (e: NoSuchFileException) {
                        throw IllegalArgumentException("Symlink target does not exist: $lexicalCursor -> $linkTarget")
                    }

                // Validate that symlink target stays within root
                if (!linkCanonical.startsWith(rootCanonical)) {
                    throw IllegalArgumentException(
                        "Symlink escapes boundary: $lexicalCursor -> $linkCanonical (root: $rootCanonical)",
                    )
                }

                // Update both cursors with resolved symlink target
                canonicalCursor = linkCanonical
                lexicalCursor = linkCanonical
            } else {
                // Regular file/directory: advance canonical cursor
                canonicalCursor = canonicalCursor.resolve(segment)
            }
        }

        // 6. Final boundary check
        if (!canonicalCursor.startsWith(rootCanonical)) {
            throw IllegalArgumentException("Invalid path: path escapes root boundary ($relativePath)")
        }

        // 7. Deny-list validation, on every segment below the root rather than the leaf alone.
        //
        // A directory name has to count as much as a file name: matching only the leaf lets
        // `.git/config` through, because the tested name is `config`. That matters here because an
        // exchange scope can be a Git worktree, where `.git` is a file whose rewrite repoints the
        // worktree at another checkout, and no deny pattern could ever have covered it.
        // Same hole for a directory named `.env` or `secrets.key`: only its children were reachable.
        rootCanonical.relativize(canonicalCursor).forEach { validateSegment(it.pathString) }

        return canonicalCursor
    }

    private fun readLinkAttributes(path: Path): BasicFileAttributes? =
        try {
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (e: NoSuchFileException) {
            null
        }

    /**
     * Find the entry of [parent] whose name is Unicode-equivalent to [segment] (see [UnicodeNames]).
     *
     * @return the real on-disk name of the unique equivalent entry, or null when there is none
     * @throws IllegalArgumentException when several entries are equivalent to [segment]
     */
    private fun findEquivalentEntry(
        parent: Path,
        segment: String,
        relativePath: String,
    ): String? {
        val key = UnicodeNames.comparisonKey(segment)
        val matches =
            try {
                when {
                    !Files.isDirectory(parent) -> emptyList()
                    else ->
                        Files.newDirectoryStream(parent).use { entries ->
                            entries
                                .map { it.fileName.toString() }
                                .filter { UnicodeNames.comparisonKey(it) == key }
                        }
                }
            } catch (e: IOException) {
                emptyList()
            }

        return when {
            matches.size > 1 ->
                throw IllegalArgumentException(
                    "Ambiguous path: several entries match '$segment' once Unicode-normalized ($relativePath)",
                )
            else -> matches.singleOrNull()
        }
    }

    private fun validateSegment(name: String) {
        if (name.isEmpty()) return
        for (pattern in denyPatterns) {
            if (matchesPattern(name, pattern, ignoreCase = true)) {
                throw IllegalArgumentException("Access denied: file matches sensitive pattern ($pattern)")
            }
        }
    }
}
