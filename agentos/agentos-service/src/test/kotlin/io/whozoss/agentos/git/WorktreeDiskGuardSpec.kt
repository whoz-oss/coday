package io.whozoss.agentos.git

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.nio.file.Files
import java.nio.file.Path

/** The disk guard decides from used ratios and never lets a failed measurement block anything. */
class WorktreeDiskGuardSpec :
    StringSpec({
        val properties = GitWorktreeDiskProperties(lowWatermark = 0.80, highWatermark = 0.90)

        fun guard(
            meters: SimpleMeterRegistry = SimpleMeterRegistry(),
            usageOf: (Path) -> DiskUsage,
        ) = WorktreeDiskGuard(properties, meters, usageOf)

        val root: Path = Files.createTempDirectory("agentos-disk-").resolve("clone-worktrees")

        "the used ratio is the share of the file store that is no longer usable" {
            DiskUsage(totalBytes = 200, usableBytes = 50).usedRatio shouldBe 0.75
            DiskUsage(totalBytes = 0, usableBytes = 0).usedRatio shouldBe 0.0
        }

        "below the low watermark nothing is under pressure and nothing is refused" {
            val disk = guard { DiskUsage(100, 30) }

            disk.underPressure(root) shouldBe false
            disk.refusal(root) shouldBe null
        }

        "at the low watermark releases start, and preparation is still allowed" {
            val disk = guard { DiskUsage(100, 20) }

            disk.underPressure(root) shouldBe true
            disk.refusal(root) shouldBe null
        }

        "at the high watermark preparation is refused with the public wording, which names no path" {
            val disk = guard { DiskUsage(100, 10) }

            disk.refusal(root) shouldBe WorktreeDiskGuard.DISK_FULL
            WorktreeDiskGuard.DISK_FULL.contains(root.toString()) shouldBe false
        }

        "a measure that cannot be read blocks nothing" {
            val disk = guard { error("no such file store") }

            disk.usage(root) shouldBe null
            disk.underPressure(root) shouldBe false
            disk.refusal(root) shouldBe null
        }

        "a worktrees root that does not exist yet is measured on its nearest existing ancestor" {
            val measured = mutableListOf<Path>()
            val disk = guard { path -> DiskUsage(100, 50).also { measured += path } }

            disk.usage(root)

            measured.first() shouldBe root.parent.toAbsolutePath().normalize()
        }

        "the free space and the used ratio are exposed once per root, tagged with the path" {
            val meters = SimpleMeterRegistry()
            val disk = guard(meters) { DiskUsage(100, 25) }
            val tag = root.toAbsolutePath().normalize().toString()

            disk.usage(root)
            disk.usage(root)

            meters.get(WorktreeDiskGuard.FREE_GAUGE).tag("path", tag).gauge().value() shouldBe 25.0
            meters.get(WorktreeDiskGuard.USED_RATIO_GAUGE).tag("path", tag).gauge().value() shouldBe 0.75
            meters.find(WorktreeDiskGuard.FREE_GAUGE).gauges().size shouldBe 1
        }

        "inconsistent watermarks are refused at startup" {
            shouldThrow<IllegalArgumentException> { GitWorktreeDiskProperties(lowWatermark = 0.9, highWatermark = 0.8) }
            shouldThrow<IllegalArgumentException> { GitWorktreeDiskProperties(lowWatermark = -0.1, highWatermark = 0.8) }
            shouldThrow<IllegalArgumentException> { GitWorkspaceReleaseProperties(inactiveAfter = java.time.Duration.ofDays(-1)) }
        }
    })
