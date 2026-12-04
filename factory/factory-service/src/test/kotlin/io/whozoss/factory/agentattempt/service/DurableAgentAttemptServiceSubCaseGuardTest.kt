package io.whozoss.factory.agentattempt.service

import io.mockk.confirmVerified
import io.mockk.mockk
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.persistence.DurableAgentAttemptRepository
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.worktree.domain.WorktreeExecutionOccupancyStaleRelease
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class DurableAgentAttemptServiceSubCaseGuardTest {
    private val scope = TenantScope("org", "ws")
    private val repository = mockk<DurableAgentAttemptRepository>()
    private val service = DurableAgentAttemptService(repository)
    private val predecessor = DurableAgentAttempt(
        "old", "old-child", "ns", "wf", "A", 1, "Writer",
        rootCaseId = "root", parentCaseId = "root", environmentRef = "env", expectedEnvironmentRevision = 1,
    )
    private val successor = predecessor.copy(attemptId = "new", caseId = "new-child", attemptNumber = 2)

    @Test
    fun `invalid sub-case identity is rejected before any repository write`() {
        val invalid = listOf(
            successor.copy(caseId = predecessor.caseId), successor.copy(caseId = "root"),
            successor.copy(parentCaseId = null), successor.copy(rootCaseId = "other"),
            successor.copy(environmentRef = "other"), successor.copy(expectedEnvironmentRevision = 2),
            successor.copy(attemptId = predecessor.attemptId), successor.copy(namespaceId = "other"),
            successor.copy(workflowId = "other"), successor.copy(stepId = "other"),
        )
        for (candidate in invalid) {
            assertThrows<WorktreeExecutionOccupancyStaleRelease> {
                service.registerSubCaseRetryTransferringOccupancy(scope, predecessor, candidate)
            }
        }
        assertThrows<WorktreeExecutionOccupancyStaleRelease> {
            service.registerSubCaseRetryTransferringOccupancy(
                scope, predecessor.copy(rootCaseId = ""), successor.copy(rootCaseId = "", parentCaseId = ""),
            )
        }
        confirmVerified(repository)
    }

    @Test
    fun `classic retry still rejects a changed case id`() {
        assertThrows<WorktreeExecutionOccupancyStaleRelease> {
            service.registerRetryTransferringOccupancy(scope, predecessor, successor)
        }
        confirmVerified(repository)
    }
}
