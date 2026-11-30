package io.whozoss.factory.workflow

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import io.whozoss.factory.capability.CapabilityExecutionService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.ControllerExecutionInput
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowException
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowStartCommand
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.ProjectionPublishResult
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.CreateWorkflowRunService
import io.whozoss.factory.workflow.service.SessionRunService
import io.whozoss.factory.workflow.service.SessionRunSubmissionService
import io.whozoss.factory.workflow.service.WorkflowHttpResult
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import io.whozoss.factory.workspace.WorkspacePrecheckCodes
import io.whozoss.factory.workspace.WorkspacePrecheckException
import io.whozoss.factory.workspace.WorkspacePrecheckService
import java.nio.file.Path
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

/**
 * The run owner: the authenticated identity recorded once at creation, the only identity Factory acts with on
 * AgentOS afterwards (pre-check, case creation, repo root), whoever triggers a continuation.
 */
class WorkflowRunOwnerTest {

    private val scope = TenantScope("org", "ws")
    private val namespace = "ns-1"
    private val workflowId = "wf-1"

    private val repository = mockk<WorkflowRepository>()
    private val submissions = mockk<SessionRunSubmissionService>()
    private val workflowService = WorkflowService(
        repository = repository,
        evidenceRepository = mockk<WorkflowEvidenceRepository>(),
        interactionRepository = mockk<HumanInteractionRepository>(),
        sseHub = mockk<WorkflowSseHub>(relaxed = true),
        sessionRunSubmissionService = submissions,
    )

    private fun step(id: String, kind: String, vararg deps: String) = mapOf(
        "id" to id,
        "name" to "Step $id",
        "responsibility" to mapOf("kind" to kind, "name" to "Name$id"),
        "dependsOn" to deps.toList(),
    )

    private val definition = WorkflowDefinitionRecord(
        workflowType = "wf-type",
        version = "1",
        definitionHash = "hash-1",
        definition = mapOf("steps" to listOf(step("A", "agent"))),
    )

    private val command = WorkflowStartCommand(workflowId, "wf-type", "Title")

    /** A legacy `/start` caller supplies this `actorId` in the request body: it must never become the owner. */
    private val bodyControlled = ControllerExecutionInput(
        runtimeId = "rt", kind = "agentos", agentId = "agent", actorId = "forged-body-actor", namespaceId = namespace,
    )

    private fun stubStart(stored: MutableList<WorkflowInstanceRecord>) {
        every { repository.listDefinitions(scope) } returns listOf(definition)
        every { repository.findDefinition(scope, any(), any()) } returns definition
        every { repository.findInstance(scope, namespace, workflowId) } answers { stored.lastOrNull() }
        every { repository.insertInstance(scope, any()) } answers { secondArg<WorkflowInstanceRecord>().also { stored += it } }
        every { repository.publishProjection(scope, any(), any()) } returns ProjectionPublishResult.Conflict("unused")
        every { submissions.submit(any(), any(), any(), any(), any(), any()) } returns
            SessionRunSubmissionService.SubmissionResult("sub-1", queued = true, idempotent = false, status = "pending")
    }

    // ------------------------------------------------------------------
    // Creation: who becomes the owner
    // ------------------------------------------------------------------

    @Test
    fun `the authenticated creator is recorded as the owner, not the actorId of the request body`() {
        val stored = mutableListOf<WorkflowInstanceRecord>()
        stubStart(stored)

        workflowService.start(scope, namespace, command, bodyControlled, "/repo", ownerExternalUserId = "alice")

        assertThat(stored.single().ownerExternalUserId).isEqualTo("alice")
        // The legacy semantics of controllerExecution.actorId are untouched.
        @Suppress("UNCHECKED_CAST")
        val controller = stored.single().instance["controllerExecution"] as Map<String, Any?>
        assertThat(controller).containsEntry("actorId", "forged-body-actor")
    }

    @Test
    fun `without an authenticated identity no owner is recorded and the body actorId is never adopted`() {
        val stored = mutableListOf<WorkflowInstanceRecord>()
        stubStart(stored)

        workflowService.start(scope, namespace, command, bodyControlled, "/repo")

        assertThat(stored.single().ownerExternalUserId).isNull()
    }

    @Test
    fun `a blank identity is not an owner`() {
        val stored = mutableListOf<WorkflowInstanceRecord>()
        stubStart(stored)

        workflowService.start(scope, namespace, command, bodyControlled, "/repo", ownerExternalUserId = "  ")

        assertThat(stored.single().ownerExternalUserId).isNull()
    }

    @Test
    fun `a replay never changes the owner of an existing run`() {
        val stored = mutableListOf<WorkflowInstanceRecord>()
        stubStart(stored)
        workflowService.start(scope, namespace, command, bodyControlled, "/repo", ownerExternalUserId = "alice")

        val replay = workflowService.start(scope, namespace, command, bodyControlled, "/repo", ownerExternalUserId = "mallory")

        assertThat(replay.status).isEqualTo(200)
        verify(exactly = 1) { repository.insertInstance(scope, any()) }
        assertThat(stored.single().ownerExternalUserId).isEqualTo("alice")
    }

    @Test
    fun `the create-run use case passes the authenticated actor as the owner`() {
        val inner = mockk<WorkflowService>()
        val owners = mutableListOf<String?>()
        val executions = mutableListOf<ControllerExecutionInput>()
        every { inner.start(any(), any(), any(), any(), any(), any()) } answers {
            executions += arg<ControllerExecutionInput>(3)
            owners += arg<String?>(5)
            WorkflowHttpResult(201, mapOf("created" to true, "queued" to true))
        }

        CreateWorkflowRunService(inner).create(
            scope, namespace, "alice", caseId = null,
            command = CreateWorkflowRunService.Command("wf-type", "T", null, emptyMap(), "key-1"),
            repoRoot = "/repo",
        )

        assertThat(owners).containsExactly("alice")
        assertThat(executions.single().actorId).isEqualTo("alice")
    }

    // ------------------------------------------------------------------
    // Continuation: which identity the run acts with
    // ------------------------------------------------------------------

    private val evidence = mockk<WorkflowEvidenceRepository>()
    private val interactions = mockk<HumanInteractionRepository>()
    private val precheck = mockk<WorkspacePrecheckService>()

    private fun runner(withPrecheck: Boolean = true) = SessionRunService(
        repository,
        evidence,
        interactions,
        mockk<CapabilityExecutionService>(),
        mockk<WorkflowSseHub>(relaxed = true),
        workspacePrecheckService = if (withPrecheck) precheck else null,
    )

    private fun stubRunnable(owner: String?, kind: String = "agent") {
        val steps = listOf(mapOf("id" to "A", "status" to "ready"))
        val record = WorkflowInstanceRecord(
            namespaceId = namespace, workflowId = workflowId, revision = 3, status = "active", creationCommandHash = "h",
            instance = mapOf("workflowType" to "wf-type", "definitionVersion" to "1", "definitionHash" to "hash-1", "steps" to steps),
            projection = mapOf("steps" to steps),
            ownerExternalUserId = owner,
        )
        every { repository.findInstance(scope, namespace, workflowId) } returns record
        every { repository.findDefinition(scope, "wf-type", "1") } returns definition.copy(
            definition = mapOf("steps" to listOf(step("A", kind))),
        )
        every { precheck.isEnabled } returns true
        every { repository.findStepStates(scope, namespace, workflowId) } returns emptyList()
        every { repository.upsertStepState(scope, any()) } answers { secondArg() }
        every { repository.updateInstance(scope, namespace, workflowId, any(), any()) } returns true
        every { repository.findProjection(scope, namespace, workflowId) } returns null
        every { repository.publishProjection(scope, any(), any()) } returns ProjectionPublishResult.Conflict("unused")
    }

    @Test
    fun `the pre-check acts as the run owner on every continuation, whoever triggers it`() {
        stubRunnable(owner = "owner-1")
        val acting = mutableListOf<String?>()
        // A non-refusal failure propagates unchanged (a refusal is now recorded as a durable step failure),
        // which stops the run right after the pre-check.
        every { precheck.precheck(any(), any(), any(), any(), any()) } answers {
            acting += thirdArg<String?>()
            throw IllegalStateException("stop here")
        }
        val runner = runner()

        // An outbox drain, a human reply and a manual re-run all call the same entry point: none of them can
        // supply an identity, the instance's recorded owner is the only one.
        repeat(3) { assertThatThrownBy { runner.runSession(scope, namespace, workflowId, Path.of("/repo")) }.isInstanceOf(IllegalStateException::class.java) }

        assertThat(acting).containsExactly("owner-1", "owner-1", "owner-1")
    }

    @Test
    fun `the required agents of the definition are handed to the pre-check with the owner`() {
        stubRunnable(owner = "owner-1")
        val agents = slot<List<String>>()
        every { precheck.precheck(any(), any(), "owner-1", capture(agents), any()) } throws
            IllegalStateException("stop here")

        assertThatThrownBy { runner().runSession(scope, namespace, workflowId, Path.of("/repo")) }
            .isInstanceOf(IllegalStateException::class.java)

        assertThat(agents.captured).containsExactly("NameA")
    }

    @Test
    fun `a legacy run without an owner is refused with an actionable error, nothing is guessed`() {
        stubRunnable(owner = null)

        assertThatThrownBy { runner().runSession(scope, namespace, workflowId, Path.of("/repo")) }
            .isInstanceOf(WorkflowException::class.java)
            .hasFieldOrPropertyWithValue("errorCode", WorkflowErrorCodes.RUN_OWNER_UNKNOWN)
            .hasMessageContaining("Create the run again")
        verify(exactly = 0) { precheck.precheck(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an owner is also required by an agent step when the pre-check is not wired`() {
        stubRunnable(owner = null)

        assertThatThrownBy { runner(withPrecheck = false).runSession(scope, namespace, workflowId, Path.of("/repo")) }
            .isInstanceOf(WorkflowException::class.java)
            .hasFieldOrPropertyWithValue("errorCode", WorkflowErrorCodes.RUN_OWNER_UNKNOWN)
    }

    @Test
    fun `a blank recorded owner counts as absent`() {
        stubRunnable(owner = "   ")

        assertThatThrownBy { runner().runSession(scope, namespace, workflowId, Path.of("/repo")) }
            .hasFieldOrPropertyWithValue("errorCode", WorkflowErrorCodes.RUN_OWNER_UNKNOWN)
    }

    @Test
    fun `the factory acting-user is never a fallback owner`() {
        // The run owner has no default: with a pre-check wired and no recorded owner nothing reaches AgentOS.
        stubRunnable(owner = null)

        assertThatThrownBy { runner().runSession(scope, namespace, workflowId, Path.of("/repo")) }
            .isInstanceOf(WorkflowException::class.java)
        verify(exactly = 0) { precheck.precheck(any(), any(), any(), any(), any()) }
    }
}
