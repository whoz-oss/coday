package io.whozoss.factory.workspace

import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.adapter.agentos.AgentOsAdapterProperties
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.agentattempt.persistence.AgentStepAttemptRepository
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.capability.CapabilityExecutionService
import io.whozoss.factory.capability.CapabilityResolver
import io.whozoss.factory.casegit.CaseWorkspaceLookup
import io.whozoss.factory.casegit.CaseWorkspaces
import io.whozoss.factory.workflow.domain.ControllerExecutionInput
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.WorkflowStartCommand
import io.whozoss.factory.workflow.domain.WorkflowStatuses
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.SessionRunService
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import io.mockk.mockk
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired

/**
 * A run started with `start_workflow` has no Factory `WorkEnvironment`: its code steps (`build`, `tests`)
 * must still run in the worktree the agent steps changed — the AgentOS workspace of the run's root case —
 * and never in Factory's default repo root once AgentOS says such a worktree exists.
 */
class RootCaseWorktreeCodeStepIntegrationTest : Neo4jDomainIntegrationTest() {

    @Autowired private lateinit var workflowService: WorkflowService
    @Autowired private lateinit var workflowRepository: WorkflowRepository
    @Autowired private lateinit var evidenceRepository: WorkflowEvidenceRepository
    @Autowired private lateinit var interactionRepository: HumanInteractionRepository
    @Autowired private lateinit var attemptRepository: AgentStepAttemptRepository
    @Autowired private lateinit var sseHub: WorkflowSseHub
    @Autowired private lateinit var environments: WorkEnvironmentWorkspaceStateAdapter

    @TempDir lateinit var defaultRoot: Path
    @TempDir lateinit var worktree: Path

    private val namespace = "9c3e1a52-77d4-4b1e-8a0f-root-case-worktree"

    /** Each repository declares `check`, which leaves a marker where it ran. */
    private fun declareCheck(root: Path) {
        val dir = root.resolve("factory")
        Files.createDirectories(dir)
        Files.writeString(
            dir.resolve("verification.json"),
            """{ "schemaVersion": "1", "verifications": { "check": { "command": "touch ran-here" } } }""",
            StandardCharsets.UTF_8,
        )
    }

    private fun start(workflowId: String) {
        val raw = linkedMapOf<String, Any?>(
            "schemaVersion" to "1", "workflowType" to "root-case-worktree", "version" to "1.0.0", "title" to "Root case worktree",
            "steps" to listOf(linkedMapOf("id" to "build", "name" to "Build", "responsibility" to mapOf("kind" to "code", "name" to "check"), "dependsOn" to emptyList<String>())),
        )
        val valid = WorkflowDefinitionValidator.validate(raw) as WorkflowDefinitionValidation.Valid
        workflowService.registerDefinition(
            scope,
            WorkflowDefinitionRecord("root-case-worktree", "1.0.0", hashWorkflowDefinition(valid.definition), valid.definition),
        )
        workflowService.start(
            scope, namespace,
            WorkflowStartCommand(workflowId = workflowId, workflowType = "root-case-worktree", title = "Root case worktree", ticket = "BUG-1"),
            ControllerExecutionInput(runtimeId = "test-runtime", kind = "agentos", agentId = "runner", namespaceId = namespace),
        )
    }

    private fun service(lookups: CaseWorkspaces): SessionRunService = SessionRunService(
        workflowRepository,
        evidenceRepository,
        interactionRepository,
        CapabilityExecutionService(
            CapabilityResolver(),
            workflowRepository,
            evidenceRepository,
            interactionRepository,
            attemptRepository,
            durableAgentAttemptService = mockk<DurableAgentAttemptService>(relaxed = true),
            agentOsExecutionAdapter = mockk<AgentOsExecutionAdapter>(relaxed = true),
            agentOsAdapterProperties = AgentOsAdapterProperties(enabled = false),
        ),
        sseHub,
        runWorktreeResolver = RunWorktreeResolver(
            WorkspaceStateWaiter(
                RunWorkspaceStateAdapter(environments, workflowRepository, lookups),
                WorkspaceProperties(enabled = true, readyTimeoutMs = 2_000, readyPollIntervalMs = 1),
            ),
        ),
    )

    private fun ready(rootCaseId: String) = CaseWorkspaceLookup.Found(
        equipped = true, status = "READY", repositoryPath = worktree.toString(), rootCaseId = rootCaseId,
    )

    @Test
    fun `with a root case, the build step runs in the root case's worktree, after waiting for it`() {
        declareCheck(defaultRoot)
        declareCheck(worktree)
        val workflowId = "wf-rcw-${UUID.randomUUID()}"
        start(workflowId)
        workflowRepository.reserveRootCase(scope, namespace, workflowId, "root-case-7")
        val asked = mutableListOf<String>()
        var calls = 0
        val lookups = CaseWorkspaces { caseId ->
            asked += caseId
            if (calls++ == 0) CaseWorkspaceLookup.Found(equipped = true, status = "PREPARING", rootCaseId = caseId) else ready(caseId)
        }

        val result = service(lookups).runSession(scope, namespace, workflowId, defaultRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(asked.toSet()).containsExactly("root-case-7")
        assertThat(worktree.resolve("ran-here")).exists()
        assertThat(defaultRoot.resolve("ran-here")).doesNotExist()
        val verification = evidenceRepository.list(scope, namespace, workflowId, "build").first { it.facts.containsKey("cwd") }
        assertThat(verification.facts["cwd"]).isEqualTo(worktree.toRealPath().toString())
    }

    @Test
    fun `AgentOS unable to say where the worktree is fails the step without running anything`() {
        declareCheck(defaultRoot)
        val workflowId = "wf-rcw-${UUID.randomUUID()}"
        start(workflowId)
        workflowRepository.reserveRootCase(scope, namespace, workflowId, "root-case-8")

        val result = service { CaseWorkspaceLookup.Unavailable("AgentOS 403: may not read case workspaces") }
            .runSession(scope, namespace, workflowId, defaultRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.FAILED)
        assertThat(defaultRoot.resolve("ran-here")).doesNotExist()
        val failure = evidenceRepository.list(scope, namespace, workflowId, "build").map { it.facts.toString() }
        assertThat(failure.joinToString()).contains("CODE_WORKTREE_RESOLUTION_FAILED", "executed=false", "may not read case workspaces")
    }

    @Test
    fun `a failed AgentOS workspace fails the step with its cause`() {
        declareCheck(defaultRoot)
        val workflowId = "wf-rcw-${UUID.randomUUID()}"
        start(workflowId)
        workflowRepository.reserveRootCase(scope, namespace, workflowId, "root-case-9")

        val result = service { CaseWorkspaceLookup.Found(equipped = true, status = "FAILED", failureReason = "clone failed") }
            .runSession(scope, namespace, workflowId, defaultRoot)

        assertThat(result.status).isEqualTo(WorkflowStatuses.FAILED)
        assertThat(defaultRoot.resolve("ran-here")).doesNotExist()
        assertThat(evidenceRepository.list(scope, namespace, workflowId, "build").joinToString { it.facts.toString() }).contains("clone failed")
    }

    @Test
    fun `without a root case, or a family without Git workspace, the caller's root is kept`() {
        declareCheck(defaultRoot)
        val noRoot = "wf-rcw-${UUID.randomUUID()}"
        start(noRoot)
        val asked = mutableListOf<String>()

        assertThat(service { asked += it; CaseWorkspaceLookup.NotConfigured }.runSession(scope, namespace, noRoot, defaultRoot).status)
            .isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(asked).isEmpty()
        assertThat(defaultRoot.resolve("ran-here")).exists()

        Files.delete(defaultRoot.resolve("ran-here"))
        val notEquipped = "wf-rcw-${UUID.randomUUID()}"
        start(notEquipped)
        workflowRepository.reserveRootCase(scope, namespace, notEquipped, "root-case-10")
        assertThat(service { CaseWorkspaceLookup.Found(equipped = false) }.runSession(scope, namespace, notEquipped, defaultRoot).status)
            .isEqualTo(WorkflowStatuses.COMPLETED)
        assertThat(defaultRoot.resolve("ran-here")).exists()
    }
}
