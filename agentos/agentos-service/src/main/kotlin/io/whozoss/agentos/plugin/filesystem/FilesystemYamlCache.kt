package io.whozoss.agentos.plugin.filesystem

import mu.KLogging
import tools.jackson.core.JacksonException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap

/**
 * Generic TTL cache for entities loaded from files in a directory.
 *
 * Each cache instance is bound to a single [directory]. Entries are (re)loaded
 * when the cache is empty or when [ttl] has elapsed since the last load.
 *
 * [parser] receives each file matched by [filePredicate] and returns the parsed
 * entity, or null if the file should be skipped (parse error, invalid content).
 * Errors inside [parser] are caught and logged — a bad file never prevents the
 * rest of the directory from loading.
 *
 * [filePredicate] controls which files are passed to [parser]. Defaults to
 * matching `.yaml` / `.yml` extensions, preserving backward compatibility for
 * all existing repositories. Pass a custom predicate (e.g. matching `SKILL.md`
 * by exact filename) to handle non-YAML discovery patterns.
 *
 * [maxDepth] bounds the recursive scan, passed straight through to
 * `Files.walk(directory, maxDepth)`. The starting [directory] itself is depth 0; a file
 * directly inside it is depth 1, a file one directory level deeper is depth 2, and so on.
 * Defaults to `Int.MAX_VALUE`, i.e. unbounded — every existing caller keeps its current
 * fully-recursive behaviour unless it opts in to a bound.
 *
 * [getEntries] also returns the file each entity was parsed from, for the callers that
 * need to point at it (see [io.whozoss.agentos.plugin.filesystem.ConfigFile]).
 *
 * Thread-safe: concurrent calls to [getAll] during a reload are serialised via
 * the instance lock. The lock is only held during the filesystem scan, not during
 * the return of the cached list.
 */
class FilesystemYamlCache<T>(
    private val directory: Path,
    private val parser: (Path) -> T?,
    private val ttl: Duration = DEFAULT_TTL,
    private val filePredicate: (Path) -> Boolean = { it.toString().endsWith(".yaml") || it.toString().endsWith(".yml") },
    private val maxDepth: Int = Int.MAX_VALUE,
    private val clock: Clock = Clock.systemDefaultZone(),
) {
    private data class CacheEntry<T>(val items: List<FilesystemEntry<T>>, val loadedAt: Instant)

    @Volatile
    private var entry: CacheEntry<T>? = null

    /**
     * The files already reported as unparsable, with what was reported: the version of the file and the day. A bad
     * file is read again at every reload (each [ttl], each [invalidate]): without this it would be reported each
     * time. Reported again when the file changes, and once a day while it stays bad, so that each day's log says the
     * file is still skipped. Forgotten once the file parses or is gone. Guarded by the instance lock, like [reload].
     */
    private val reportedFailures = HashMap<Path, ReportedFailure>()

    private data class ReportedFailure(val modified: Long, val day: LocalDate)

    fun getAll(): List<T> = getEntries().map { it.value }

    /**
     * Forgets the loaded entries: the next read scans the directory again, whatever the [ttl].
     *
     * Synchronized with [reload]: a scan already running finishes first, so the entries it read before a
     * write cannot be stored after this call.
     */
    @Synchronized
    fun invalidate() {
        entry = null
    }

    fun getEntries(): List<FilesystemEntry<T>> {
        val now = Instant.now()
        val current = entry
        if (current != null && Duration.between(current.loadedAt, now) < ttl) {
            return current.items
        }
        return reload(now)
    }

    @Synchronized
    private fun reload(now: Instant): List<FilesystemEntry<T>> {
        // double-checked: another thread may have reloaded while we waited for the lock
        val current = entry
        if (current != null && Duration.between(current.loadedAt, now) < ttl) {
            return current.items
        }

        if (!Files.exists(directory)) {
            logger.warn { "[FilesystemYamlCache] Directory does not exist: $directory" }
            entry = CacheEntry(emptyList(), now)
            return emptyList()
        }
        if (!Files.isDirectory(directory)) {
            logger.error { "[FilesystemYamlCache] Path is not a directory: $directory" }
            entry = CacheEntry(emptyList(), now)
            return emptyList()
        }

        val files =
            Files
                .walk(directory, maxDepth)
                .use { stream ->
                    stream
                        .filter { Files.isRegularFile(it) }
                        .filter { filePredicate(it) }
                        .toList()
                }
        // A file gone from the directory has nothing left to report.
        reportedFailures.keys.retainAll(files.toSet())
        val items =
            files.mapNotNull { file: Path ->
                runCatching { parser(file) }
                    .onSuccess { reportedFailures.remove(file) }
                    .onFailure { reportParseFailure(file, it) }
                    .getOrNull()
                    ?.let { FilesystemEntry<T>(it, file) }
            }

        logger.debug { "[FilesystemYamlCache] Loaded ${items.size} item(s) from $directory" }
        entry = CacheEntry(items, now)
        return items
    }

    /**
     * A file that does not parse is a configuration mistake, not a failure of the service: one WARN line, once per
     * version of the file and per day, naming the file (its name, not its path, which holds the OS user name) and the
     * class of the error. The parser message folded on one line (Jackson puts the line and column of the error on a
     * following line of it) quotes the content of the file, and the full path, so both stay at DEBUG with the stack
     * trace, about two hundred lines of Jackson and Spring frames.
     */
    private fun reportParseFailure(file: Path, error: Throwable) {
        val modified = runCatching { Files.getLastModifiedTime(file).toMillis() }.getOrDefault(-1L)
        val report = ReportedFailure(modified, LocalDate.now(clock))
        if (reportedFailures.put(file, report) == report) return
        // The line and column are numbers: they say where to look without quoting what is there.
        val location = (error as? JacksonException)?.location?.let { " at line ${it.lineNr}, column ${it.columnNr}" }.orEmpty()
        logger.warn {
            "[FilesystemYamlCache] Skipping ${file.fileName}, it does not parse (${error::class.simpleName}$location): " +
                "enable DEBUG on this class for the reason"
        }
        // Built lazily, only for DEBUG: the folded parser message is the one that quotes the file.
        logger.debug(error) {
            val message = error.message?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.joinToString(" ")
            "[FilesystemYamlCache] Skipping $file, it does not parse: $message"
        }
    }

    companion object : KLogging() {
        val DEFAULT_TTL: Duration = Duration.ofMinutes(5)
    }
}

/**
 * Manages one [FilesystemYamlCache] per namespace directory, keyed by the resolved
 * directory [Path]. Caches are created lazily on first access and reused across calls.
 *
 * [parser] receives the cache's root [directory] alongside each file it contains.
 * The root directory is what lets a parser recover the owning namespace's `configPath`
 * (e.g. `directory.parent` when the cache is rooted at `<configPath>/integrations`)
 * regardless of how deep the file sits under a recursive `Files.walk` scan — deriving
 * it from `file.parent` instead would be wrong for any nested subdirectory.
 *
 * Use this when a single Spring bean needs to serve multiple namespaces, each with
 * its own configPath:
 * ```kotlin
 * private val caches = FilesystemYamlCacheRegistry(::parseAgentYaml, Duration.ofMinutes(5))
 * val agents = caches.getAll(Path.of(namespace.configPath!!, "agents"))
 * ```
 *
 * [maxDepth] is forwarded unchanged to each per-directory [FilesystemYamlCache]; see its
 * KDoc for exact semantics. Defaults to unbounded, matching the pre-existing behaviour of
 * every caller created before this parameter was added.
 *
 * Every registry registers itself at construction, so that [clearAll] can make all of them read
 * their files again at once (admin action, for a developer who just edited configuration files).
 * The registration is weak: it never keeps a registry alive.
 */
class FilesystemYamlCacheRegistry<T>(
    private val parser: (Path, Path) -> T?,
    private val ttl: Duration = FilesystemYamlCache.DEFAULT_TTL,
    private val filePredicate: (Path) -> Boolean = { it.toString().endsWith(".yaml") || it.toString().endsWith(".yml") },
    private val maxDepth: Int = Int.MAX_VALUE,
) {
    private val caches = ConcurrentHashMap<Path, FilesystemYamlCache<T>>()

    init {
        instances.add(this)
    }

    fun getAll(directory: Path): List<T> = cacheFor(directory).getAll()

    fun getEntries(directory: Path): List<FilesystemEntry<T>> = cacheFor(directory).getEntries()

    /** Makes the next read of [directory] scan it again, e.g. right after AgentOS wrote one of its files. */
    fun invalidate(directory: Path) {
        caches[directory]?.invalidate()
    }

    private fun cacheFor(directory: Path): FilesystemYamlCache<T> =
        caches.computeIfAbsent(directory) { dir ->
            FilesystemYamlCache(dir, { file -> parser(dir, file) }, ttl, filePredicate, maxDepth)
        }

    /**
     * Forgets every per-directory cache: the next [getAll] of a directory reads its files again.
     * Returns how many directories were forgotten.
     *
     * The caches are dropped from the map rather than emptied in place: a reload in progress ends on the
     * old instance, which is then simply discarded, so no extra locking is needed.
     */
    fun clear(): Int = caches.size.also { caches.clear() }

    companion object {
        /** Weak, so that a registry nobody uses anymore (a test, a discarded repository) can be collected. */
        private val instances: MutableSet<FilesystemYamlCacheRegistry<*>> =
            Collections.synchronizedSet(Collections.newSetFromMap(WeakHashMap()))

        /**
         * Clears every registry of the process. Returns the number of directories forgotten.
         *
         * Only this process is concerned: another AgentOS instance keeps its caches until their TTL expires.
         */
        fun clearAll(): Int = synchronized(instances) { instances.toList() }.sumOf { it.clear() }
    }
}

/** An entity parsed by a [FilesystemYamlCache], with the [file] it was read from. */
data class FilesystemEntry<T>(
    val value: T,
    val file: Path,
)
