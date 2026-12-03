package io.whozoss.factory.workflow

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowException
import io.whozoss.factory.workflow.service.CreateWorkflowRunService
import io.whozoss.factory.workflow.service.RunIdentity
import io.whozoss.factory.workflow.service.WorkflowHttpResult
import io.whozoss.factory.workflow.service.WorkflowService
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.UUID

class CreateWorkflowRunServiceTest {
    private val workflowService = mockk<WorkflowService>()
    private val service = CreateWorkflowRunService(workflowService)
    private val scope = TenantScope("org-a", "ws-a")

    @Test
    fun `create identity preserves the historical literal seed`() {
        val expected = UUID.nameUUIDFromBytes("create-workflow-run|org-a|ws-a|ns-a|key-a".toByteArray()).toString()
        assertThat(service.workflowIdFor(scope, "ns-a", RunIdentity.Create, "key-a")).isEqualTo(expected)
        every { workflowService.start(any(), any(), any(), any(), any(), any()) } returns
            WorkflowHttpResult(201, emptyMap<String, Any?>())
        service.create(
            scope,
            "ns-a",
            "actor",
            null,
            CreateWorkflowRunService.Command("delivery", null, null, idempotencyKey = "key-a"),
            null,
        )
        verify { workflowService.start(scope, "ns-a", match { it.workflowId == expected }, any(), any(), "actor") }
    }

    @Test
    fun `create and relaunch identity domains are independent`() {
        for (key in listOf("k", "relaunch:source:k")) {
            val create = service.workflowIdFor(scope, "ns-a", RunIdentity.Create, key)
            val relaunch = service.workflowIdFor(scope, "ns-a", RunIdentity.Relaunch("source"), key)
            assertThat(create).isNotEqualTo(relaunch)
        }
    }

    @Test
    fun `relaunch refuses a source id containing a seed delimiter`() {
        assertThatThrownBy { service.workflowIdFor(scope, "ns-a", RunIdentity.Relaunch("source|bad"), "k") }
            .isInstanceOfSatisfying(WorkflowException::class.java) {
                assertThat(it.errorCode).isEqualTo(WorkflowErrorCodes.INVALID_START_REQUEST)
            }
    }
}
