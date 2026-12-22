package io.whozoss.agentos.git

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.sdk.entity.EntityMetadata
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

class GitWorkspaceMonitorSpec : StringSpec({
    fun rows(environments: InMemoryWorkEnvironmentService, count: Long = 7): List<WorkEnvironment> = (1L..count).map { id ->
        environments.create(WorkEnvironment(
            metadata = EntityMetadata(id = UUID(0, id), created = Instant.parse("2026-01-01T00:00:00Z")),
            createdForCaseId = UUID.randomUUID(), namespaceId = UUID.randomUUID(),
            integrationConfigId = UUID.randomUUID(), status = CaseResourceStatus.READY,
        ))
    }

    /** Every environment's worktree is `repo/` of the exchange of its own case, as a legacy environment says. */
    fun resolver(environments: InMemoryWorkEnvironmentService) = mockk<CaseWorkspaceResolver> {
        every { of(any()) } answers {
            val environment = firstArg<WorkEnvironment>()
            CaseWorkspace(environment, Path.of(environment.worktreePath ?: "/exchange/${environment.id}/repo"))
        }
    }

    fun observer(visited: MutableList<UUID>, onVisit: (WorkEnvironment) -> Unit = {}) =
        mockk<GitWorkspaceStatusService> {
            every { refresh(any(), any()) } answers {
                firstArg<WorkEnvironment>().also {
                    visited.add(it.id)
                    onVisit(it)
                }
            }
        }

    "a full final page starts the next status sweep without losing a scheduled tick" {
        val environments = InMemoryWorkEnvironmentService()
        val rows = rows(environments, 5)
        val visited = mutableListOf<UUID>()
        val monitor = GitWorkspaceMonitor(environments, resolver(environments), observer(visited))
        repeat(2) { monitor.poll() }
        visited shouldBe rows.map { it.id } + rows.map { it.id }
    }

    "status polling advances after a failure or removal and restarts after the last page" {
        val environments = InMemoryWorkEnvironmentService()
        val rows = rows(environments)
        val visited = mutableListOf<UUID>()
        val statuses = observer(visited) {
            if (it.id == rows.first().id) error("transient observation failure")
        }
        val monitor = GitWorkspaceMonitor(environments, resolver(environments), statuses)
        monitor.poll()
        visited shouldBe rows.take(5).map { it.id }
        rows.take(5).forEach { environments.delete(it.id) }
        monitor.poll()
        visited shouldBe rows.map { it.id }
        monitor.poll()
        visited shouldBe rows.map { it.id } + rows.takeLast(2).map { it.id }
    }

    "a paused monitor polls nothing until it is resumed" {
        val environments = InMemoryWorkEnvironmentService()
        val rows = rows(environments, 2)
        val visited = mutableListOf<UUID>()
        val control = GitWorkspacesControl().also { it.pauseMonitor() }
        val monitor = GitWorkspaceMonitor(environments, resolver(environments), observer(visited), control = control)
        monitor.poll()
        visited shouldBe emptyList()
        control.resumeMonitor()
        monitor.poll()
        visited shouldBe rows.map { it.id }
    }

    "pausing mid-page skips the rest of that page until the cursor wraps around" {
        val environments = InMemoryWorkEnvironmentService()
        val rows = rows(environments)
        val visited = mutableListOf<UUID>()
        val control = GitWorkspacesControl()
        // An operator pauses while the second workspace of the first page is being observed.
        val statuses = observer(visited) { if (visited.size == 2) control.pauseMonitor() }
        val monitor = GitWorkspaceMonitor(environments, resolver(environments), statuses, control = control)

        monitor.poll()

        visited shouldBe rows.take(2).map { it.id }
        control.resumeMonitor()
        // The cursor already moved past the full first page, so rows 3 to 5 are not retried now.
        monitor.poll()
        visited shouldBe (rows.take(2) + rows.drop(5)).map { it.id }
        // That short last page reset the cursor: the skipped rows come back on the next cycle.
        monitor.poll()
        visited shouldBe (rows.take(2) + rows.drop(5) + rows.take(5)).map { it.id }
    }

    "each sweep is timed and every observation that ends without a status is counted" {
        val environments = InMemoryWorkEnvironmentService()
        val rows = rows(environments, 3)
        val statuses = mockk<GitWorkspaceStatusService> {
            every { refresh(any(), any()) } answers { firstArg() }
            every { refresh(rows[0], any()) } throws IllegalStateException("observation failure")
            every { refresh(rows[1], any()) } returns
                rows[1].copy(summary = GitWorkspaceSummary(error = GitWorkspaceStatusService.STATUS_UNAVAILABLE))
        }
        val meters = SimpleMeterRegistry()
        val monitor = GitWorkspaceMonitor(environments, resolver(environments), statuses, meterRegistry = meters)
        meters.get(GitWorkspaceMonitor.ERROR_COUNTER).counter().count() shouldBe 0.0

        monitor.poll()

        meters.get(GitWorkspaceMonitor.SWEEP_TIMER).timer().count() shouldBe 1L
        meters.get(GitWorkspaceMonitor.ERROR_COUNTER).counter().count() shouldBe 2.0
    }

    "each environment is observed in its own worktree, wherever it says it is" {
        val environments = InMemoryWorkEnvironmentService()
        val rows = rows(environments, 2)
        val relocated = environments.update(rows[1].copy(worktreePath = "/srv/clone-worktrees/${rows[1].id}"))
        val statuses = observer(mutableListOf())

        GitWorkspaceMonitor(environments, resolver(environments), statuses).poll()

        verify(exactly = 1) { statuses.refresh(rows[0], Path.of("/exchange/${rows[0].id}/repo")) }
        verify(exactly = 1) { statuses.refresh(relocated, Path.of("/srv/clone-worktrees/${rows[1].id}")) }
    }
})
