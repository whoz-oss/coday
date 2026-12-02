package io.whozoss.factory.workstreamservice

import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.WorkflowEvidenceItem
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import io.whozoss.factory.workflow.persistence.WorkflowEvidenceRepository
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workflow.service.CreateWorkflowRunService
import io.whozoss.factory.workflow.service.RelaunchWorkflowRunService
import io.whozoss.factory.workflow.service.RunIdentity
import io.whozoss.factory.workstream.domain.Workstream
import io.whozoss.factory.workstream.domain.WorkstreamStatus
import io.whozoss.factory.workstream.persistence.Neo4jWorkstreamRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * HTTP integration tests of the `FACTORY_WORKSTREAM` facade.
 *
 * The facade is an ordinary authenticated API: the shared integration profile runs with
 * `factory.security.mode=local`, so these calls carry no bearer and act as the
 * fixed local test user of the default tenant (`org-local-dev` / `ws-default`). There is no
 * authorization to test: what is covered here is the domain behaviour (namespace owned by
 * the registered workstream, tenant fencing, secret-free payloads, idempotent start and
 * retry request).
 */
class WorkstreamServiceControllerHttpTest : Neo4jDomainIntegrationTest() {

    @Autowired
    private lateinit var restTemplate: TestRestTemplate

    @Autowired
    private lateinit var workflowService: WorkflowService

    @Autowired
    private lateinit var workflowRepository: WorkflowRepository

    @Autowired
    private lateinit var createRunService: CreateWorkflowRunService

    @Autowired
    private lateinit var relaunchService: RelaunchWorkflowRunService

    @Autowired
    private lateinit var workflowEvidence: WorkflowEvidenceRepository

    @Autowired
    private lateinit var durableAttempts: DurableAgentAttemptService

    @Autowired
    private lateinit var workstreamRepository: Neo4jWorkstreamRepository

    private val namespace = "0d4bd471-df37-43d8-a8f7-c989f95e71d7"
    private val secondNamespace = "1e5ce582-ea48-49e9-b9f8-d0a0b6f82e28"
    private val base = "/api/factory/workstream-service"

    @BeforeEach
    fun registerConfiguredWorkstream() {
        workstreamRepository.create(
            scope,
            Workstream(
                organizationId = scope.organizationId,
                workstreamId = scope.workstreamId,
                namespaceId = namespace,
                name = "Configured workstream",
                status = WorkstreamStatus.ACTIVE,
            ),
        )
    }

    private fun jsonType(): ParameterizedTypeReference<Map<String, Any?>> =
        object : ParameterizedTypeReference<Map<String, Any?>>() {}

    private fun headers(key: String? = null): HttpHeaders = HttpHeaders().apply {
        contentType = MediaType.APPLICATION_JSON
        if (key != null) set("Idempotency-Key", key)
    }

    private fun scopedPath(path: String): String =
        if (path.contains("namespaceId=")) path
        else path + (if (path.contains('?')) "&" else "?") + "namespaceId=" + namespace

    private fun get(path: String): ResponseEntity<Map<String, Any?>> =
        restTemplate.exchange(scopedPath(path), HttpMethod.GET, HttpEntity<Void>(headers()), jsonType())

    private fun post(path: String, body: Any?, key: String? = null): ResponseEntity<Map<String, Any?>> =
        restTemplate.exchange(scopedPath(path), HttpMethod.POST, HttpEntity(body, headers(key)), jsonType())

    @Suppress("UNCHECKED_CAST")
    private fun data(body: Map<String, Any?>?): Map<String, Any?> = body?.get("data") as? Map<String, Any?> ?: emptyMap()

    @Suppress("UNCHECKED_CAST")
    private fun errorCode(body: Map<String, Any?>?): String? =
        (body?.get("error") as? Map<String, Any?>)?.get("code") as? String

    private fun registerDefinition(type: String = "wf-svc") {
        val raw = linkedMapOf<String, Any?>(
            "schemaVersion" to "1",
            "workflowType" to type,
            "version" to "1.0.0",
            "title" to "Service workflow",
            "steps" to listOf(
                linkedMapOf(
                    "id" to "gate",
                    "name" to "Gate",
                    "responsibility" to linkedMapOf("kind" to "human", "name" to "reviewer"),
                    "dependsOn" to emptyList<String>(),
                ),
            ),
        )
        val validated = WorkflowDefinitionValidator.validate(raw) as WorkflowDefinitionValidation.Valid
        workflowService.registerDefinition(
            scope,
            WorkflowDefinitionRecord(
                workflowType = type,
                version = "1.0.0",
                definitionHash = hashWorkflowDefinition(validated.definition),
                definition = validated.definition,
            ),
        )
    }

    private fun publish(workflowId: String, namespaceId: String, target: TenantScope = scope, stepStatus: String = "ready") {
        workflowService.publishProjection(
            target,
            namespaceId,
            workflowId,
            mapOf(
                "schemaVersion" to "2",
                "workflowId" to workflowId,
                "workflowType" to "wf-svc",
                "title" to "Listed $workflowId",
                "status" to "ready",
                "steps" to listOf(
                    mapOf(
                        "id" to "gate",
                        "name" to "Gate",
                        "status" to stepStatus,
                        "responsibility" to mapOf("kind" to "human"),
                    ),
                ),
            ),
            0,
            null,
        )
    }

    // ----- reads: tenant fencing ------------------------------------------

    @Test
    fun `list returns only workflows of the configured namespace and hides other namespaces and tenants`() {
        publish("wf-svc-a", namespace)
        publish("wf-svc-b", secondNamespace)
        publish("wf-svc-foreign", namespace, TenantScope("org-other", "ws-other"))

        val response = get("$base/workflows")

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        @Suppress("UNCHECKED_CAST")
        val ids = (data(response.body)["items"] as List<Map<String, Any?>>).map { it["workflowId"] }
        assertThat(ids).contains("wf-svc-a").doesNotContain("wf-svc-b", "wf-svc-foreign")
    }

    @Test
    fun `a foreign tenant workflow is not found even when its id and namespace are guessed`() {
        publish("wf-svc-foreign", namespace, TenantScope("org-other", "ws-other"))

        val response = get("$base/workflows/wf-svc-foreign")

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(response.body)["state"]).isEqualTo("absent")
    }

    @Test
    fun `get_workflow exposes blockers and advertises no retry for a failed non-agent step`() {
        publish("wf-svc-failed", namespace, stepStatus = "failed")

        val response = get("$base/workflows/wf-svc-failed")

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        val payload = data(response.body)
        assertThat(payload["state"]).isEqualTo("existing")
        assertThat(payload.toString()).contains("ATTEMPT_FAILED")
        // The failed `gate` step is a human step: retry is offered for failed AGENT steps only.
        assertThat(payload["allowedActions"] as List<*>).isEmpty()
    }

    @Test
    fun `get_workflow advertises no retry when no step failed`() {
        publish("wf-svc-ready", namespace, stepStatus = "ready")

        val payload = data(get("$base/workflows/wf-svc-ready").body)

        assertThat(payload["state"]).isEqualTo("existing")
        assertThat(payload["allowedActions"] as List<*>).isEmpty()
    }

    @Test
    fun `get_blockers exposes the pre-check details only for a refused run`() {
        publish("wf-svc-plain", namespace, stepStatus = "failed")
        val plain = data(get("$base/workflows/wf-svc-plain/blockers").body)["items"] as List<Map<String, Any?>>
        assertThat(plain).allSatisfy { assertThat(it).doesNotContainKey("details") }

        publish("wf-svc-refused", namespace)
        workflowEvidence.append(
            scope,
            namespace,
            "wf-svc-refused",
            WorkflowEvidenceItem(
                evidenceId = UUID.randomUUID().toString(),
                namespaceId = namespace,
                workflowId = "wf-svc-refused",
                stepId = null,
                kind = "workspace-precheck",
                outcome = "failed",
                source = mapOf("kind" to "factory-session-sequencer"),
                facts = mapOf(
                    "code" to "REQUIRED_AGENTS_MISSING",
                    "message" to "Required agent(s) reviewer are not available.",
                ),
                idempotencyKey = null,
                createdAt = null,
            ),
        )

        val refused = data(get("$base/workflows/wf-svc-refused/blockers").body)["items"] as List<Map<String, Any?>>
        val precheck = refused.single { it["code"] == "WORKSPACE_PRECHECK_FAILED" }
        assertThat(precheck["details"]).isEqualTo("REQUIRED_AGENTS_MISSING")
    }

    @Test
    fun `an unmapped requested namespace is rejected without creating a workstream`() {
        publish("wf-svc-a", namespace)
        val response = get("$base/workflows?namespaceId=$secondNamespace")
        assertThat(response.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(errorCode(response.body)).isEqualTo("WORKFLOW_NOT_FOUND")
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, secondNamespace)).isEmpty()
    }

    @Test
    fun `attempts are secret free and filtered by step`() {
        durableAttempts.register(
            scope,
            DurableAgentAttempt(
                attemptId = "svc-attempt-1", caseId = "case-1", namespaceId = namespace, workflowId = "wf-svc-att",
                stepId = "step-1", attemptNumber = 1, agentName = "builder",
                capabilityToken = "cap-secret", brief = "brief-secret",
            ),
        )
        durableAttempts.register(
            scope,
            DurableAgentAttempt(
                attemptId = "svc-attempt-2", caseId = "case-2", namespaceId = namespace, workflowId = "wf-svc-att",
                stepId = "step-2", attemptNumber = 1, agentName = "builder",
            ),
        )

        val response = get("$base/workflows/wf-svc-att/attempts?stepId=step-2")

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        @Suppress("UNCHECKED_CAST")
        val items = data(response.body)["items"] as List<Map<String, Any?>>
        assertThat(items.map { it["attemptId"] }).containsExactly("svc-attempt-2")
        val all = get("$base/workflows/wf-svc-att/attempts").body.toString()
        assertThat(all).doesNotContain("cap-secret").doesNotContain("brief-secret").doesNotContain("capabilityToken")
    }

    @Test
    fun `a workstream other than the configured one is a boundary violation`() {
        val response = get("$base/workstreams/some-other-workstream")
        assertThat(response.statusCode).isEqualTo(HttpStatus.FORBIDDEN)
        assertThat(errorCode(response.body)).isEqualTo("WORKSTREAM_BOUNDARY_VIOLATION")
    }

    @Test
    fun `human actions are information only and never answerable from this channel`() {
        publish("wf-svc-human", namespace)
        val response = get("$base/workflows/wf-svc-human/human-actions")
        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(response.body)["items"] as List<*>).isEmpty()
    }

    @Test
    fun `all reads retry and relaunch leave an unmapped namespace uninitialized`() {
        val paths = listOf(
            "$base/workflows",
            "$base/workflows/wf-missing",
            "$base/workflows/wf-missing/attempts",
            "$base/workflows/wf-missing/blockers",
            "$base/workflows/wf-missing/human-actions",
            "$base/workstreams/namespace-$secondNamespace",
        )
        paths.forEach { path ->
            val response = get("$path?namespaceId=$secondNamespace")
            assertThat(response.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
            assertThat(errorCode(response.body)).isEqualTo("WORKFLOW_NOT_FOUND")
            assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, secondNamespace)).isEmpty()
        }
        val retry = post(
            "$base/workflows/wf-missing/retries?namespaceId=$secondNamespace",
            mapOf("stepId" to "gate", "expectedRevision" to 1, "reasonCode" to "manual"),
        )
        assertThat(retry.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(errorCode(retry.body)).isEqualTo("WORKFLOW_NOT_FOUND")
        val relaunch = post(
            "$base/workflows/wf-missing/relaunch?namespaceId=$secondNamespace",
            emptyMap<String, Any?>(),
            "key",
        )
        assertThat(relaunch.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(errorCode(relaunch.body)).isEqualTo("WORKFLOW_NOT_FOUND")
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, secondNamespace)).isEmpty()
    }

    // ----- writes: scope, idempotence -------------------------------------

    @Test
    fun `first launch initializes one active mapping in caller organization and replays without divergence`() {
        registerDefinition()
        val foreignScope = TenantScope("org-other", "ws-foreign")
        val foreign = workstreamRepository.create(
            foreignScope,
            Workstream(
                organizationId = foreignScope.organizationId,
                workstreamId = foreignScope.workstreamId,
                namespaceId = secondNamespace,
                name = "Foreign mapping",
                status = WorkstreamStatus.PAUSED,
            ),
        )
        val path = "$base/workflows?namespaceId=${secondNamespace.uppercase()}"
        val definition = workflowService.getDefinition(scope, "wf-svc", "1.0.0")!!
        val body = mapOf(
            "workflowType" to "wf-svc", "title" to "First launch",
            "definitionVersion" to "1.0.0", "definitionHash" to definition["definitionHash"],
        )

        val first = post(path, body, "first-launch")
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(first.body)["namespaceId"]).isEqualTo(secondNamespace)
        assertThat(data(first.body)["created"]).isEqualTo(true)
        val mapping = workstreamRepository.findDomainsByNamespace(scope.organizationId, secondNamespace).single()
        assertThat(mapping.workstreamId).isEqualTo("namespace-$secondNamespace")
        assertThat(mapping.status).isEqualTo(WorkstreamStatus.ACTIVE)
        val workflowId = data(first.body)["workflowId"] as String
        val runScope = TenantScope(scope.organizationId, mapping.workstreamId)
        assertThat(workflowRepository.findInstance(runScope, secondNamespace, workflowId)).isNotNull()
        assertThat(workflowRepository.findInstance(foreignScope, secondNamespace, workflowId)).isNull()

        val replay = post(path, body, "first-launch")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)["idempotent"]).isEqualTo(true)
        assertThat(data(replay.body)["workflowId"]).isEqualTo(workflowId)
        val divergent = post(path, body + ("title" to "Changed"), "first-launch")
        assertThat(divergent.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(errorCode(divergent.body)).isEqualTo("WORKFLOW_IDENTITY_CONFLICT")
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, secondNamespace)).containsExactly(mapping)
        assertThat(workstreamRepository.findDomain(foreignScope, foreignScope.workstreamId)).isEqualTo(foreign)
    }

    @Test
    fun `semantic definition failures can initialize a mapping but never create a run`() {
        registerDefinition()
        val cases = listOf(
            Triple(
                mapOf("workflowType" to "wf-svc", "definitionVersion" to "1.0.0", "definitionHash" to "0".repeat(64)),
                HttpStatus.CONFLICT, "WORKFLOW_DEFINITION_MISMATCH",
            ),
            Triple(mapOf("workflowType" to "wf-unregistered"), HttpStatus.NOT_FOUND, "WORKFLOW_DEFINITION_NOT_FOUND"),
        )
        cases.forEachIndexed { index, (body, status, code) ->
            val requestedNamespace = UUID.randomUUID().toString()
            assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, requestedNamespace)).isEmpty()

            val response = post("$base/workflows?namespaceId=$requestedNamespace", body, "semantic-failure-$index")

            assertThat(response.statusCode).isEqualTo(status)
            assertThat(errorCode(response.body)).isEqualTo(code)
            val mapping = workstreamRepository.findDomainsByNamespace(scope.organizationId, requestedNamespace).single()
            assertThat(mapping.status).isEqualTo(WorkstreamStatus.ACTIVE)
            val runScope = TenantScope(scope.organizationId, mapping.workstreamId)
            assertThat(workflowRepository.listInstances(runScope, requestedNamespace)).isEmpty()
            assertThat(workflowRepository.listProjections(runScope, requestedNamespace, "active")).isEmpty()
        }
    }

    @Test
    fun `concurrent HTTP first launches with separate keys share one active mapping`() {
        registerDefinition()
        val ready = CountDownLatch(2)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val futures = (1..2).map { index ->
                executor.submit<ResponseEntity<Map<String, Any?>>> {
                    ready.countDown()
                    check(start.await(10, TimeUnit.SECONDS))
                    post(
                        "$base/workflows?namespaceId=$secondNamespace",
                        mapOf("workflowType" to "wf-svc"), "concurrent-launch-$index",
                    )
                }
            }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue()
            start.countDown()
            val responses = futures.map { it.get(60, TimeUnit.SECONDS) }
            responses.forEach { assertThat(it.statusCode).isEqualTo(HttpStatus.CREATED) }
            val workflowIds = responses.map { data(it.body)["workflowId"] as String }
            assertThat(workflowIds.toSet()).hasSize(2)
            val mapping = workstreamRepository.findDomainsByNamespace(scope.organizationId, secondNamespace).single()
            assertThat(mapping.status).isEqualTo(WorkstreamStatus.ACTIVE)
            val runScope = TenantScope(scope.organizationId, mapping.workstreamId)
            assertThat(workflowRepository.listInstances(runScope, secondNamespace).map { it.workflowId })
                .containsExactlyInAnyOrderElementsOf(workflowIds)
        } finally {
            start.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun `launch preserves existing mapping metadata and allowed workflow types`() {
        registerDefinition()
        val configured = workstreamRepository.save(
            scope,
            workstreamRepository.findDomain(scope, scope.workstreamId)!!.copy(
                name = "Governed", controllerAgentRef = "agent://controller",
                governancePolicyRef = "policy://governed", allowedWorkflowTypes = listOf("wf-svc"),
            ),
        )
        val started = post("$base/workflows", mapOf("workflowType" to "wf-svc"), "existing-mapping")
        assertThat(started.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(workflowRepository.findInstance(scope, namespace, data(started.body)["workflowId"] as String)).isNotNull()
        val denied = post("$base/workflows", mapOf("workflowType" to "wf-other"), "denied-type")
        assertThat(denied.statusCode).isEqualTo(HttpStatus.FORBIDDEN)
        assertThat(errorCode(denied.body)).isEqualTo("WORKSTREAM_BOUNDARY_VIOLATION")
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, namespace)).containsExactly(configured)
    }

    @Test
    fun `launch never reactivates paused or archived mappings`() {
        registerDefinition()
        listOf(WorkstreamStatus.PAUSED, WorkstreamStatus.ARCHIVED).forEach { status ->
            val inactive = workstreamRepository.save(
                scope, workstreamRepository.findDomain(scope, scope.workstreamId)!!.copy(status = status),
            )
            val response = post("$base/workflows", mapOf("workflowType" to "wf-svc"), "inactive-$status")
            assertThat(response.statusCode).isEqualTo(HttpStatus.FORBIDDEN)
            assertThat(errorCode(response.body)).isEqualTo("WORKSTREAM_NAMESPACE_MAPPING_INVALID")
            assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, namespace)).containsExactly(inactive)
        }
    }

    @Test
    fun `malformed launch bodies fields pins and keys never initialize a mapping`() {
        val valid = mapOf<String, Any?>("workflowType" to "wf-svc")
        val invalidBodies = listOf(
            null, emptyMap<String, Any?>(),
            valid + ("unknown" to true), valid + ("namespaceId" to secondNamespace),
            valid + ("workflowType" to 1), valid + ("workflowType" to null), valid + ("workflowType" to "bad/type"),
            valid + ("title" to 1), valid + ("title" to null), valid + ("title" to "x".repeat(201)),
            valid + ("ticket" to false), valid + ("ticket" to null), valid + ("ticket" to "invalid ticket"),
            valid + ("initialRequest" to 42), valid + ("initialRequest" to null),
            valid + ("definitionVersion" to "1.0.0"), valid + ("definitionHash" to "a".repeat(64)),
            valid + mapOf("definitionVersion" to 1, "definitionHash" to "a".repeat(64)),
            valid + mapOf("definitionVersion" to " ", "definitionHash" to "a".repeat(64)),
            valid + mapOf("definitionVersion" to "x".repeat(129), "definitionHash" to "a".repeat(64)),
            valid + mapOf("definitionVersion" to "1.0.0", "definitionHash" to "invalid"),
            valid + mapOf("definitionVersion" to "1.0.0", "definitionHash" to "A".repeat(64)),
            valid + mapOf("definitionVersion" to "1.0.0", "definitionHash" to null),
        )
        val malformedVersions = listOf(
            "1", "1.0", "1.0.0.0", "v1.0.0", "1.0.0-beta", "1.0.0+build",
            "01.0.0", "1.01.0", "1.0.01", "-1.0.0", " 1.0.0", "1.0.0 ", "a.b.c",
        ).map { version -> valid + mapOf("definitionVersion" to version, "definitionHash" to "a".repeat(64)) }
        (invalidBodies + malformedVersions).forEach { body ->
            val response = post("$base/workflows?namespaceId=$secondNamespace", body, "invalid-body")
            assertThat(response.statusCode).describedAs("body: $body").isEqualTo(HttpStatus.BAD_REQUEST)
            assertThat(errorCode(response.body)).isEqualTo("INVALID_START_REQUEST")
            assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, secondNamespace)).isEmpty()
        }
        listOf(null, "", "bad/key", ".invalid-leading-character", "x".repeat(129)).forEach { key ->
            val response = post("$base/workflows?namespaceId=$secondNamespace", valid, key)
            assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
            assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, secondNamespace)).isEmpty()
        }
        val malformedNamespace = post("$base/workflows?namespaceId=not-a-uuid", valid, "valid-key")
        assertThat(malformedNamespace.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(errorCode(malformedNamespace.body)).isEqualTo("INVALID_NAMESPACE_ID")
    }

    @Test
    fun `start creates a run without any runtime case attribution and is idempotent`() {
        registerDefinition()
        val body = mapOf("workflowType" to "wf-svc", "title" to "From service", "ticket" to "#1731")

        val first = post("$base/workflows", body, key = "start-key-1")
        val replay = post("$base/workflows", body, key = "start-key-1")

        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(first.body)["created"]).isEqualTo(true)
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)["idempotent"]).isEqualTo(true)
        assertThat(data(replay.body)["workflowId"]).isEqualTo(data(first.body)["workflowId"])
    }

    @Test
    fun `start without a title persists the initial request as the source of the case title`() {
        registerDefinition()
        val body = mapOf("workflowType" to "wf-svc", "ticket" to "#1731", "initialRequest" to "  Analyze login failures  ")

        val response = post("$base/workflows", body, key = "start-initial-request")

        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        val instance = workflowRepository.findInstance(scope, namespace, data(response.body)["workflowId"] as String)!!.instance
        assertThat((instance["controllerRequest"] as Map<*, *>)["text"]).isEqualTo("Analyze login failures")
        assertThat(instance["caseTitleExplicit"]).isEqualTo(false)
        assertThat(instance["ticket"]).isEqualTo("#1731")
    }

    @Test
    fun `start accepts an exact registered pin and refuses partial or stale pins`() {
        registerDefinition()
        val definition = workflowService.getDefinition(scope, "wf-svc", "1.0.0")!!
        val pinned = mapOf(
            "workflowType" to "wf-svc",
            "definitionVersion" to "1.0.0",
            "definitionHash" to definition["definitionHash"],
        )
        assertThat(post("$base/workflows", pinned, "pinned-start").statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(post("$base/workflows", pinned, "pinned-start").statusCode).isEqualTo(HttpStatus.OK)
        val stale = post("$base/workflows", pinned + ("definitionHash" to "0".repeat(64)), "stale-start")
        assertThat(stale.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(errorCode(stale.body)).isEqualTo("WORKFLOW_DEFINITION_MISMATCH")
        val partial = post("$base/workflows", pinned - "definitionHash", "partial-start")
        assertThat(partial.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(errorCode(partial.body)).isEqualTo("INVALID_START_REQUEST")
        val wrongType = post("$base/workflows", pinned + ("definitionVersion" to 1), "invalid-pin")
        assertThat(wrongType.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
    }

    @Test
    fun `the same start key with a different payload is refused`() {
        registerDefinition()
        post("$base/workflows", mapOf("workflowType" to "wf-svc", "title" to "One"), key = "start-key-2")

        val divergent = post(
            "$base/workflows",
            mapOf("workflowType" to "wf-svc", "title" to "Two"),
            key = "start-key-2",
        )

        assertThat(divergent.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(errorCode(divergent.body)).isEqualTo("WORKFLOW_IDENTITY_CONFLICT")
    }

    @Test
    fun `start requires an idempotency key and refuses unknown fields`() {
        registerDefinition()
        val noKey = post("$base/workflows", mapOf("workflowType" to "wf-svc"))
        assertThat(noKey.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)

        val extra = post(
            "$base/workflows",
            mapOf("workflowType" to "wf-svc", "caseId" to "forged", "actorId" to "forged"),
            key = "start-key-3",
        )
        assertThat(extra.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)

        val legacyNamespace = post(
            "$base/workflows",
            mapOf("namespaceId" to namespace, "workflowType" to "wf-svc"),
            key = "start-key-legacy",
        )
        assertThat(legacyNamespace.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
    }

    @Test
    fun `the facade rejects a malformed namespace before accessing workflows`() {
        val response = get("$base/workflows?namespaceId=not-a-uuid")
        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(errorCode(response.body)).isEqualTo("INVALID_NAMESPACE_ID")
    }

    @Test
    fun `the facade requires an explicit namespace`() {
        val response = restTemplate.exchange(
            "$base/workflows", HttpMethod.GET, HttpEntity<Void>(headers()), jsonType(),
        )
        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
    }

    @Test
    fun `the facade fails closed when the configured workstream is inactive`() {
        workstreamRepository.save(
            scope,
            workstreamRepository.findDomain(scope, scope.workstreamId)!!.copy(status = WorkstreamStatus.PAUSED),
        )

        val response = get("$base/workflows")

        assertThat(response.statusCode).isEqualTo(HttpStatus.FORBIDDEN)
        assertThat(errorCode(response.body)).isEqualTo("WORKSTREAM_NAMESPACE_MAPPING_INVALID")
    }

    private fun createRelaunchSource(key: String = "source"): String {
        registerDefinition()
        val response = post("$base/workflows", mapOf("workflowType" to "wf-svc", "title" to "Original"), key)
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        return data(response.body)["workflowId"] as String
    }

    @Test
    fun `relaunch creates an independent run`() {
        val source = createRelaunchSource()
        val response = post("$base/workflows/$source/relaunch", emptyMap<String, Any?>(), "relaunch")
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(response.body)["workflowId"]).isNotEqualTo(source)
        assertThat(data(response.body)["sourceWorkflowId"]).isEqualTo(source)
    }

    @Test
    fun `relaunch replays after the source is renamed`() {
        val source = createRelaunchSource()
        val first = post("$base/workflows/$source/relaunch", emptyMap<String, Any?>(), "relaunch")
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        val target = data(first.body)["workflowId"] as String
        workflowService.renameWorkflow(scope, namespace, source, "Renamed")
        val replay = post("$base/workflows/$source/relaunch", emptyMap<String, Any?>(), "relaunch")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)).containsEntry("workflowId", target).containsEntry("idempotent", true)
    }

    @Test
    fun `relaunch rejects a changed payload for the same key`() {
        val source = createRelaunchSource()
        val first = post("$base/workflows/$source/relaunch", emptyMap<String, Any?>(), "relaunch")
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        val changed = post("$base/workflows/$source/relaunch", mapOf("title" to "Different"), "relaunch")
        assertThat(changed.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(errorCode(changed.body)).isEqualTo("WORKFLOW_IDENTITY_CONFLICT")
    }

    @Test
    fun `relaunch enforces the workstream boundary`() {
        val source = createRelaunchSource()
        val configured = workstreamRepository.findDomain(scope, scope.workstreamId)!!
        workstreamRepository.save(scope, configured.copy(allowedWorkflowTypes = listOf("other")))
        val before = workflowRepository.listInstances(scope, namespace).size
        val denied = post("$base/workflows/$source/relaunch", emptyMap<String, Any?>(), "denied")
        assertThat(denied.statusCode).isEqualTo(HttpStatus.FORBIDDEN)
        assertThat(errorCode(denied.body)).isEqualTo("WORKSTREAM_BOUNDARY_VIOLATION")
        assertThat(workflowRepository.listInstances(scope, namespace)).hasSize(before)
    }

    @Test
    fun `relaunch namespaces the target id by authenticated user`() {
        val source = createRelaunchSource("id-source")
        val response = post("$base/workflows/$source/relaunch", emptyMap<String, Any?>(), "id-key")
        val expected = createRunService.workflowIdFor(
            scope, namespace, RunIdentity.Relaunch(source), "svc:$TEST_USER_ID:id-key",
        )
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(response.body)["workflowId"]).isEqualTo(expected)
    }

    @Test
    fun `different users can relaunch the same source with the same key`() {
        val source = createRelaunchSource("users-source")
        val overrides = RelaunchWorkflowRunService.RelaunchOverrides()
        val first = relaunchService.prepare(scope, namespace, source, overrides, "svc:user-a:k")
        val second = relaunchService.prepare(scope, namespace, source, overrides, "svc:user-b:k")
        val createdA = relaunchService.execute(scope, namespace, "user-a", first, null)
        val createdB = relaunchService.execute(scope, namespace, "user-b", second, null)
        assertThat(createdA.status).isEqualTo(201)
        assertThat(createdB.status).isEqualTo(201)
        assertThat(first.targetWorkflowId).isNotEqualTo(second.targetWorkflowId)
    }

    private fun assertInvalidRelaunch(body: Map<String, Any?>, key: String?) {
        val source = createRelaunchSource("bad-source")
        val before = workflowRepository.listInstances(scope, namespace).size
        val result = post("$base/workflows/$source/relaunch", body, key)
        assertThat(result.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(errorCode(result.body)).isEqualTo("INVALID_START_REQUEST")
        assertThat(workflowRepository.listInstances(scope, namespace)).hasSize(before)
    }

    @Test
    fun `relaunch rejects an unknown field`() = assertInvalidRelaunch(mapOf("unknown" to true), "bad-request")

    @Test
    fun `relaunch rejects namespace in the body`() = assertInvalidRelaunch(mapOf("namespaceId" to namespace), "bad")

    @Test
    fun `relaunch rejects a non-string title`() = assertInvalidRelaunch(mapOf("title" to 1), "bad-request")

    @Test
    fun `relaunch rejects an oversized title`() = assertInvalidRelaunch(mapOf("title" to "x".repeat(201)), "bad")

    @Test
    fun `relaunch rejects oversized instructions`() =
        assertInvalidRelaunch(mapOf("initialRequest" to "x".repeat(4001)), "bad")

    @Test
    fun `relaunch rejects a missing key`() = assertInvalidRelaunch(emptyMap(), null)

    @Test
    fun `relaunch rejects a malformed key`() = assertInvalidRelaunch(emptyMap(), "bad/key")

    @Test
    fun `relaunch rejects an oversized key`() = assertInvalidRelaunch(emptyMap(), "x".repeat(129))

    // ----- request_agent_retry --------------------------------------------

    @Test
    fun `request_agent_retry opens one retry request per blocked step and replays it idempotently`() {
        registerDefinition()
        val started = post("$base/workflows", mapOf("workflowType" to "wf-svc"), key = "retry-start")
        assertThat(started.statusCode).isEqualTo(HttpStatus.CREATED)
        val workflowId = data(started.body)["workflowId"] as String
        val revision = blockGate(workflowId)
        val request = mapOf("stepId" to "gate", "expectedRevision" to revision, "reasonCode" to "manual")

        val first = post("$base/workflows/$workflowId/retries", request)
        val replay = post("$base/workflows/$workflowId/retries", request)

        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(first.body)["status"]).isEqualTo("pending-human")
        assertThat(data(first.body)["idempotent"]).isEqualTo(false)
        assertThat(data(first.body)["stepId"]).isEqualTo("gate")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)["idempotent"]).isEqualTo(true)
        assertThat(data(replay.body)["interactionId"]).isEqualTo(data(first.body)["interactionId"])
    }

    @Test
    fun `request_agent_retry refuses a step that is not blocked and an invalid request`() {
        registerDefinition()
        val started = post("$base/workflows", mapOf("workflowType" to "wf-svc"), key = "retry-start-2")
        val workflowId = data(started.body)["workflowId"] as String

        // The step is `ready`, not `blocked`: the domain refuses to open a retry.
        val notBlocked = post(
            "$base/workflows/$workflowId/retries",
            mapOf("stepId" to "gate", "expectedRevision" to 1, "reasonCode" to "manual"),
        )
        assertThat(notBlocked.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(errorCode(notBlocked.body)).isEqualTo("INTERACTION_STALE")

        val invalid = post("$base/workflows/$workflowId/retries", mapOf("stepId" to "gate", "forged" to true))
        assertThat(invalid.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(errorCode(invalid.body)).isEqualTo("INVALID_RETRY_REQUEST")
    }

    /**
     * Moves the `gate` step of the started governed instance to `blocked` and returns the new
     * workflow revision (the one a retry request must be fenced on).
     */
    @Suppress("UNCHECKED_CAST")
    private fun blockGate(workflowId: String): Int {
        val current = workflowRepository.findInstance(scope, namespace, workflowId)!!
        val steps = (current.instance["steps"] as List<Map<String, Any?>>).map { step ->
            if (step["id"] == "gate") step + ("status" to "blocked") else step
        }
        val next = current.copy(revision = current.revision + 1, instance = current.instance + ("steps" to steps))
        check(workflowRepository.updateInstance(scope, namespace, workflowId, current.revision, next)) {
            "the test fixture could not block the step"
        }
        return next.revision
    }
}
