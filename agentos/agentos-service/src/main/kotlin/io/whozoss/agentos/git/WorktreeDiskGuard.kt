package io.whozoss.agentos.git

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import mu.KLogging
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap

/** Size and free space of a file store, in bytes. */
data class DiskUsage(
    val totalBytes: Long,
    val usableBytes: Long,
) {
    /** Share of the file store that is used, 0 when its size is unknown. */
    val usedRatio: Double get() = if (totalBytes <= 0) 0.0 else 1.0 - usableBytes.toDouble() / totalBytes
}

/**
 * Watches the disk holding the worktrees: exposes its free space and used ratio, says when the family
 * releases should start (low watermark) and when preparing a worktree must be refused (high watermark).
 *
 * A measure that cannot be read never blocks anything: it answers no pressure and no refusal.
 */
@Component
@ConditionalOnProperty(prefix = "agentos.git.workspaces", name = ["enabled"], havingValue = "true")
class WorktreeDiskGuard(
    private val properties: GitWorktreeDiskProperties,
    private val meterRegistry: MeterRegistry,
    private val usageOf: (Path) -> DiskUsage,
) {
    /** What Spring uses: the usage is read from the file store. The other constructor lets a test fake it. */
    @Autowired
    constructor(properties: GitWorktreeDiskProperties, meterRegistry: MeterRegistry) :
        this(properties, meterRegistry, { path -> fileStoreUsage(path) })

    /** Roots whose gauges are registered. The map keeps the key objects the gauges read from. */
    private val registered = ConcurrentHashMap<Path, Path>()

    /**
     * The usage of the file store holding [worktreesRoot], measured on its nearest existing ancestor, or null
     * when it cannot be read. The first time a root is seen, its gauges are registered.
     */
    fun usage(worktreesRoot: Path): DiskUsage? {
        val root = worktreesRoot.toAbsolutePath().normalize()
        registered.computeIfAbsent(root) { register(it) }
        return measure(root)
    }

    /** Whether the used ratio reached the low watermark. */
    fun underPressure(worktreesRoot: Path): Boolean = usage(worktreesRoot)?.let { it.usedRatio >= properties.lowWatermark } == true

    /** Why preparing a worktree must be refused, null when it may proceed. */
    fun refusal(worktreesRoot: Path): String? {
        val used = usage(worktreesRoot)?.usedRatio ?: return null
        if (used < properties.highWatermark) return null
        logger.warn { "The disk holding the worktrees at $worktreesRoot is ${percent(used)} used, above the high watermark" }
        return DISK_FULL
    }

    private fun register(root: Path): Path {
        Gauge.builder(FREE_GAUGE, root) { measure(it)?.usableBytes?.toDouble() ?: Double.NaN }
            .tag("path", root.toString())
            .baseUnit("bytes")
            .description("Usable bytes of the disk holding the worktrees")
            .register(meterRegistry)
        Gauge.builder(USED_RATIO_GAUGE, root) { measure(it)?.usedRatio ?: Double.NaN }
            .tag("path", root.toString())
            .description("Used share (0 to 1) of the disk holding the worktrees")
            .register(meterRegistry)
        return root
    }

    private fun measure(root: Path): DiskUsage? {
        val existing = generateSequence(root) { it.parent }.firstOrNull { Files.exists(it) } ?: return null
        return try {
            usageOf(existing)
        } catch (e: Exception) {
            logger.debug(e) { "Cannot read the disk usage of $existing" }
            null
        }
    }

    private fun percent(ratio: Double) = "${(ratio * 100).toInt()}%"

    companion object : KLogging() {
        const val FREE_GAUGE = "agentos.git.workspaces.disk.free"
        const val USED_RATIO_GAUGE = "agentos.git.workspaces.disk.used.ratio"

        /** Public wording, without any path. */
        const val DISK_FULL = "The disk holding the worktrees is almost full. Free space on it, then retry the preparation."

        fun fileStoreUsage(path: Path): DiskUsage = Files.getFileStore(path).let { DiskUsage(it.totalSpace, it.usableSpace) }
    }
}
