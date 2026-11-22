package io.whozoss.factory.capability

import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.adapter.agentos.AgentOsExecutionAdapter
import io.whozoss.factory.agentattempt.persistence.AgentStepAttemptRepository
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.casegit.AppToolResult
import io.whozoss.factory.casegit.AppTools
import io.whozoss.factory.casegit.CaseGitOperations
import io.whozoss.factory.workflow.domain.ControllerExecutionInput
import io.whozoss.factory.workflow.domain.ResponsibilityKind
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.WorkflowStartCommand
import io.whozoss.factory.workflow.domain.WorkflowStepDefinition
import io.whozoss.factory.workflow.domain.WorkflowStepResponsibility
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import io.whozoss.factory.workflow.persistence.HumanInteractionRepository
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.WorkflowService
import io.mockk.mockk
import java.nio.file.Path
import java.util.UUID
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager

/**
 * The Factory-owned Git code steps of a run (`create-case-branch`, `open-pull-request`) with the real
 * repositories: they act in the run's root case through AgentOS app tool calls, record their log as
 * code-verification evidence, and the opened pull request is read back from that evidence.
 */
class CaseGitCapabilityIntegrationTest : Neo4jDomainIntegrationTest() {

    @Autowired private lateinit var workflowService: WorkflowService
    @Autowired private lateinit var workflowRepository: WorkflowRepository
    @Autowired private lateinit var evidenceRepository: WorkflowEvidenceRepository
    @Autowired private lateinit var interactionRepository: HumanInteractionRepository
    @Autowired private lateinit var attemptRepository: AgentStepAttemptRepository
    @Autowired private lateinit var durableAgentAttemptService: DurableAgentAttemptService
    @Autowired private lateinit var transactionManager: PlatformTransactionManager

    @TempDir
    lateinit var repoRoot: Path

    private val namespace = "6f1f6c1e-2b1a-4c51-9e4e-case-git-steps"

    /** Plays AgentOS' GIT tools of one worktree, recording every call. */
    private class FakeCaseGit : AppTools {
        val calls = mutableListOf<Triple<String?, String, Map<String, Any?>>>()
        var branch: String? = null

        /** What AgentOS answers for CODAY_DURABLE__record_pull_request (a namespace integration of the app, not a tool of the case). */
        var durable: AppToolResult = AppToolResult(true, "recorded")

        override fun call(namespaceId: String, caseId: String?, toolName: String, payload: Map<String, Any?>): AppToolResult {
            calls += Triple(caseId, toolName, payload)
            return when (toolName) {
                "GIT__git_status" -> AppToolResult(
                    true,
                    branch?.let { "On branch $it at abc123\nThe branch has not been pushed\nChanges (1):\n M Order.kt" }
                        ?: "HEAD is detached at abc123\nNo local changes",
                )
                "GIT__git_create_branch" -> { branch = payload["name"] as String; AppToolResult(true, "Switched to new branch $branch at abc123") }
                "GIT__git_commit" -> AppToolResult(true, "Committed def456 on $branch")
                "GIT__git_push" -> AppToolResult(true, "Pushed $branch at def456")
                "GIT__git_create_pull_request" -> AppToolResult(true, "Opened pull request #42: https://github.com/acme/api/pull/42")
                "CODAY_DURABLE__record_pull_request" -> durable
                else -> AppToolResult(false, "", "TOOL_NOT_AVAILABLE", toolName)
            }
        }
    }

    private fun start(workflowId: String) {
        val steps = listOf(
            step("analyse", "agent", "BugAnalyst", emptyList()),
            step("prepare-branch", "code", "create-case-branch", listOf("analyse")),
            step("open-pr", "code", "open-pull-request", listOf("prepare-branch")),
        )
        val valid = WorkflowDefinitionValidator.validate(
            linkedMapOf("schemaVersion" to "1", "workflowType" to "case-git", "version" to "1.0.0", "title" to "Case git", "steps" to steps),
        ) as WorkflowDefinitionValidation.Valid
        workflowService.registerDefinition(
            scope,
            WorkflowDefinitionRecord("case-git", "1.0.0", hashWorkflowDefinition(valid.definition), valid.definition),
        )
        workflowService.start(
            scope,
            namespace,
            WorkflowStartCommand(workflowId = workflowId, workflowType = "case-git", title = "NPE in OrderService", ticket = "BUG-7"),
            ControllerExecutionInput(runtimeId = "test-runtime", kind = "agentos", agentId = "runner", namespaceId = namespace),
        )
    }

    private fun step(id: String, kind: String, name: String, dependsOn: List<String>) =
        linkedMapOf("id" to id, "name" to "Step $id", "responsibility" to mapOf("kind" to kind, "name" to name), "dependsOn" to dependsOn)

    private fun codeStep(id: String, name: String, dependsOn: String) =
        WorkflowStepDefinition(id, "Step $id", WorkflowStepResponsibility(ResponsibilityKind.CODE, name), listOf(dependsOn))

    private fun service(tools: AppTools) = CapabilityExecutionService(
        CapabilityResolver(),
        workflowRepository,
        evidenceRepository,
        interactionRepository,
        attemptRepository,
        durableAgentAttemptService = durableAgentAttemptService,
        agentOsExecutionAdapter = mockk<AgentOsExecutionAdapter>(relaxed = true),
        transactionManager = transactionManager,
        caseGit = CaseGitOperations(tools),
    )

    @Test
    fun `before the entry agent step created the root case, a case-git step is refused`() {
        val workflowId = "wf-case-git-${UUID.randomUUID()}"
        start(workflowId)
        val tools = FakeCaseGit()

        val execution = service(tools).resolveAndRecord(scope, namespace, workflowId, codeStep("prepare-branch", "create-case-branch", "analyse"), repoRoot)

        val refused = execution.outcome as CapabilityOutcome.CodeRefused
        assertThat(refused.code).isEqualTo(CapabilityExecutionService.CASE_GIT_UNAVAILABLE)
        assertThat(tools.calls).isEmpty()
    }

    @Test
    fun `branch then draft pull request in the root case, the PR is read back from the evidence`() {
        val workflowId = "wf-case-git-${UUID.randomUUID()}"
        start(workflowId)
        workflowRepository.reserveRootCase(scope, namespace, workflowId, "root-case-1")
        evidenceRepository.append(
            scope, namespace, workflowId,
            WorkflowEvidenceItem(
                evidenceId = UUID.randomUUID().toString(), namespaceId = namespace, workflowId = workflowId, stepId = "analyse",
                kind = CapabilityExecutionService.AGENT_RESULT_EVIDENCE_KIND, outcome = "pass", source = mapOf("kind" to "agent"),
                facts = mapOf("outputs" to mapOf("summary" to "Null order id on retry: guard in OrderService.retry.")),
                idempotencyKey = null, createdAt = null,
            ),
        )
        val tools = FakeCaseGit()
        val service = service(tools)

        val branch = service.resolveAndRecord(scope, namespace, workflowId, codeStep("prepare-branch", "create-case-branch", "analyse"), repoRoot)
        assertThat((branch.outcome as CapabilityOutcome.CodeExecuted).verdict).isTrue()
        assertThat(tools.branch).isEqualTo("work/forge/BUG-7")

        val pr = service.resolveAndRecord(scope, namespace, workflowId, codeStep("open-pr", "open-pull-request", "prepare-branch"), repoRoot)

        val executed = pr.outcome as CapabilityOutcome.CodeExecuted
        assertThat(executed.verdict).isTrue()
        // The GIT tools ran in the root case; coday-durable was told in the namespace (no case).
        assertThat(tools.calls.filter { it.second.startsWith("GIT__") }.map { it.first }.toSet()).containsExactly("root-case-1")
        val (durableCase, _, durableRequest) = tools.calls.single { it.second == "CODAY_DURABLE__record_pull_request" }
        assertThat(durableCase).isNull()
        @Suppress("UNCHECKED_CAST")
        val reported = durableRequest["body"] as Map<String, Any?>
        assertThat(reported["ticket"]).isEqualTo("BUG-7")
        assertThat(reported["url"]).isEqualTo("https://github.com/acme/api/pull/42")
        assertThat(reported["number"]).isEqualTo(42)
        assertThat(reported["summary"] as String).contains("Null order id on retry")
        val (_, _, commit) = tools.calls.first { it.second == "GIT__git_commit" }
        assertThat(commit["message"]).isEqualTo("BUG-7: NPE in OrderService")
        val (_, _, request) = tools.calls.first { it.second == "GIT__git_create_pull_request" }
        assertThat(request["title"]).isEqualTo("[BUG-7] NPE in OrderService")
        assertThat(request["draft"]).isEqualTo(true)
        assertThat(request["body"] as String).contains("Ticket: BUG-7", "Null order id on retry", "A human reviews and merges it.")

        assertThat(CaseGitOperations.pullRequestOf(evidenceRepository.list(scope, namespace, workflowId)))
            .isEqualTo(mapOf("url" to "https://github.com/acme/api/pull/42", "number" to 42, "stepId" to "open-pr"))
    }

    @Test
    fun `coday-durable refusing the pull request does not fail the open-pull-request step`() {
        val workflowId = "wf-case-git-${UUID.randomUUID()}"
        start(workflowId)
        workflowRepository.reserveRootCase(scope, namespace, workflowId, "root-case-1")
        val tools = FakeCaseGit().apply {
            branch = "work/forge/BUG-7"
            durable = AppToolResult(false, "", "TOOL_NOT_AVAILABLE", "integration CODAY_DURABLE is not configured")
        }

        val pr = service(tools).resolveAndRecord(scope, namespace, workflowId, codeStep("open-pr", "open-pull-request", "prepare-branch"), repoRoot)

        assertThat((pr.outcome as CapabilityOutcome.CodeExecuted).verdict).isTrue()
        assertThat(tools.calls.count { it.second == "CODAY_DURABLE__record_pull_request" }).isEqualTo(1)
        // Durable's reconcile phase still reads the PR back from the evidence.
        assertThat(CaseGitOperations.pullRequestOf(evidenceRepository.list(scope, namespace, workflowId)))
            .isEqualTo(mapOf("url" to "https://github.com/acme/api/pull/42", "number" to 42, "stepId" to "open-pr"))
    }
}
