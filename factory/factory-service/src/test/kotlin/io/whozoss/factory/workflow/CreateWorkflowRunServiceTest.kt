package io.whozoss.factory.workflow

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowException
import io.whozoss.factory.workflow.service.CreateWorkflowRunService
import io.whozoss.factory.workflow.service.RunIdentity
import io.whozoss.factory.workflow.service.WorkflowDefinitionCatalog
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
    fun `run title follows the shared root title rule and is left blank for the start use case when nothing is given`() {
        val titles = mutableListOf<String>()
        every { workflowService.start(any(), any(), any(), any(), any()) } answers {
            titles.add(thirdArg<io.whozoss.factory.workflow.domain.WorkflowStartCommand>().title)
            WorkflowHttpResult(201, emptyMap<String, Any?>())
        }
        fun create(title: String?, request: String?, ticket: String?) = service.create(
            scope, "ns-a", "actor", null,
            CreateWorkflowRunService.Command(
                "delivery", title, request,
                parameters = ticket?.let { mapOf("ticket" to it) } ?: emptyMap(),
                idempotencyKey = "key-a",
            ),
            null,
        )

        create("My title", "Do it", "#12")
        create(null, "Do it", "#12")
        create(null, null, "#12")
        create(null, "Do it", null)
        // #1954: an unrecognised ticket is kept as typed.
        create(null, null, "github issue 1909")
        // Nothing at all: blank here, WorkflowService.start resolves the entry step name once the definition is pinned.
        create(null, null, null)

        assertThat(titles).containsExactly("My title", "#12 Do it", "#12", "Do it", "github issue 1909", "")
    }

    @Test
    fun `the catalog checks the launch and its pin replaces the requested one`() {
        val catalog = mockk<WorkflowDefinitionCatalog>()
        val withCatalog = CreateWorkflowRunService(workflowService, catalog)
        every { catalog.prepareLaunch(any(), any(), any(), any(), any(), any(), any()) } returns ("1.0.0" to "a".repeat(64))
        val pins = mutableListOf<Pair<String?, String?>>()
        every { workflowService.start(any(), any(), any(), any(), any()) } answers {
            val command = thirdArg<io.whozoss.factory.workflow.domain.WorkflowStartCommand>()
            pins += command.definitionVersion to command.definitionHash
            WorkflowHttpResult(201, emptyMap<String, Any?>())
        }

        withCatalog.create(
            scope, "ns-a", "actor", null,
            CreateWorkflowRunService.Command("delivery", null, null, idempotencyKey = "key-a"),
            null,
        )

        assertThat(pins).containsExactly("1.0.0" to "a".repeat(64))
        verify { catalog.prepareLaunch(scope, "ns-a", "actor", any(), "delivery", null, null) }
    }

    @Test
    fun `the response carries the effective persisted title`() {
        every { workflowService.start(any(), any(), any(), any(), any()) } returns
            WorkflowHttpResult(201, mapOf("instance" to mapOf("title" to "Technical assessment")))

        val result = service.create(
            scope, "ns-a", "actor", null,
            CreateWorkflowRunService.Command("delivery", null, null, idempotencyKey = "key-a"),
            null,
        )

        @Suppress("UNCHECKED_CAST")
        assertThat((result.data as Map<String, Any?>)["title"]).isEqualTo("Technical assessment")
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
