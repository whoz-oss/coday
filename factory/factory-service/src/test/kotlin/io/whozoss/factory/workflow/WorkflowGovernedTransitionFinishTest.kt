package io.whozoss.factory.workflow

import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.workflow.domain.CanonicalHash
import io.whozoss.factory.workflow.domain.ControllerExecutionInput
import io.whozoss.factory.workflow.domain.WorkflowDefinitionInput
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.WorkflowException
import io.whozoss.factory.workflow.domain.WorkflowExecution
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowProjectionRecord
import io.whozoss.factory.workflow.domain.WorkflowStartCommand
import io.whozoss.factory.workflow.domain.createWorkflowInstance
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.service.toPolicyDefinition
import io.whozoss.factory.workflow.sse.WorkflowSseHub
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Governed `transition` and `codeTransition` can finish a run without the sequencer. They must mirror the applied
 * instance to the projection store inside their transaction, so the usage summary reads the right status and
 * exactly one `workflow-run-finished` event is sent after commit.
 */
class WorkflowGovernedTransitionFinishTest : Neo4jDomainIntegrationTest() {
    @Autowired private lateinit var service: WorkflowService
    @Autowired private lateinit var repository: WorkflowRepository
    @Autowired private lateinit var evidence: WorkflowEvidenceRepository
    @Autowired private lateinit var hub: WorkflowSseHub
    @Autowired private lateinit var tx: PlatformTransactionManager

    private val namespace = "ns-governed-finish"
    private val workflowType = "wf-governed-finish"
    private val emitter = CapturingEmitter()

    private class CapturingEmitter : SseEmitter(0L) {
        val frames = CopyOnWriteArrayList<String>()
        override fun send(builder: SseEventBuilder) {
            (builder.build().firstOrNull()?.data as? String)?.let(frames::add)
        }
    }

    private val finishFrames: List<String> get() = emitter.frames.filter { it.contains("workflow-run-finished") }

    @BeforeEach
    fun registerDefinitionAndListener() {
        val raw = linkedMapOf<String, Any?>(
            "schemaVersion" to "1",
            "workflowType" to workflowType,
            "version" to "1.0.0",
            "title" to "Governed finish",
            "steps" to listOf(
                linkedMapOf(
                    "id" to "gate",
                    "name" to "Gate",
                    "responsibility" to linkedMapOf("kind" to "code", "name" to "gate-oracle"),
                    "dependsOn" to emptyList<String>(),
                ),
            ),
        )
        val validated = WorkflowDefinitionValidator.validate(raw)
        check(validated is WorkflowDefinitionValidation.Valid) { "test definition must be valid: $validated" }
        repository.saveDefinition(
            scope,
            WorkflowDefinitionRecord(workflowType, "1.0.0", hashWorkflowDefinition(validated.definition), validated.definition),
        )
        hub.register(scope, namespace, emitter)
    }

    @Test
    fun `transition completing the last step republishes the projection and emits one finish event`() {
        seed("wf-completed")
        service.transition(scope, namespace, "wf-completed", request("wf-completed", 1, "running"), execution())
        appendOraclePass("wf-completed")
        emitter.frames.clear()

        service.transition(scope, namespace, "wf-completed", request("wf-completed", 2, "completed", listOf("oracle-wf-completed")), execution())

        val projection = repository.findProjection(scope, namespace, "wf-completed")!!
        assertThat(projection.status).isEqualTo("completed")
        assertThat(projection.instance?.get("revision")).isEqualTo(3)
        assertThat(repository.findInstance(scope, namespace, "wf-completed")?.revision).isEqualTo(3)
        assertThat(finishFrames).hasSize(1)
        assertThat(finishFrames.single()).contains("wf-completed", namespace, "\"status\":\"completed\"")
        assertThat(emitter.frames.filter { it.contains("workflow-projection-updated") }).isNotEmpty()
    }

    @Test
    fun `code transition failing the step republishes the projection and emits one finish event`() {
        seed("wf-failed")
        service.codeTransition(scope, namespace, "wf-failed", request("wf-failed", 1, "running"))
        emitter.frames.clear()

        service.codeTransition(scope, namespace, "wf-failed", request("wf-failed", 2, "failed"))

        assertThat(repository.findProjection(scope, namespace, "wf-failed")?.status).isEqualTo("failed")
        assertThat(finishFrames).hasSize(1)
        assertThat(finishFrames.single()).contains("\"status\":\"failed\"")
    }

    @Test
    fun `a later republication of the same terminal projection emits no second event`() {
        seed("wf-republished")
        service.codeTransition(scope, namespace, "wf-republished", request("wf-republished", 1, "running"))
        service.codeTransition(scope, namespace, "wf-republished", request("wf-republished", 2, "failed"))
        assertThat(finishFrames).hasSize(1)

        val previous = repository.findProjection(scope, namespace, "wf-republished")!!
        repository.publishProjection(
            scope,
            previous.copy(
                projectionHash = "sequencer-republication",
                instance = previous.instance!! + ("revision" to 4),
            ),
            null,
        )

        assertThat(finishFrames).hasSize(1)
        assertThat(repository.findProjection(scope, namespace, "wf-republished")?.status).isEqualTo("failed")
    }

    @Test
    fun `a stale expected revision changes nothing and emits nothing`() {
        seed("wf-stale")
        service.codeTransition(scope, namespace, "wf-stale", request("wf-stale", 1, "running"))
        emitter.frames.clear()

        assertThatThrownBy { service.codeTransition(scope, namespace, "wf-stale", request("wf-stale", 1, "failed")) }
            .isInstanceOf(WorkflowException::class.java)
            .extracting("errorCode")
            .isEqualTo(WorkflowErrorCodes.REVISION_CONFLICT)

        assertThat(repository.findProjection(scope, namespace, "wf-stale")?.status).isEqualTo("running")
        assertThat(repository.findInstance(scope, namespace, "wf-stale")?.revision).isEqualTo(2)
        assertThat(emitter.frames).isEmpty()
    }

    @Test
    fun `a terminal transition rolled back with its outer transaction changes nothing and emits nothing`() {
        seed("wf-rollback")
        service.codeTransition(scope, namespace, "wf-rollback", request("wf-rollback", 1, "running"))
        emitter.frames.clear()

        TransactionTemplate(tx).execute { status ->
            service.codeTransition(scope, namespace, "wf-rollback", request("wf-rollback", 2, "failed"))
            status.setRollbackOnly()
            null
        }

        assertThat(repository.findProjection(scope, namespace, "wf-rollback")?.status).isEqualTo("running")
        assertThat(repository.findInstance(scope, namespace, "wf-rollback")?.revision).isEqualTo(2)
        assertThat(emitter.frames).isEmpty()
    }

    @Test
    fun `a non terminal transition updates the projection status and sends no finish event`() {
        seed("wf-running")
        emitter.frames.clear()

        service.codeTransition(scope, namespace, "wf-running", request("wf-running", 1, "running"))

        val projection = repository.findProjection(scope, namespace, "wf-running")!!
        assertThat(projection.status).isEqualTo("running")
        assertThat(projection.instance?.get("revision")).isEqualTo(2)
        assertThat(finishFrames).isEmpty()
    }

    @Test
    fun `a workflow without a projection row transitions without a finish event`() {
        seed("wf-legacy", withProjection = false)
        service.codeTransition(scope, namespace, "wf-legacy", request("wf-legacy", 1, "running"))
        emitter.frames.clear()

        service.codeTransition(scope, namespace, "wf-legacy", request("wf-legacy", 2, "failed"))

        assertThat(repository.findInstance(scope, namespace, "wf-legacy")?.instance?.get("status")).isEqualTo("failed")
        assertThat(repository.findProjection(scope, namespace, "wf-legacy")).isNull()
        assertThat(finishFrames).isEmpty()
    }

    // ------------------------------------------------------------------
    // Fixtures
    // ------------------------------------------------------------------

    private fun seed(workflowId: String, withProjection: Boolean = true) {
        val definition = repository.findDefinition(scope, workflowType, "1.0.0")!!
        val created = createWorkflowInstance(
            WorkflowStartCommand(workflowId, workflowType, workflowId),
            WorkflowDefinitionInput(workflowType, "1.0.0", definition.definitionHash, definition.toPolicyDefinition().steps),
            ControllerExecutionInput("agentos-primary", "agentos", "runner", caseId = "case-$workflowId"),
        )
        repository.insertInstance(
            scope,
            WorkflowInstanceRecord(namespace, workflowId, 1, "active", created.creationCommandHash, created.instance, created.projection),
        )
        if (withProjection) {
            repository.publishProjection(
                scope,
                WorkflowProjectionRecord(
                    namespaceId = namespace,
                    workflowId = workflowId,
                    schemaVersion = "2",
                    revision = 0,
                    projectionHash = CanonicalHash.workflowProjectionHash(created.projection),
                    status = "ready",
                    projection = created.projection,
                    instance = created.instance,
                    governanceMode = "governed",
                    definitionVersion = "1.0.0",
                    definitionHash = definition.definitionHash,
                    relations = null,
                    controllerExecution = null,
                    lifecycleState = "active",
                ),
                0,
            )
        }
    }

    private fun appendOraclePass(workflowId: String) {
        evidence.append(
            scope,
            namespace,
            workflowId,
            WorkflowEvidenceItem(
                "oracle-$workflowId", namespace, workflowId, "gate", "oracle-result", "pass",
                mapOf("kind" to "factory-oracle"), mapOf("oracleId" to "gate-oracle"), null, null,
            ),
        )
    }

    private fun request(workflowId: String, expectedRevision: Int, status: String, evidenceIds: List<String> = emptyList()): Map<String, Any?> = mapOf(
        "workflowId" to workflowId,
        "stepId" to "gate",
        "expectedRevision" to expectedRevision,
        "requestedStatus" to status,
        "evidenceIds" to evidenceIds,
    )

    private fun execution(): WorkflowExecution = WorkflowExecution(
        kind = "factory-oracle",
        runtimeId = "factory-dashboard",
        agentId = "factory-oracle",
    )
}
