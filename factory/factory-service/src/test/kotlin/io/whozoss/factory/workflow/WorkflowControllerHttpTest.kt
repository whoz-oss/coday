package io.whozoss.factory.workflow

import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.agentattempt.domain.AgentAttemptStatus
import io.whozoss.factory.agentattempt.domain.DurableAgentAttempt
import io.whozoss.factory.agentattempt.service.DurableAgentAttemptService
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import io.whozoss.factory.workflow.service.WorkflowService
import io.whozoss.factory.workstream.domain.Workstream
import io.whozoss.factory.workstream.domain.WorkstreamStatus
import io.whozoss.factory.workstream.persistence.Neo4jWorkstreamRepository
import org.assertj.core.api.Assertions.assertThat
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

/**
 * HTTP integration tests of the workflow REST surface against the embedded Neo4j
 * engine and a real servlet container.
 *
 * The shared integration profile runs in `factory.security.mode=local` with a fixed test
 * user, so every call acts as [Neo4jIntegrationTest.TEST_USER_ID] in the default tenant. Exercises the
 * canonical `{ "data": ... }` success envelope, the `{ "error": { code, message } }`
 * failure envelope and the governed `start` / detail routes. The authentication
 * itself is covered by `AuthenticationFilterTest`.
 */
class WorkflowControllerHttpTest : Neo4jDomainIntegrationTest() {

    @Autowired
    private lateinit var restTemplate: TestRestTemplate

    @Autowired
    private lateinit var service: WorkflowService

    @Autowired
    private lateinit var durableAgentAttemptService: DurableAgentAttemptService

    @Autowired
    private lateinit var workstreamRepository: Neo4jWorkstreamRepository

    @Autowired
    private lateinit var workflowRepository: io.whozoss.factory.workflow.persistence.WorkflowRepository

    private val namespace = "0d4bd471-df37-43d8-a8f7-c989f95e71d7"
    private val secondNamespace = "1e5ce582-ea48-49e9-b9f8-d0a0b6f82e28"

    private fun jsonType(): ParameterizedTypeReference<Map<String, Any?>> =
        object : ParameterizedTypeReference<Map<String, Any?>>() {}

    private fun headers(): HttpHeaders = HttpHeaders().apply {
        contentType = MediaType.APPLICATION_JSON
    }

    private fun registerWorkstream(
        workstreamId: String = scope.workstreamId,
        namespaceId: String? = namespace,
        status: WorkstreamStatus = WorkstreamStatus.ACTIVE,
        organizationId: String = scope.organizationId,
    ) {
        workstreamRepository.create(
            TenantScope(organizationId, workstreamId),
            Workstream(organizationId, workstreamId, namespaceId, "Launch workstream", status),
        )
    }

    private fun registerDefinition(
        version: String = "1.0.0",
        inputs: List<Map<String, Any?>>? = null,
        type: String = "wf-http",
        /** When set, the entry step is an agent step of that name (else a human gate), optionally followed by a code step. */
        agentEntryName: String? = null,
        codeStep: Boolean = false,
    ) {
        val steps = if (agentEntryName == null) {
            listOf(
                linkedMapOf(
                    "id" to "gate",
                    "name" to "Gate",
                    "responsibility" to linkedMapOf("kind" to "human", "name" to "reviewer"),
                    "dependsOn" to emptyList<String>(),
                ),
            )
        } else {
            listOfNotNull(
                linkedMapOf(
                    "id" to "design",
                    "name" to agentEntryName,
                    "responsibility" to linkedMapOf("kind" to "agent", "name" to "architect"),
                    "dependsOn" to emptyList<String>(),
                ),
                if (codeStep) {
                    linkedMapOf(
                        "id" to "build",
                        "name" to "Build",
                        "responsibility" to linkedMapOf("kind" to "code", "name" to "smoke"),
                        "dependsOn" to listOf("design"),
                    )
                } else {
                    null
                },
            )
        }
        val raw = linkedMapOf<String, Any?>(
            "schemaVersion" to "1",
            "workflowType" to type,
            "version" to version,
            "title" to "HTTP workflow",
            "steps" to steps,
        )
        if (inputs != null) raw["inputs"] = inputs
        val validated = WorkflowDefinitionValidator.validate(raw) as WorkflowDefinitionValidation.Valid
        service.registerDefinition(
            scope,
            WorkflowDefinitionRecord(
                workflowType = type,
                version = version,
                definitionHash = hashWorkflowDefinition(validated.definition),
                definition = validated.definition,
            ),
        )
    }

    @Suppress("UNCHECKED_CAST")
    private fun data(body: Map<String, Any?>?): Map<String, Any?> = body?.get("data") as? Map<String, Any?> ?: emptyMap()

    @Test
    fun `generic evidence route cannot forge internal branch preparation authority`() {
        registerWorkstream()
        registerDefinition()
        val created = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "reserved-evidence")
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        val workflowId = data(created.body)["workflowId"] as String
        for (kind in listOf("branch-preparation", "oracle-result", "human-decision", "sub-case-retry", "worktree-occupancy", "failed-step-retry")) {
            val response = restTemplate.exchange(
                "/api/factory/workflows/$workflowId/evidence",
                HttpMethod.POST,
                HttpEntity(mapOf(
                    "execution" to mapOf("namespaceId" to namespace, "runtimeId" to "factory-dashboard",
                        "kind" to "agentos", "agentId" to "factory-agent"),
                    "evidence" to mapOf("workflowId" to workflowId, "kind" to kind, "outcome" to "pass",
                        "facts" to mapOf("environmentId" to "env", "branch" to "forged")),
                ), headers()),
                jsonType(),
            )
            assertThat(response.statusCode.is4xxClientError).isTrue()
            assertThat((response.body?.get("error") as? Map<*, *>)?.get("code")).isEqualTo("FACTORY_ONLY_EVIDENCE")
        }
        val evidence = service.listEvidence(scope, namespace, workflowId, null).data as Map<*, *>
        assertThat(evidence["items"] as List<*>).isEmpty()
    }

    @Test
    fun `public evidence keys do not collide with internal keys but repeated public keys still do`() {
        registerWorkstream()
        registerDefinition()
        val created = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "public-evidence-key")
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        val workflowId = data(created.body)["workflowId"] as String
        val key = "poll-timeout:$workflowId:ci:legacy"
        val request = HttpEntity(mapOf(
            "execution" to mapOf("namespaceId" to namespace, "runtimeId" to "factory-dashboard", "kind" to "agentos", "agentId" to "factory-agent"),
            "evidence" to mapOf("workflowId" to workflowId, "kind" to "session-step", "outcome" to "failed", "idempotencyKey" to key),
        ), headers())
        val path = "/api/factory/workflows/$workflowId/evidence"
        val first = restTemplate.exchange(path, HttpMethod.POST, request, jsonType())
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        val recorded = data(first.body)["evidence"] as Map<*, *>
        assertThat(recorded["idempotencyKey"]).isEqualTo("public:$key")
        val internal = io.whozoss.factory.workflow.domain.WorkflowEvidenceItem(
            "trusted-timeout", namespace, workflowId, "ci", "session-step", "failed",
            mapOf("kind" to "factory-session-sequencer"), mapOf("code" to "POLL_TIMEOUT_EXCEEDED"), key, null,
        )
        assertThat(service.appendEvidence(scope, namespace, workflowId, internal).status).isEqualTo(201)
        val second = restTemplate.exchange(path, HttpMethod.POST, request, jsonType())
        assertThat(second.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((second.body?.get("error") as? Map<*, *>)?.get("code")).isEqualTo("IDEMPOTENCY_KEY_COLLISION")
    }

    @Test
    fun `attempts lists bounded attempts of a workflow and never exposes sensitive fields`() {
        registerWorkstream()
        val workflowId = "wf-attempts-http"
        val secretOwner = "owner-token-secret"
        // attempt-1 goes through claim + transition so ownerToken, leaseExpiresAt
        // and lastObservedEventId are actually persisted and could leak if the DTO
        // were too wide.
        durableAgentAttemptService.register(scope, attempt("attempt-1", workflowId, "step-1"))
        durableAgentAttemptService.claim(
            scope,
            namespaceId = namespace,
            workflowId = workflowId,
            stepId = "step-1",
            attemptId = "attempt-1",
            ownerToken = secretOwner,
            leaseTtlMs = 60_000,
        )
        durableAgentAttemptService.transition(
            scope,
            namespaceId = namespace,
            workflowId = workflowId,
            stepId = "step-1",
            attemptId = "attempt-1",
            ownerToken = secretOwner,
            target = AgentAttemptStatus.STARTING,
        )
        durableAgentAttemptService.transition(
            scope,
            namespaceId = namespace,
            workflowId = workflowId,
            stepId = "step-1",
            attemptId = "attempt-1",
            ownerToken = secretOwner,
            target = AgentAttemptStatus.RUNNING,
            lastObservedEventId = "evt-secret",
        )
        durableAgentAttemptService.register(scope, attempt("attempt-2", workflowId, "step-2"))

        val response = restTemplate.exchange(
            "/api/factory/workflows/$workflowId/attempts?namespaceId=$namespace",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        val data = response.body?.get("data") as? List<*>
        assertThat(data).isNotNull
        val attempts = data!!.filterIsInstance<Map<String, Any?>>()
        assertThat(attempts).hasSize(2)
        val byId = attempts.associateBy { it["attemptId"] }
        val first = byId.getValue("attempt-1")
        // Exactly the bounded public fields are exposed (the environment link,
        // the Phase 4 resumption context, the Lot D amendment pin and the
        // Phase 10 sealing observability fields and the resolved model are safe
        // operator metadata, never secrets).
        assertThat(first.keys).containsExactlyInAnyOrderElementsOf(
            setOf(
                "attemptId", "stepId", "attemptNumber", "agentName", "status", "caseId",
                "failureCode", "resultEvidenceId", "environmentRef", "expectedEnvironmentRevision",
                "resumptionContext", "expectedAmendmentSeq", "revision", "createdAt", "startedAt",
                "activeDurationMs", "activeSince", "waitingDurationMs", "waitingSince", "completedAt",
                "terminal", "sealingClass", "effectiveMandate", "resolvedModel",
            ),
        )
        assertThat(first["status"]).isEqualTo("running")
        assertThat(first["stepId"]).isEqualTo("step-1")
        assertThat(first["agentName"]).isEqualTo("builder")
        assertThat(first["attemptNumber"]).isEqualTo(1)
        assertThat(byId.getValue("attempt-2")["status"]).isEqualTo("pending")
        assertThat(first["effectiveMandate"]).isEqualTo("Human-readable step mandate")
        assertThat(byId.getValue("attempt-2")["effectiveMandate"]).isNull()

        // No secret or internal execution field ever crosses the boundary.
        val serialized = response.body.toString()
        assertThat(serialized).doesNotContain(secretOwner)
        assertThat(serialized).doesNotContain("ownerToken")
        assertThat(serialized).doesNotContain("capabilityToken")
        assertThat(first).doesNotContainKey("brief")
        assertThat(first).doesNotContainKey("contextEnvelope")
        assertThat(serialized).doesNotContain("cap-secret", "cmd-secret", "turn-secret")
        assertThat(serialized).doesNotContain("leaseExpiresAt")
        assertThat(serialized).doesNotContain("commandId")
        assertThat(serialized).doesNotContain("lastObservedEventId")
        assertThat(serialized).doesNotContain("turnCorrelation")
    }

    @Test
    fun `attempts filters by stepId and keeps the bounded secret-free shape`() {
        registerWorkstream()
        val workflowId = "wf-attempts-step-filter"
        durableAgentAttemptService.register(scope, attempt("attempt-s1", workflowId, "step-1"))
        durableAgentAttemptService.register(scope, attempt("attempt-s2", workflowId, "step-2"))

        val filtered = restTemplate.exchange(
            "/api/factory/workflows/$workflowId/attempts?namespaceId=$namespace&stepId=step-2",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(filtered.statusCode).isEqualTo(HttpStatus.OK)
        val filteredData = (filtered.body?.get("data") as? List<*>)!!.filterIsInstance<Map<String, Any?>>()
        assertThat(filteredData.map { it["attemptId"] }).containsExactly("attempt-s2")
        assertThat(filtered.body.toString()).doesNotContain("capabilityToken")

        // An unknown step degrades to an empty `{ "data": [] }` with HTTP 200.
        val unknown = restTemplate.exchange(
            "/api/factory/workflows/$workflowId/attempts?namespaceId=$namespace&stepId=step-unknown",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(unknown.statusCode).isEqualTo(HttpStatus.OK)
        assertThat((unknown.body?.get("data") as? List<*>)).isEmpty()

        // No stepId: regression — every attempt of the workflow is returned.
        val all = restTemplate.exchange(
            "/api/factory/workflows/$workflowId/attempts?namespaceId=$namespace",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(all.statusCode).isEqualTo(HttpStatus.OK)
        assertThat((all.body?.get("data") as? List<*>)).hasSize(2)
    }

    @Test
    fun `attempts degrades to an empty data array when the workflow has no attempt`() {
        registerWorkstream()
        val response = restTemplate.exchange(
            "/api/factory/workflows/wf-without-attempts/attempts?namespaceId=$namespace",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        val data = response.body?.get("data") as? List<*>
        assertThat(data).isNotNull
        assertThat(data).isEmpty()
    }

    private fun attempt(attemptId: String, workflowId: String, stepId: String): DurableAgentAttempt =
        DurableAgentAttempt(
            attemptId = attemptId,
            caseId = "case-$attemptId",
            namespaceId = namespace,
            workflowId = workflowId,
            stepId = stepId,
            attemptNumber = 1,
            agentName = "builder",
            capabilityToken = "cap-secret",
            turnCorrelation = "turn-secret",
            commandId = "cmd-secret",
            brief = "Human-readable step mandate",
        )

    @Test
    fun `definition list uses the data envelope`() {
        registerDefinition()
        val response = restTemplate.exchange(
            "/api/factory/workflow-definitions",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        val items = data(response.body)["items"] as? List<*>
        assertThat(items).isNotNull
        assertThat(items!!).hasSizeGreaterThanOrEqualTo(1)
    }

    @Test
    fun `create run accepts an optional initial request and persists it as controller request text`() {
        registerDefinition()
        registerWorkstream()
        val request = mapOf(
            "namespaceId" to namespace,
            "workflowType" to "wf-http",
            "initialRequest" to "Analyse the incident and identify the unresolved questions.",
        )
        val requestHeaders = headers().apply {
            set("Idempotency-Key", "create-run-initial-request")
        }

        val created = restTemplate.exchange(
            "/api/factory/workflows",
            HttpMethod.POST,
            HttpEntity(request, requestHeaders),
            jsonType(),
        )

        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        val controllerRequest = data(created.body)["controllerRequest"] as Map<*, *>
        assertThat(controllerRequest["text"]).isEqualTo("Analyse the incident and identify the unresolved questions.")
        assertThat(controllerRequest["source"]).isEqualTo("factory-create-run")
        // No explicit title: the generated title is the instruction excerpt.
        assertThat(data(created.body)["title"]).isEqualTo("Analyse the incident and identify the unresolved questions.")
    }

    @Test
    fun `create run keeps title ticket and initial request optional`() {
        registerDefinition()
        registerWorkstream()
        val requestHeaders = headers().apply {
            set("Idempotency-Key", "create-run-minimal")
        }

        val created = restTemplate.exchange(
            "/api/factory/workflows",
            HttpMethod.POST,
            HttpEntity(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), requestHeaders),
            jsonType(),
        )

        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        val attribution = data(created.body)["controllerRequest"] as Map<*, *>
        assertThat(attribution["actorId"]).isEqualTo(TEST_USER_ID)
        assertThat(attribution["text"]).isEqualTo("")
        assertThat(data(created.body)["title"]).isEqualTo("Wf http")
    }

    @Test
    fun `create run validates parameters against the declared inputs and generates the title from the ticket`() {
        registerDefinition(
            inputs = listOf(
                mapOf("name" to "ticket", "label" to "GitHub issue", "type" to "integer", "required" to true),
                mapOf("name" to "area", "label" to "Area", "type" to "text"),
            ),
        )
        registerWorkstream()
        val base = mapOf("namespaceId" to namespace, "workflowType" to "wf-http")

        assertInvalidStart(createRun(base, "inputs-missing"))
        assertInvalidStart(createRun(base + ("parameters" to mapOf("ticket" to "abc")), "inputs-bad-type"))
        assertInvalidStart(createRun(base + ("parameters" to mapOf("ticket" to 1912, "other" to "x")), "inputs-unknown"))

        val parameters = mapOf("ticket" to 1912, "area" to "billing")
        val created = createRun(base + ("parameters" to parameters), "inputs-ok")
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(created.body)["title"]).isEqualTo("#1912")
        val instance = data(created.body)["instance"] as Map<*, *>
        assertThat(instance["ticket"]).isEqualTo("1912")
        assertThat(instance["launchInputs"]).isEqualTo(mapOf("area" to "billing"))

        val replay = createRun(base + ("parameters" to parameters), "inputs-ok")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)["idempotent"]).isEqualTo(true)
        val changed = createRun(base + ("parameters" to mapOf("ticket" to 1912, "area" to "sales")), "inputs-ok")
        assertThat(changed.statusCode).isEqualTo(HttpStatus.CONFLICT)
    }

    @Test
    fun `create run on an agent entry definition names a blank launch after its short entry step and replays idempotently`() {
        registerDefinition(type = "wf-http-agent", agentEntryName = "Design the change for the ticket carefully")
        registerWorkstream()
        val request = mapOf("namespaceId" to namespace, "workflowType" to "wf-http-agent")

        val created = createRun(request, "blank-agent-entry")
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        // 30 characters then an ellipsis (R2 + R4).
        assertThat(data(created.body)["title"]).isEqualTo("Design the change for the tick…")
        assertThat((data(created.body)["instance"] as Map<*, *>)["title"]).isEqualTo("Design the change for the tick…")
        assertThat((data(created.body)["instance"] as Map<*, *>)["caseTitleExplicit"]).isEqualTo(false)

        val replay = createRun(request, "blank-agent-entry")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)).containsEntry("idempotent", true)
            .containsEntry("workflowId", data(created.body)["workflowId"])
            .containsEntry("title", "Design the change for the tick…")
    }

    @Test
    fun `create run keeps an unrecognized ticket in the title and conflicts when it changes on replay`() {
        registerDefinition(type = "wf-http-agent", agentEntryName = "Design the change for the ticket carefully")
        registerWorkstream()
        val base = mapOf("namespaceId" to namespace, "workflowType" to "wf-http-agent")
        val request = base + ("parameters" to mapOf("ticket" to "github issue 1909"))

        val created = createRun(request, "unrecognized-ticket")
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(created.body)["title"]).isEqualTo("github issue 1909")

        val replay = createRun(request, "unrecognized-ticket")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)).containsEntry("idempotent", true).containsEntry("title", "github issue 1909")

        val changed = createRun(base + ("parameters" to mapOf("ticket" to "github issue 1910")), "unrecognized-ticket")
        assertError(changed, HttpStatus.CONFLICT, "WORKFLOW_IDENTITY_CONFLICT")
    }

    @Test
    fun `create run title is the ticket then the instruction excerpt`() {
        registerDefinition()
        registerWorkstream()
        val base = mapOf("namespaceId" to namespace, "workflowType" to "wf-http")
        val both = createRun(base + mapOf("parameters" to mapOf("ticket" to "WZ-9"), "initialRequest" to "Fix the login redirect"), "title-both")
        assertThat(data(both.body)["title"]).isEqualTo("WZ-9 Fix the login redirect")
        val explicit = createRun(base + mapOf("parameters" to mapOf("ticket" to "WZ-9"), "title" to "My title"), "title-explicit")
        assertThat(data(explicit.body)["title"]).isEqualTo("My title")
    }

    @Test
    fun `a definition declaring no input refuses any parameter`() {
        registerDefinition(inputs = emptyList())
        registerWorkstream()
        val base = mapOf("namespaceId" to namespace, "workflowType" to "wf-http")
        assertInvalidStart(createRun(base + ("parameters" to mapOf("ticket" to "WZ-1")), "no-input-param"))
        assertThat(createRun(base, "no-input").statusCode).isEqualTo(HttpStatus.CREATED)
    }

    private fun rename(workflowId: String, body: Map<String, Any?>): ResponseEntity<Map<String, Any?>> =
        restTemplate.exchange(
            "/api/factory/workflows/$workflowId/title",
            HttpMethod.PUT,
            HttpEntity(body, headers()),
            jsonType(),
        )

    @Suppress("UNCHECKED_CAST")
    private fun projectionTitle(workflowId: String): Any? {
        val detail = restTemplate.exchange(
            "/api/factory/workflows/$workflowId?namespaceId=$namespace",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        return ((data(detail.body)["projection"] as Map<String, Any?>)["title"])
    }

    @Test
    fun `rename sets the projection title without touching the instance revision and survives a re-publication`() {
        registerDefinition()
        registerWorkstream()
        val created = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "rename-run")
        val workflowId = data(created.body)["workflowId"] as String
        val revisionBefore = workflowRepository.findInstance(scope, namespace, workflowId)!!.revision

        val renamed = rename(workflowId, mapOf("namespaceId" to namespace, "title" to "  Fix the login redirect  "))
        assertThat(renamed.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(renamed.body)).containsEntry("title", "Fix the login redirect").containsEntry("workflowId", workflowId)
        assertThat(projectionTitle(workflowId)).isEqualTo("Fix the login redirect")
        assertThat(workflowRepository.findInstance(scope, namespace, workflowId)!!.revision).isEqualTo(revisionBefore)

        // A later projection publication (what the sequencer does at every step) never wipes the rename.
        val current = workflowRepository.findProjection(scope, namespace, workflowId)!!
        val republished = current.projection + ("status" to "running")
        workflowRepository.publishProjection(
            scope,
            current.copy(
                revision = 0,
                status = "running",
                projection = republished,
                projectionHash = io.whozoss.factory.workflow.domain.CanonicalHash.workflowProjectionHash(republished),
                displayTitle = null,
            ),
            null,
        )
        assertThat(workflowRepository.findProjection(scope, namespace, workflowId)!!.revision).isGreaterThan(current.revision)
        assertThat(projectionTitle(workflowId)).isEqualTo("Fix the login redirect")
    }

    @Test
    fun `rename rejects an invalid request an unknown run and a removed run`() {
        registerDefinition()
        registerWorkstream()
        val created = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "rename-errors")
        val workflowId = data(created.body)["workflowId"] as String

        listOf(
            mapOf("namespaceId" to namespace, "title" to "   "),
            mapOf("namespaceId" to namespace, "title" to "t".repeat(201)),
            mapOf("namespaceId" to namespace),
            mapOf("namespaceId" to namespace, "title" to 12),
            mapOf("namespaceId" to namespace, "title" to "ok", "extra" to true),
        ).forEach { body ->
            val response = rename(workflowId, body)
            assertThat(response.statusCode).describedAs(body.toString()).isEqualTo(HttpStatus.BAD_REQUEST)
            assertThat((response.body?.get("error") as? Map<*, *>)?.get("code")).isEqualTo("INVALID_REQUEST")
        }
        val unknown = rename("unknown-run", mapOf("namespaceId" to namespace, "title" to "Name"))
        assertThat(unknown.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat((unknown.body?.get("error") as? Map<*, *>)?.get("code")).isEqualTo("WORKFLOW_NOT_FOUND")

        service.remove(scope, namespace, workflowId)
        val removed = rename(workflowId, mapOf("namespaceId" to namespace, "title" to "Name"))
        // INVALID_LIFECYCLE_TRANSITION is mapped to 400 by workflowStatusCode, like remove/restore/purge.
        assertThat(removed.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat((removed.body?.get("error") as? Map<*, *>)?.get("code")).isEqualTo("INVALID_LIFECYCLE_TRANSITION")
    }

    @Test
    fun `canonical workflow creation retains explicit title intent across idempotent retries`() {
        registerDefinition()
        registerWorkstream()
        val base = mapOf("namespaceId" to namespace, "workflowType" to "wf-http")

        val created = createRun(base, "title-intent")
        val replay = createRun(base, "title-intent")
        val differentIntent = createRun(base + ("title" to "Wf http"), "title-intent")

        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat((data(created.body)["instance"] as Map<*, *>)["caseTitleExplicit"]).isEqualTo(false)
        assertThat(differentIntent.statusCode).isEqualTo(HttpStatus.CONFLICT)

        val explicit = createRun(base + ("title" to "Wf http"), "explicit-title-intent")
        assertThat((data(explicit.body)["instance"] as Map<*, *>)["caseTitleExplicit"]).isEqualTo(true)
    }

    @Test
    fun `canonical create rejects a different Jira reference on idempotent replay`() {
        registerDefinition()
        registerWorkstream()
        val base = mapOf("namespaceId" to namespace, "workflowType" to "wf-http")
        val created = createRun(base + ("parameters" to mapOf("ticket" to "WZ-1")), "ticket-identity")
        val changed = createRun(base + ("parameters" to mapOf("ticket" to "WZ-2")), "ticket-identity")
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(changed.statusCode).isEqualTo(HttpStatus.CONFLICT)
    }

    @Test
    fun `explicit versions coexist launch independently and keep active runs pinned on replay`() {
        registerDefinition()
        registerWorkstream()
        val firstHash = service.getDefinition(scope, "wf-http", "1.0.0")!!["definitionHash"] as String
        val base = mapOf("namespaceId" to namespace, "workflowType" to "wf-http")
        val firstRequest = base + mapOf("definitionVersion" to "1.0.0", "definitionHash" to firstHash)
        val first = createRun(firstRequest, "pin-first")
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        registerDefinition("2.0.0")
        val secondHash = service.getDefinition(scope, "wf-http", "2.0.0")!!["definitionHash"] as String
        val secondRequest = base + mapOf("definitionVersion" to "2.0.0", "definitionHash" to secondHash)
        val second = createRun(secondRequest, "pin-second")
        assertThat(second.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(first.body)["definitionVersion"]).isEqualTo("1.0.0")
        assertThat(data(first.body)["definitionHash"]).isEqualTo(firstHash)
        assertThat(data(second.body)["definitionVersion"]).isEqualTo("2.0.0")
        assertThat(data(second.body)["definitionHash"]).isEqualTo(secondHash)
        val replay = createRun(firstRequest, "pin-first")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)["workflowId"]).isEqualTo(data(first.body)["workflowId"])
        assertThat(data(replay.body)["definitionVersion"]).isEqualTo("1.0.0")
        val switched = createRun(secondRequest, "pin-first")
        assertThat(switched.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((switched.body?.get("error") as Map<*, *>)["code"]).isEqualTo("WORKFLOW_IDENTITY_CONFLICT")
        val implicit = createRun(base, "no-version")
        assertThat(implicit.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((implicit.body?.get("error") as Map<*, *>)["code"]).isEqualTo("WORKFLOW_DEFINITION_AMBIGUOUS")
        val pinnedReplay = createRun(base, "pin-first")
        assertThat(pinnedReplay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(pinnedReplay.body)["definitionVersion"]).isEqualTo("1.0.0")
    }

    @Test
    fun `explicit selection rejects partial malformed missing stale or foreign definitions`() {
        registerDefinition()
        registerWorkstream()
        val base = mapOf("namespaceId" to namespace, "workflowType" to "wf-http")
        val hash = service.getDefinition(scope, "wf-http", "1.0.0")!!["definitionHash"] as String
        listOf(
            mapOf("definitionVersion" to "1.0.0"),
            mapOf("definitionHash" to hash),
            mapOf("definitionVersion" to 2, "definitionHash" to hash),
            mapOf("definitionVersion" to "", "definitionHash" to hash),
            mapOf("definitionVersion" to null, "definitionHash" to hash),
            mapOf("definitionVersion" to "1.0.0", "definitionHash" to "bad"),
        ).forEachIndexed { index, selection -> assertInvalidStart(createRun(base + selection, "invalid-selection-$index")) }
        val missing = createRun(base + mapOf("definitionVersion" to "9.0.0", "definitionHash" to hash), "missing-version")
        assertThat(missing.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        val stale = createRun(base + mapOf("definitionVersion" to "1.0.0", "definitionHash" to "0".repeat(64)), "stale-hash")
        assertThat(stale.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((stale.body?.get("error") as Map<*, *>)["code"]).isEqualTo("WORKFLOW_DEFINITION_MISMATCH")
        val foreign = mapOf<String, Any?>("schemaVersion" to "1", "workflowType" to "foreign-only", "version" to "1.0.0", "steps" to listOf(mapOf("id" to "gate", "name" to "Gate", "responsibility" to mapOf("kind" to "human"))))
        service.registerDefinition(TenantScope("foreign-org", "foreign-ws"), WorkflowDefinitionRecord("foreign-only", "1.0.0", hashWorkflowDefinition(foreign), foreign))
        val foreignAttempt = createRun(base + mapOf("workflowType" to "foreign-only", "definitionVersion" to "1.0.0", "definitionHash" to hashWorkflowDefinition(foreign)), "foreign-version")
        assertThat(foreignAttempt.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat(service.listProjections(scope, namespace, "active")["items"] as List<*>).isEmpty()
    }

    @Test
    fun `first run initializes namespace mapping and next run reuses it`() {
        registerDefinition()
        val first = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "first")
        val second = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "second")
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(second.statusCode).isEqualTo(HttpStatus.CREATED)
        val mappings = workstreamRepository.findDomainsByNamespace(scope.organizationId, namespace)
        assertThat(mappings).hasSize(1)
        assertThat(mappings.single().workstreamId).isEqualTo("namespace-$namespace")
        assertThat(mappings.single().name).isEqualTo("Namespace $namespace")
    }

    @Test
    fun `create run rejects inactive mappings and the database prevents duplicate ownership`() {
        registerDefinition()
        registerWorkstream(workstreamId = "inactive", status = WorkstreamStatus.PAUSED)
        assertInvalidStart(createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "inactive"))
        org.assertj.core.api.Assertions.assertThatThrownBy {
            registerWorkstream(workstreamId = "ambiguous", namespaceId = namespace)
        }.isInstanceOf(RuntimeException::class.java)
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, namespace)
            .map { it.workstreamId }).containsExactly("inactive")
    }

    @Test
    fun `create run normalizes uppercase namespace for mapping and workflow storage`() {
        registerDefinition()
        val created = createRun(mapOf("namespaceId" to namespace.uppercase(), "workflowType" to "wf-http"), "uppercase")

        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        val workflowId = data(created.body)["workflowId"] as String
        val mapped = workstreamRepository.findDomainsByNamespace(scope.organizationId, namespace).single()
        val detail = restTemplate.exchange(
            "/api/factory/workflows/$workflowId?namespaceId=$namespace",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(mapped.namespaceId).isEqualTo(namespace)
        assertThat(detail.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(detail.body)["state"]).isEqualTo("existing")
    }

    @Test
    fun `create run validates namespace UUID`() {
        registerDefinition()
        assertThat(createRun(mapOf("namespaceId" to "not-a-uuid", "workflowType" to "wf-http"), "invalid").statusCode)
            .isEqualTo(HttpStatus.BAD_REQUEST)
    }

    @Test
    fun `namespace mapping is isolated by authenticated organization`() {
        registerDefinition()
        registerWorkstream(workstreamId = "other", namespaceId = namespace, organizationId = "org-other")
        val created = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "isolated")
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, namespace)).hasSize(1)
        assertThat(workstreamRepository.findDomainsByNamespace("org-other", namespace)).hasSize(1)
    }

    private fun createRun(body: Map<String, Any?>, key: String): ResponseEntity<Map<String, Any?>> =
        restTemplate.exchange(
            "/api/factory/workflows",
            HttpMethod.POST,
            HttpEntity(body, headers().apply { set("Idempotency-Key", key) }),
            jsonType(),
        )

    private fun relaunch(
        id: String,
        key: String,
        body: Map<String, Any?> = mapOf("namespaceId" to namespace),
    ): ResponseEntity<Map<String, Any?>> = restTemplate.exchange(
        "/api/factory/workflows/$id/relaunch",
        HttpMethod.POST,
        HttpEntity(body, headers().apply { set("Idempotency-Key", key) }),
        jsonType(),
    )

    private fun createSource(
        key: String = "source-key",
        fields: Map<String, Any?> = emptyMap(),
    ): String {
        val body = mapOf("namespaceId" to namespace, "workflowType" to "wf-http") + fields
        val response = createRun(body, key)
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        return data(response.body)["workflowId"] as String
    }

    private fun setupRelaunchSource(fields: Map<String, Any?> = emptyMap()): String {
        registerWorkstream()
        registerDefinition()
        return createSource(fields = fields)
    }

    private fun assertError(response: ResponseEntity<Map<String, Any?>>, status: HttpStatus, code: String) {
        assertThat(response.statusCode).isEqualTo(status)
        assertThat((response.body?.get("error") as? Map<*, *>)?.get("code")).isEqualTo(code)
    }

    @Test
    fun `relaunch inherits inputs without modifying the source`() {
        registerWorkstream()
        registerDefinition(
            inputs = listOf(mapOf("name" to "area", "label" to "Area", "type" to "text", "required" to true)),
        )
        val source = createSource(
            fields = mapOf("parameters" to mapOf("area" to "billing"), "initialRequest" to "Request"),
        )
        val sourceBefore = workflowRepository.findInstance(scope, namespace, source)!!
        val projectionBefore = workflowRepository.findProjection(scope, namespace, source)!!
        val first = relaunch(source, "relaunch-key")
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        val target = data(first.body)["workflowId"] as String
        assertThat(target).isNotEqualTo(source)
        assertThat(data(first.body)["sourceWorkflowId"]).isEqualTo(source)
        assertThat((data(first.body)["instance"] as Map<*, *>)["launchInputs"]).isEqualTo(mapOf("area" to "billing"))
        assertThat(workflowRepository.findInstance(scope, namespace, source)).isEqualTo(sourceBefore)
        assertThat(workflowRepository.findProjection(scope, namespace, source)).isEqualTo(projectionBefore)
        val targetInstance = data(first.body)["instance"] as Map<*, *>
        assertThat(targetInstance["workflowType"]).isEqualTo(sourceBefore.instance["workflowType"])
        assertThat(targetInstance["definitionVersion"]).isEqualTo(sourceBefore.instance["definitionVersion"])
        assertThat(targetInstance["definitionHash"]).isEqualTo(sourceBefore.instance["definitionHash"])
        assertThat((targetInstance["controllerRequest"] as Map<*, *>)["text"]).isEqualTo("Request")
    }

    @Test
    fun `relaunch replays after the source is renamed`() {
        val source = setupRelaunchSource()
        val target = data(relaunch(source, "relaunch-key").body)["workflowId"] as String
        rename(source, mapOf("namespaceId" to namespace, "title" to "Changed"))
        val replay = relaunch(source, "relaunch-key")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)).containsEntry("workflowId", target).containsEntry("idempotent", true)
    }

    @Test
    fun `relaunch replays after the source is removed`() {
        val source = setupRelaunchSource()
        val target = data(relaunch(source, "relaunch-key").body)["workflowId"] as String
        service.remove(scope, namespace, source)
        val replay = relaunch(source, "relaunch-key")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)).containsEntry("workflowId", target).containsEntry("idempotent", true)
    }

    @Test
    fun `relaunch rejects a changed request for the same key`() {
        val source = setupRelaunchSource()
        assertThat(relaunch(source, "relaunch-key").statusCode).isEqualTo(HttpStatus.CREATED)

        val response = relaunch(source, "relaunch-key", mapOf("namespaceId" to namespace, "title" to "Different"))
        assertError(response, HttpStatus.CONFLICT, "WORKFLOW_IDENTITY_CONFLICT")
    }

    @Test
    fun `relaunch applies overrides and creates independent relations`() {
        val source = setupRelaunchSource(mapOf("title" to "Source", "initialRequest" to "Before"))
        val body = mapOf("namespaceId" to namespace, "title" to "New title", "initialRequest" to "")
        val response = relaunch(source, "domain-key", body)
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        val target = data(response.body)["workflowId"] as String
        val instance = data(response.body)["instance"] as Map<*, *>
        assertThat(instance["title"]).isEqualTo("New title")
        assertThat((instance["controllerRequest"] as Map<*, *>)["text"]).isEqualTo("")
        assertThat((instance["relations"] as Map<*, *>)["rootWorkflowId"]).isEqualTo(target)
    }

    @Test
    fun `relaunch and ordinary create use independent identity domains`() {
        val source = setupRelaunchSource()
        val target = data(relaunch(source, "domain-key").body)["workflowId"] as String
        val ordinary = createSource("domain-key")
        val oldPrefix = createSource("relaunch:$source:domain-key")
        assertThat(listOf(ordinary, oldPrefix)).doesNotContain(target)
    }

    @Test
    fun `relaunch with a cleared title generates a new title`() {
        val source = setupRelaunchSource(mapOf("title" to "Source"))
        val response = relaunch(source, "clear-title", mapOf("namespaceId" to namespace, "title" to ""))
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat((data(response.body)["instance"] as Map<*, *>)["caseTitleExplicit"]).isEqualTo(false)
    }

    @Test
    fun `relaunch rejects an oversized title`() {
        val source = setupRelaunchSource()
        val response = relaunch(source, "bad-title", mapOf("namespaceId" to namespace, "title" to "x".repeat(201)))
        assertInvalidStart(response)
    }

    @Test
    fun `relaunch refuses declarative projections`() {
        registerWorkstream()
        publish("declarative-source", namespace)
        assertError(relaunch("declarative-source", "k"), HttpStatus.CONFLICT, "ACTION_NOT_ALLOWED")
    }

    @Test
    fun `relaunch refuses an unknown source`() {
        registerWorkstream()
        assertError(relaunch("missing", "k"), HttpStatus.NOT_FOUND, "WORKFLOW_NOT_FOUND")
    }

    @Test
    fun `relaunch rejects a non-string title`() {
        registerWorkstream()
        assertInvalidStart(relaunch("missing", "k", mapOf("namespaceId" to namespace, "title" to null)))
    }

    @Test
    fun `relaunch rejects an unknown field`() {
        registerWorkstream()
        assertInvalidStart(relaunch("missing", "k", mapOf("namespaceId" to namespace, "unknown" to true)))
    }

    @Test
    fun `relaunch replays its snapshot after the source instructions change`() {
        val source = setupRelaunchSource(mapOf("initialRequest" to "Original request"))
        val first = relaunch(source, "snapshot-key")
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        val target = data(first.body)["workflowId"] as String
        assertThat((data(first.body)["instance"] as Map<*, *>)["caseTitleExplicit"]).isEqualTo(false)
        mutateInstance(source) { instance ->
            val controller = (instance["controllerRequest"] as Map<*, *>).entries
                .associate { it.key.toString() to it.value } + ("text" to "Edited request")
            instance + ("controllerRequest" to controller)
        }
        val replay = relaunch(source, "snapshot-key")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)).containsEntry("workflowId", target).containsEntry("title", "Original request")
    }

    @Test
    fun `relaunch replays the original snapshot after the target is renamed`() {
        val source = setupRelaunchSource(mapOf("initialRequest" to "Original request"))
        val first = relaunch(source, "snapshot-key")
        assertThat(first.statusCode).isEqualTo(HttpStatus.CREATED)
        val target = data(first.body)["workflowId"] as String
        rename(target, mapOf("namespaceId" to namespace, "title" to "New target title"))
        val replay = relaunch(source, "snapshot-key")
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)).containsEntry("workflowId", target).containsEntry("title", "Original request")
    }

    @Test
    fun `relaunch of a renamed source keeps a single ticket reference in the case title`() {
        val source = setupRelaunchSource(mapOf("parameters" to mapOf("ticket" to "WZ-9")))
        rename(source, mapOf("namespaceId" to namespace, "title" to "WZ-9 Fix login v2"))

        val response = relaunch(source, "renamed-with-reference")

        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        val instance = data(response.body)["instance"] as Map<String, Any?>
        assertThat(instance["title"]).isEqualTo("Fix login v2")
        assertThat(io.whozoss.factory.adapter.agentos.rootCaseTitle(instance)).isEqualTo("WZ-9 Fix login v2")
        // A replay of the same key still resolves the same run.
        assertThat(relaunch(source, "renamed-with-reference").statusCode).isEqualTo(HttpStatus.OK)
    }

    @Test
    fun `relaunch of a source renamed without the reference prefixes it once`() {
        val source = setupRelaunchSource(mapOf("parameters" to mapOf("ticket" to "WZ-9")))
        rename(source, mapOf("namespaceId" to namespace, "title" to "Fix login v2"))

        val response = relaunch(source, "renamed-without-reference")

        val instance = data(response.body)["instance"] as Map<String, Any?>
        assertThat(instance["title"]).isEqualTo("Fix login v2")
        assertThat(io.whozoss.factory.adapter.agentos.rootCaseTitle(instance)).isEqualTo("WZ-9 Fix login v2")
    }

    @Test
    fun `relaunch of a source renamed to its reference alone regenerates the title`() {
        val source = setupRelaunchSource(mapOf("parameters" to mapOf("ticket" to "WZ-9")))
        rename(source, mapOf("namespaceId" to namespace, "title" to "WZ-9"))

        val response = relaunch(source, "renamed-reference-only")

        val instance = data(response.body)["instance"] as Map<String, Any?>
        assertThat(instance["caseTitleExplicit"]).isEqualTo(false)
        assertThat(io.whozoss.factory.adapter.agentos.rootCaseTitle(instance)).isEqualTo("WZ-9")
    }

    @Test
    fun `relaunch of a legacy source without explicit title marker keeps a single ticket reference`() {
        registerWorkstream()
        registerDefinition()
        listOf("WZ-7 Legacy fix" to "WZ-7 Legacy fix", "Legacy" to "WZ-7 Legacy").forEachIndexed { index, (stored, expected) ->
            val sourceId = "legacy-ref-$index"
            assertThat(startCompat(sourceId, "WZ-7", stored).statusCode).isEqualTo(HttpStatus.CREATED)
            // Only removing the key reproduces a run created before explicit-title tracking.
            mutateInstance(sourceId) { it - "caseTitleExplicit" }

            val response = relaunch(sourceId, "legacy-ref-relaunch-$index")

            assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
            val instance = data(response.body)["instance"] as Map<String, Any?>
            assertThat(io.whozoss.factory.adapter.agentos.rootCaseTitle(instance)).isEqualTo(expected)
            assertThat(expected.split(" ").count { it == "WZ-7" }).isEqualTo(1)
        }
    }

    @Test
    fun `relaunch of a generated source regenerates its title with the same rules`() {
        val source = setupRelaunchSource(
            mapOf("parameters" to mapOf("ticket" to "WZ-9"), "initialRequest" to "Fix the login redirect"),
        )

        val response = relaunch(source, "generated-source")

        val instance = data(response.body)["instance"] as Map<String, Any?>
        assertThat(instance["caseTitleExplicit"]).isEqualTo(false)
        assertThat(instance["title"]).isEqualTo("WZ-9 Fix the login redirect")
        assertThat(io.whozoss.factory.adapter.agentos.rootCaseTitle(instance)).isEqualTo("WZ-9 Fix the login redirect")
    }

    @Test
    fun `relaunch of a renamed source on a workflow with an agent entry and a code step keeps a single reference`() {
        registerWorkstream()
        registerDefinition(type = "wf-http-code", agentEntryName = "Design the change", codeStep = true)
        val created = createRun(
            mapOf("namespaceId" to namespace, "workflowType" to "wf-http-code", "parameters" to mapOf("ticket" to "WZ-9")),
            "code-step-source",
        )
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        val source = data(created.body)["workflowId"] as String
        rename(source, mapOf("namespaceId" to namespace, "title" to "WZ-9 Fix login v2"))

        val response = relaunch(source, "code-step-relaunch")

        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        val instance = data(response.body)["instance"] as Map<String, Any?>
        assertThat(instance["title"]).isEqualTo("Fix login v2")
        // The value prepareAgentWorkspace hands to ensureReady for this workflow (entry step name "Design the change").
        assertThat(io.whozoss.factory.adapter.agentos.rootCaseTitle(instance, "Design the change")).isEqualTo("WZ-9 Fix login v2")
    }

    @Test
    fun `relaunch inherits a renamed source title as explicit`() {
        val source = setupRelaunchSource()
        rename(source, mapOf("namespaceId" to namespace, "title" to "New source title"))
        val response = relaunch(source, "renamed-source")
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(response.body)["title"]).isEqualTo("New source title")
        assertThat((data(response.body)["instance"] as Map<*, *>)["caseTitleExplicit"]).isEqualTo(true)
    }

    @Test
    fun `relaunch refuses a parent run fragment`() {
        val source = setupRelaunchSource()
        mutateInstance(source) { it + ("runId" to "parent") }
        assertError(relaunch(source, "fragment-key"), HttpStatus.CONFLICT, "ACTION_NOT_ALLOWED")
    }

    private fun assertRelaunchFromStatus(status: String) {
        val source = setupRelaunchSource()
        mutateInstance(source) { it + ("status" to status) }
        assertThat(relaunch(source, "state-$status").statusCode).isEqualTo(HttpStatus.CREATED)
    }

    @Test
    fun `relaunch accepts a completed source`() = assertRelaunchFromStatus("completed")

    @Test
    fun `relaunch accepts a cancelled source`() = assertRelaunchFromStatus("cancelled")

    @Test
    fun `relaunch accepts a failed source`() = assertRelaunchFromStatus("failed")

    @Test
    fun `relaunch accepts a running source`() = assertRelaunchFromStatus("running")

    @Test
    fun `a new key creates a new relaunch after the original target is purged`() {
        val source = setupRelaunchSource()
        val target = data(relaunch(source, "purged-old").body)["workflowId"] as String
        service.remove(scope, namespace, target)
        service.purge(scope, namespace, target)
        val fresh = relaunch(source, "purged-new")
        assertThat(fresh.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(fresh.body)["workflowId"]).isNotEqualTo(target)
        assertThat(workflowRepository.findProjection(scope, namespace, target)!!.lifecycleState).isEqualTo("purged")
    }

    @Test
    fun `relaunch requires recorded required inputs for compatibility starts`() {
        registerWorkstream()
        registerDefinition(
            inputs = listOf(mapOf("name" to "area", "label" to "Area", "type" to "text", "required" to true)),
        )
        assertThat(startCompat("legacy-required").statusCode).isEqualTo(HttpStatus.CREATED)
        val response = relaunch("legacy-required", "missing-required")
        assertThat(response.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((response.body?.get("error") as Map<*, *>)["code"]).isEqualTo("RELAUNCH_INPUTS_INCOMPATIBLE")
    }

    @Test
    fun `relaunch rejects incompatible historical inputs without creating a run`() {
        registerWorkstream()
        registerDefinition(inputs = emptyList())
        val source = startCompat("legacy-input", "JIRA-7")
        assertThat(source.statusCode).isEqualTo(HttpStatus.CREATED)
        val before = workflowRepository.listInstances(scope, namespace).size
        val rejected = relaunch("legacy-input", "incompatible")
        assertThat(rejected.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((rejected.body?.get("error") as Map<*, *>)["code"]).isEqualTo("RELAUNCH_INPUTS_INCOMPATIBLE")
        assertThat(workflowRepository.listInstances(scope, namespace)).hasSize(before)
    }

    @Test
    fun `relaunch validates title before looking up a removed source`() {
        val source = setupRelaunchSource()
        service.remove(scope, namespace, source)
        val body = mapOf("namespaceId" to namespace, "title" to "x".repeat(201))
        assertInvalidStart(relaunch(source, "long-title", body))
    }

    @Test
    fun `relaunch validates instructions before looking up a removed source`() {
        val source = setupRelaunchSource()
        service.remove(scope, namespace, source)
        val body = mapOf("namespaceId" to namespace, "initialRequest" to "x".repeat(4001))
        assertInvalidStart(relaunch(source, "long-text", body))
    }

    @Test
    fun `relaunch validates title before resolving a replay`() {
        val source = setupRelaunchSource()
        assertThat(relaunch(source, "long-replay").statusCode).isEqualTo(HttpStatus.CREATED)
        val body = mapOf("namespaceId" to namespace, "title" to "x".repeat(201))
        assertInvalidStart(relaunch(source, "long-replay", body))
    }

    @Test
    fun `relaunch validates instructions before resolving a replay`() {
        val source = setupRelaunchSource()
        assertThat(relaunch(source, "long-replay").statusCode).isEqualTo(HttpStatus.CREATED)
        val body = mapOf("namespaceId" to namespace, "initialRequest" to "x".repeat(4001))
        assertInvalidStart(relaunch(source, "long-replay", body))
    }

    private fun startCompat(workflowId: String, ticket: String? = null, title: String = "Legacy"): ResponseEntity<Map<String, Any?>> {
        val workflow = mapOf("workflowId" to workflowId, "workflowType" to "wf-http", "title" to title) +
            (ticket?.let { mapOf("ticket" to it) } ?: emptyMap())
        val execution = mapOf(
            "namespaceId" to namespace,
            "runtimeId" to "agentos-primary",
            "kind" to "agentos",
            "agentId" to "runner",
        )
        return restTemplate.exchange(
            "/api/factory/workflows/$workflowId/start",
            HttpMethod.POST,
            HttpEntity(mapOf("workflow" to workflow, "execution" to execution), headers()),
            jsonType(),
        )
    }

    private fun mutateInstance(workflowId: String, transform: (Map<String, Any?>) -> Map<String, Any?>) {
        val current = workflowRepository.findInstance(scope, namespace, workflowId)!!
        val next = current.copy(revision = current.revision + 1, instance = transform(current.instance))
        assertThat(workflowRepository.updateInstance(scope, namespace, workflowId, current.revision, next)).isTrue()
    }

    @Test
    fun `relaunch inherits a ticket from a legacy definition`() {
        registerWorkstream()
        registerDefinition()
        assertThat(startCompat("legacy-ticket", "WZ-7").statusCode).isEqualTo(HttpStatus.CREATED)
        val response = relaunch("legacy-ticket", "legacy-ticket-relaunch")
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat((data(response.body)["instance"] as Map<*, *>)["ticket"]).isEqualTo("WZ-7")
    }

    @Test
    fun `archived definition is refused before incompatible inputs`() {
        registerWorkstream()
        registerDefinition(inputs = emptyList())
        assertThat(startCompat("legacy-archived", "WZ-7").statusCode).isEqualTo(HttpStatus.CREATED)
        mutateInstance("legacy-archived") { it + ("status" to "failed") }
        val projection = workflowRepository.findProjection(scope, namespace, "legacy-archived")!!
        val failed = projection.projection + ("status" to "failed")
        workflowRepository.publishProjection(
            scope,
            projection.copy(
                revision = 0,
                status = "failed",
                projection = failed,
                projectionHash = io.whozoss.factory.workflow.domain.CanonicalHash.workflowProjectionHash(failed),
            ),
            null,
        )
        assertThat(service.archiveDefinition(scope, "wf-http", "1.0.0")).isTrue()
        val response = relaunch("legacy-archived", "archived-relaunch")
        assertThat(response.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((response.body?.get("error") as Map<*, *>)["code"]).isEqualTo("WORKFLOW_DEFINITION_DEPRECATED")
    }

    @Test
    fun `relaunch of an explicitly named source preserves the name`() {
        registerWorkstream()
        registerDefinition()
        val original = createRun(
            mapOf("namespaceId" to namespace, "workflowType" to "wf-http", "title" to "Explicit"),
            "explicit-source",
        )
        val source = data(original.body)["workflowId"] as String
        val response = relaunch(source, "explicit-relaunch")
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(response.body)["title"]).isEqualTo("Explicit")
        assertThat((data(response.body)["instance"] as Map<*, *>)["caseTitleExplicit"]).isEqualTo(true)
    }

    @Test
    fun `relaunch refuses a removed source`() {
        registerWorkstream()
        registerDefinition()
        val created = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "removed-source")
        val source = data(created.body)["workflowId"] as String
        service.remove(scope, namespace, source)
        val response = relaunch(source, "removed-source-relaunch")
        assertThat(response.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((response.body?.get("error") as Map<*, *>)["code"]).isEqualTo("WORKFLOW_REMOVED")
    }

    @Test
    fun `relaunch refuses a purged source`() {
        registerWorkstream()
        registerDefinition()
        val created = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "purged-source")
        val source = data(created.body)["workflowId"] as String
        service.remove(scope, namespace, source)
        service.purge(scope, namespace, source)
        val response = relaunch(source, "purged-source-relaunch")
        assertThat(response.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat((response.body?.get("error") as Map<*, *>)["code"]).isEqualTo("WORKFLOW_PURGED")
    }

    @Test
    fun `relaunch without a mapped namespace never initializes it`() {
        val response = relaunch("missing", "valid-key", mapOf("namespaceId" to secondNamespace))
        assertThat(response.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat((response.body?.get("error") as Map<*, *>)["code"]).isEqualTo("WORKFLOW_NOT_FOUND")
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, secondNamespace)).isEmpty()
    }

    private fun assertTargetTombstone(response: ResponseEntity<Map<String, Any?>>, target: String, code: String) {
        assertError(response, HttpStatus.CONFLICT, code)
        val error = response.body?.get("error") as Map<*, *>
        assertThat((error["details"] as Map<*, *>)["workflowId"]).isEqualTo(target)
    }

    @Test
    fun `relaunch reports a removed target tombstone`() {
        val source = setupRelaunchSource()
        val target = data(relaunch(source, "tomb-key").body)["workflowId"] as String
        service.remove(scope, namespace, target)
        assertTargetTombstone(relaunch(source, "tomb-key"), target, "WORKFLOW_REMOVED")
    }

    @Test
    fun `relaunch reports a purged target tombstone without recreating it`() {
        val source = setupRelaunchSource()
        val target = data(relaunch(source, "tomb-key").body)["workflowId"] as String
        service.remove(scope, namespace, target)
        service.purge(scope, namespace, target)
        assertTargetTombstone(relaunch(source, "tomb-key"), target, "WORKFLOW_PURGED")
        assertThat(workflowRepository.findInstance(scope, namespace, target)).isNull()
    }

    private fun assertInvalidStart(response: ResponseEntity<Map<String, Any?>>) {
        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat((response.body?.get("error") as? Map<*, *>)?.get("code")).isEqualTo("INVALID_START_REQUEST")
    }

    @Test
    fun `workflow created in mapped workstream is absent from ws default but visible through scoped reads`() {
        registerDefinition()
        val created = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "mapped-scope")
        val workflowId = data(created.body)["workflowId"] as String

        assertThat(service.getProjection(scope, namespace, workflowId)["state"]).isEqualTo("absent")
        val detail = restTemplate.exchange(
            "/api/factory/workflows/$workflowId?namespaceId=$namespace",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(detail.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(detail.body)["state"]).isEqualTo("existing")
    }

    @Test
    fun `namespace scoped cockpit reads use the mapped workstream instead of ws default`() {
        registerDefinition()
        val created = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "mapped-reads")
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        val workflowId = data(created.body)["workflowId"] as String

        val paths = listOf(
            "/api/factory/workflows/$workflowId?namespaceId=$namespace",
            "/api/factory/workflows/$workflowId/projection?namespaceId=$namespace",
            "/api/factory/workflows/$workflowId/actions?namespaceId=$namespace",
            "/api/factory/workflows/$workflowId/attempts?namespaceId=$namespace",
            "/api/factory/workflows/$workflowId/session?namespaceId=$namespace",
            "/api/factory/workflows/$workflowId/timing?namespaceId=$namespace",
            "/api/factory/workflows/$workflowId/retries?namespaceId=$namespace",
            "/api/factory/workflows/$workflowId/metrics?namespaceId=$namespace",
            "/api/factory/workflows/$workflowId/metrics?namespaceId=$namespace&includeCaseCosts=true",
            "/api/factory/workflows/$workflowId/evidence?namespaceId=$namespace",
            "/api/factory/workflows/$workflowId/interactions?namespaceId=$namespace",
            "/api/factory/workflows/$workflowId/agent-questions?namespaceId=$namespace",
            "/api/factory/workflows/$workflowId/human-waits?namespaceId=$namespace",
        )
        paths.forEach { path ->
            val response = restTemplate.exchange(path, HttpMethod.GET, HttpEntity<Void>(headers()), jsonType())
            assertThat(response.statusCode).describedAs(path).isEqualTo(HttpStatus.OK)
        }
    }

    @Test
    fun `human waits require a namespace`() {
        val response = restTemplate.exchange(
            "/api/factory/workflows/workflow-id/human-waits",
            HttpMethod.GET, HttpEntity<Void>(headers()), jsonType(),
        )
        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat((response.body?.get("error") as? Map<*, *>)?.get("code")).isEqualTo("INVALID_NAMESPACE_ID")
    }

    @Test
    fun `list returns empty collections for an unmapped namespace without creating it`() {
        val unmapped = "5e5ce582-ea48-49e9-b9f8-d0a0b6f82e28"
        listOf("active", "removed").forEach { state ->
            val response = restTemplate.exchange(
                "/api/factory/workflows?namespaceId=${unmapped.uppercase()}&state=$state",
                HttpMethod.GET, HttpEntity<Void>(headers()), jsonType(),
            )
            assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
            assertThat(data(response.body)).containsEntry("namespaceId", unmapped)
                .containsEntry("state", state).containsEntry("truncated", false)
            assertThat(data(response.body)["items"] as List<*>).isEmpty()
        }
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, unmapped)).isEmpty()
    }

    @Test
    fun `empty collection handling does not bypass namespace or state validation`() {
        listOf(
            "/api/factory/workflows?namespaceId=invalid",
            "/api/factory/workflows?namespaceId=$secondNamespace&state=invalid",
        ).forEach { path ->
            val response = restTemplate.exchange(path, HttpMethod.GET, HttpEntity<Void>(headers()), jsonType())
            assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        }
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, secondNamespace)).isEmpty()
    }

    @Test
    fun `list does not disclose mappings from another organization`() {
        registerWorkstream(workstreamId = "foreign", namespaceId = secondNamespace, organizationId = "org-other")
        val response = restTemplate.exchange(
            "/api/factory/workflows?namespaceId=$secondNamespace",
            HttpMethod.GET, HttpEntity<Void>(headers()), jsonType(),
        )
        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(response.body)["items"] as List<*>).isEmpty()
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, secondNamespace)).isEmpty()
        assertThat(workstreamRepository.findDomainsByNamespace("org-other", secondNamespace)).hasSize(1)
    }

    @Test
    fun `namespace scoped read does not initialize a missing mapping`() {
        val unmapped = "5e5ce582-ea48-49e9-b9f8-d0a0b6f82e28"
        val response = restTemplate.exchange(
            "/api/factory/workflows/unknown?namespaceId=$unmapped",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )

        assertThat(response.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        assertThat((response.body?.get("error") as? Map<*, *>)?.get("code")).isEqualTo("WORKFLOW_NOT_FOUND")
        assertThat(workstreamRepository.findDomainsByNamespace(scope.organizationId, unmapped)).isEmpty()
    }

    @Test
    fun `compatibility start rejects a blank or missing title`() {
        registerWorkstream()
        registerDefinition()
        val execution = mapOf("namespaceId" to namespace, "runtimeId" to "agentos-primary", "kind" to "agentos", "agentId" to "runner")
        listOf<Map<String, Any?>>(
            emptyMap(),
            mapOf("title" to ""),
            mapOf("title" to "   "),
        ).forEachIndexed { index, titlePart ->
            val workflowId = "wf-no-title-$index"
            val body = mapOf(
                "workflow" to (mapOf("workflowId" to workflowId, "workflowType" to "wf-http") + titlePart),
                "execution" to execution,
                "controllerRequest" to "Implement the engineer request.",
            )
            val response = restTemplate.exchange("/api/factory/workflows/$workflowId/start", HttpMethod.POST, HttpEntity(body, headers()), jsonType())
            assertInvalidStart(response)
        }
    }

    @Test
    fun `compatibility start rejects a blank controller request for the cockpit execution`() {
        registerWorkstream()
        registerDefinition()
        val body = mapOf(
            "workflow" to mapOf("workflowId" to "wf-blank-request", "workflowType" to "wf-http", "title" to "T"),
            "execution" to mapOf("namespaceId" to namespace, "runtimeId" to "factory-dashboard", "kind" to "agentos", "agentId" to "factory-agent"),
            "controllerRequest" to "   ",
        )
        val response = restTemplate.exchange("/api/factory/workflows/wf-blank-request/start", HttpMethod.POST, HttpEntity(body, headers()), jsonType())
        assertInvalidStart(response)
    }

    @Test
    fun `start returns 201 with the created snapshot and detail returns existing`() {
        registerWorkstream()
        registerDefinition()
        val startBody = mapOf(
            "workflow" to mapOf(
                "workflowId" to "wf-http-1",
                "workflowType" to "wf-http",
                "title" to "HTTP start",
            ),
            "execution" to mapOf(
                "namespaceId" to namespace,
                "runtimeId" to "agentos-primary",
                "kind" to "agentos",
                "agentId" to "runner",
                "caseId" to "case-http",
                "actorId" to "spoofed-body-user",
            ),
            "controllerRequest" to "Implement the engineer request.",
        )
        val start = restTemplate.exchange(
            "/api/factory/workflows/wf-http-1/start",
            HttpMethod.POST,
            HttpEntity(startBody, headers()),
            jsonType(),
        )
        assertThat(start.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(data(start.body)["created"]).isEqualTo(true)
        assertThat(data(start.body)["revision"]).isEqualTo(1)
        val controllerRequest = data(start.body)["controllerRequest"] as Map<*, *>
        assertThat(controllerRequest["text"]).isEqualTo("Implement the engineer request.")
        assertThat(controllerRequest["namespaceId"]).isEqualTo(namespace)
        assertThat(controllerRequest["actorId"]).isEqualTo(TEST_USER_ID)
        assertThat(controllerRequest["source"]).isEqualTo("factory-cockpit")
        assertThat(controllerRequest["observedAt"]).isNotNull
        val persisted = data(start.body)["instance"] as Map<*, *>
        assertThat((persisted["controllerExecution"] as Map<*, *>)["actorId"]).isEqualTo(TEST_USER_ID)

        val detail = restTemplate.exchange(
            "/api/factory/workflows/wf-http-1?namespaceId=$namespace",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(detail.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(detail.body)["state"]).isEqualTo("existing")
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `start propagates an optional ticket into the instance and its relations`() {
        registerWorkstream()
        registerDefinition()
        val startBody = mapOf(
            "workflow" to mapOf(
                "workflowId" to "wf-http-ticket",
                "workflowType" to "wf-http",
                "title" to "HTTP start ticket",
                "ticket" to "JIRA-7",
            ),
            "execution" to mapOf(
                "namespaceId" to namespace,
                "runtimeId" to "agentos-primary",
                "kind" to "agentos",
                "agentId" to "runner",
            ),
            "controllerRequest" to "Implement ticket JIRA-7.",
        )
        val start = restTemplate.exchange(
            "/api/factory/workflows/wf-http-ticket/start",
            HttpMethod.POST,
            HttpEntity(startBody, headers()),
            jsonType(),
        )
        assertThat(start.statusCode).isEqualTo(HttpStatus.CREATED)
        val payload = data(start.body)
        val instance = payload["instance"] as Map<String, Any?>
        assertThat(instance["ticket"]).isEqualTo("JIRA-7")
        assertThat(instance["caseTitleExplicit"]).isEqualTo(true)
        val relations = payload["relations"] as Map<String, Any?>
        assertThat(relations["ticket"]).isEqualTo("JIRA-7")
    }

    @Test
    fun `compatibility start without prose still persists authenticated actor instead of body actor`() {
        registerWorkstream()
        registerDefinition()
        val response = restTemplate.exchange("/api/factory/workflows/authenticated-start/start", HttpMethod.POST,
            HttpEntity(mapOf(
                "workflow" to mapOf("workflowId" to "authenticated-start", "workflowType" to "wf-http", "title" to "Title"),
                "execution" to mapOf("namespaceId" to namespace, "runtimeId" to "agentos-primary", "kind" to "agentos",
                    "agentId" to "runner", "actorId" to "victim"),
            ), headers()), jsonType())
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
        val attribution = data(response.body)["controllerRequest"] as Map<*, *>
        assertThat(attribution["actorId"]).isEqualTo(TEST_USER_ID)
        assertThat(attribution["text"]).isEqualTo("")
        assertThat((data(response.body)["controllerExecution"] as Map<*, *>)["actorId"]).isEqualTo(TEST_USER_ID)
    }

    @Test
    fun `start requires a bounded controller request`() {
        registerWorkstream()
        registerDefinition()
        val startBody = mapOf(
            "workflow" to mapOf(
                "workflowId" to "wf-http-no-request",
                "workflowType" to "wf-http",
                "title" to "HTTP start",
            ),
            "execution" to mapOf(
                "namespaceId" to namespace,
                "runtimeId" to "factory-dashboard",
                "kind" to "agentos",
                "agentId" to "factory-agent",
            ),
        )
        val start = restTemplate.exchange(
            "/api/factory/workflows/wf-http-no-request/start",
            HttpMethod.POST,
            HttpEntity(startBody, headers()),
            jsonType(),
        )
        assertThat(start.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        val error = start.body?.get("error") as? Map<*, *>
        assertThat(error?.get("code")).isEqualTo("INVALID_START_REQUEST")
    }

    @Test
    fun `start rejects an invalid execution with 400`() {
        registerDefinition()
        val startBody = mapOf(
            "workflow" to mapOf(
                "workflowId" to "wf-http-2",
                "workflowType" to "wf-http",
                "title" to "HTTP start",
            ),
            "execution" to mapOf(
                "namespaceId" to "not-a-uuid",
                "runtimeId" to "agentos-primary",
                "kind" to "agentos",
                "agentId" to "runner",
            ),
            "controllerRequest" to "Implement the engineer request.",
        )
        val start = restTemplate.exchange(
            "/api/factory/workflows/wf-http-2/start",
            HttpMethod.POST,
            HttpEntity(startBody, headers()),
            jsonType(),
        )
        assertThat(start.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        val error = start.body?.get("error") as? Map<*, *>
        assertThat(error?.get("code")).isEqualTo("INVALID_NAMESPACE_ID")
    }

    // ----- optional namespaceId on the list route ------------------------

    @Suppress("UNCHECKED_CAST")
    private fun listIds(payload: Map<String, Any?>): List<String> =
        (payload["items"] as? List<*>)
            ?.filterIsInstance<Map<String, Any?>>()
            ?.mapNotNull { it["workflowId"] as? String }
            ?: emptyList()

    private fun publish(workflowId: String, namespaceId: String) {
        publishWithType(workflowId, namespaceId, "wf-http")
    }

    private fun publishWithType(workflowId: String, namespaceId: String, workflowType: String) {
        if (workstreamRepository.findDomainsByNamespace(scope.organizationId, namespaceId).isEmpty()) {
            registerWorkstream(
                workstreamId = if (namespaceId == namespace) scope.workstreamId else "second-workstream",
                namespaceId = namespaceId,
            )
        }
        val body = mapOf(
            "execution" to mapOf(
                "namespaceId" to namespaceId,
                "runtimeId" to "factory-dashboard",
                "kind" to "coday-express",
                "agentId" to "runner",
            ),
            "projection" to mapOf(
                "schemaVersion" to "2",
                "workflowId" to workflowId,
                "workflowType" to workflowType,
                "title" to "Listed $workflowId",
                "status" to "ready",
                "steps" to listOf(
                    mapOf(
                        "id" to "gate",
                        "name" to "Gate",
                        "status" to "ready",
                        "responsibility" to mapOf("kind" to "human"),
                    ),
                ),
            ),
        )
        val response = restTemplate.exchange(
            "/api/factory/workflows/$workflowId/projection",
            HttpMethod.PUT,
            HttpEntity(body, headers()),
            jsonType(),
        )
        assertThat(response.statusCode).isEqualTo(HttpStatus.CREATED)
    }

    @Test
    fun `list without namespaceId is rejected rather than aggregating workstreams`() {
        publish("wf-list-a", namespace)
        publish("wf-list-b", secondNamespace)

        val response = restTemplate.exchange(
            "/api/factory/workflows?state=active",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat((response.body?.get("error") as? Map<*, *>)?.get("code")).isEqualTo("INVALID_NAMESPACE_ID")
        assertThat(response.body).doesNotContainKey("data")
    }

    @Test
    fun `list filters by workflowType and bounds with limit reporting truncation`() {
        publishWithType("wf-type-a", namespace, "wf-http")
        publishWithType("wf-type-b", namespace, "wf-other")

        val filtered = restTemplate.exchange(
            "/api/factory/workflows?namespaceId=$namespace&state=active&workflowType=wf-other",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(filtered.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(listIds(data(filtered.body))).containsExactly("wf-type-b")

        val limited = restTemplate.exchange(
            "/api/factory/workflows?namespaceId=$namespace&state=active&limit=1",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(limited.statusCode).isEqualTo(HttpStatus.OK)
        val limitedData = data(limited.body)
        assertThat((limitedData["items"] as? List<*>)).hasSize(1)
        assertThat(limitedData["truncated"]).isEqualTo(true)

        // No filter: regression — every workflow of the namespace, not truncated.
        val unfiltered = restTemplate.exchange(
            "/api/factory/workflows?namespaceId=$namespace&state=active",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(unfiltered.statusCode).isEqualTo(HttpStatus.OK)
        val unfilteredData = data(unfiltered.body)
        assertThat(listIds(unfilteredData)).containsExactlyInAnyOrder("wf-type-a", "wf-type-b")
        assertThat(unfilteredData["truncated"]).isEqualTo(false)

        // An out-of-range limit is coerced into the [1, 200] contract bound.
        val coerced = restTemplate.exchange(
            "/api/factory/workflows?namespaceId=$namespace&state=active&limit=9999",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(coerced.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(listIds(data(coerced.body))).containsExactlyInAnyOrder("wf-type-a", "wf-type-b")
    }

    @Test
    fun `list with namespaceId returns only that namespace`() {
        publish("wf-list-a", namespace)
        publish("wf-list-b", secondNamespace)

        val response = restTemplate.exchange(
            "/api/factory/workflows?namespaceId=$namespace&state=active",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        val ids = listIds(data(response.body))
        assertThat(ids).containsExactly("wf-list-a")
    }

    @Test
    fun `tenant scope isolation keeps other scopes invisible to a scope-wide list`() {
        publish("wf-list-a", namespace)

        val otherScope = TenantScope("org-other", "ws-other")
        service.publishProjection(
            otherScope,
            secondNamespace,
            "wf-other-scope",
            mapOf(
                "schemaVersion" to "2",
                "workflowId" to "wf-other-scope",
                "workflowType" to "wf-http",
                "title" to "Other scope",
                "status" to "ready",
                "steps" to listOf(
                    mapOf(
                        "id" to "gate",
                        "name" to "Gate",
                        "status" to "ready",
                        "responsibility" to mapOf("kind" to "human"),
                    ),
                ),
            ),
            0,
            null,
        )

        assertThat(listIds(service.listProjections(scope, null, "active")))
            .contains("wf-list-a")
            .doesNotContain("wf-other-scope")
        assertThat(listIds(service.listProjections(otherScope, null, "active")))
            .containsExactly("wf-other-scope")
    }

    @Test
    fun `explicit cancellation is wired by default since the SSE cutover and reports an unknown attempt`() {
        registerWorkstream()
        // Since the final cutover the durable SSE bridge is enabled by default, so
        // the cancellation service is wired and the route no longer answers
        // BRIDGE_CANCELLATION_UNAVAILABLE; an unknown attempt is reported as not found.
        val body = mapOf("namespaceId" to namespace, "expectedRevision" to 1)
        val response = restTemplate.exchange(
            "/api/factory/workflows/wf-cancel/attempts/attempt-1/cancel",
            HttpMethod.POST,
            HttpEntity(body, headers()),
            jsonType(),
        )
        assertThat(response.statusCode).isEqualTo(HttpStatus.NOT_FOUND)
        val error = response.body?.get("error") as? Map<*, *>
        assertThat(error?.get("code")).isEqualTo("ATTEMPT_NOT_FOUND")
    }

    @Test
    fun `correction-decisions route validates request shape and records an idempotent stop decision`() {
        registerWorkstream()
        registerDefinition()
        val created = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "corr-http-run")
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        val workflowId = data(created.body)["workflowId"] as String

        val current = workflowRepository.findInstance(scope, namespace, workflowId)!!
        val correction = mapOf(
            "cycleId" to "cycle-http",
            "status" to "waiting_human",
            "cycleNumber" to 2,
            "maxCycles" to 2,
            "triggeringStepId" to "gate",
            "returnTargetStepId" to "gate",
            "resultId" to "res-1",
        )
        val execution = mapOf("executionId" to "exec-gate-1", "stepId" to "gate", "executionNumber" to 1, "cycleNumber" to 0, "status" to "failed")
        val seeded = current.copy(
            revision = current.revision + 1,
            instance = current.instance + ("status" to "waiting_human"),
            projection = current.projection + mapOf(
                "status" to "waiting_human",
                "stepExecutions" to listOf(execution),
                "correction" to correction,
            ),
        )
        assertThat(workflowRepository.updateInstance(scope, namespace, workflowId, current.revision, seeded)).isTrue()
        workflowRepository.upsertStepState(
            scope,
            io.whozoss.factory.workflow.domain.WorkflowStepStateRecord(
                namespace, workflowId, "gate", 1, "failed", mapOf("execution" to execution),
            ),
        )
        val interaction = io.whozoss.factory.workflow.domain.HumanInteractionRecord(
            interactionId = "int-corr-http",
            namespaceId = namespace,
            workflowId = workflowId,
            stepId = "gate",
            interactionType = "correction_exhausted",
            status = "waiting",
            revision = 1,
            payload = mapOf("executionId" to "exec-gate-1", "correction" to mapOf("cycleId" to "cycle-http")),
        )
        service.listInteractions(scope, namespace, workflowId, openOnly = true)
        val interactionRepo = org.springframework.test.util.ReflectionTestUtils.getField(service, "interactionRepository")
            as io.whozoss.factory.workflow.persistence.HumanInteractionRepository
        interactionRepo.insert(scope, interaction)

        val url = "/api/factory/workflows/$workflowId/correction-decisions"
        val validBody = mapOf(
            "namespaceId" to namespace,
            "interactionId" to "int-corr-http",
            "expectedRevision" to seeded.revision,
            "decision" to "stop_correction",
        )

        // Missing Idempotency-Key -> 400 INVALID_REQUEST
        val missingKey = restTemplate.exchange(url, HttpMethod.POST, HttpEntity(validBody, headers()), jsonType())
        assertError(missingKey, HttpStatus.BAD_REQUEST, "INVALID_REQUEST")

        // Unknown field -> 400 INVALID_REQUEST
        val unknownField = restTemplate.exchange(
            url,
            HttpMethod.POST,
            HttpEntity(validBody + ("unknown" to true), headers().apply { set("Idempotency-Key", "corr-k1") }),
            jsonType(),
        )
        assertError(unknownField, HttpStatus.BAD_REQUEST, "INVALID_REQUEST")

        // Unknown interaction -> 404 INTERACTION_NOT_FOUND
        val unknownInteraction = restTemplate.exchange(
            url,
            HttpMethod.POST,
            HttpEntity(validBody + ("interactionId" to "missing-int"), headers().apply { set("Idempotency-Key", "corr-k2") }),
            jsonType(),
        )
        assertError(unknownInteraction, HttpStatus.NOT_FOUND, "INTERACTION_NOT_FOUND")

        // Valid Stop decision -> 200 idempotent=false, then replay -> 200 idempotent=true
        val first = restTemplate.exchange(
            url,
            HttpMethod.POST,
            HttpEntity(validBody, headers().apply { set("Idempotency-Key", "corr-stop-key") }),
            jsonType(),
        )
        assertThat(first.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(first.body)).containsEntry("decision", "stop_correction")
            .containsEntry("status", "failed")
            .containsEntry("idempotent", false)

        val replay = restTemplate.exchange(
            url,
            HttpMethod.POST,
            HttpEntity(validBody, headers().apply { set("Idempotency-Key", "corr-stop-key") }),
            jsonType(),
        )
        assertThat(replay.statusCode).isEqualTo(HttpStatus.OK)
        assertThat(data(replay.body)).containsEntry("idempotent", true)
    }

    @Test
    fun `interactions route returns the submission of an open checkpoint`() {
        registerWorkstream()
        registerDefinition()
        val created = createRun(mapOf("namespaceId" to namespace, "workflowType" to "wf-http"), "submission-http-run")
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        val workflowId = data(created.body)["workflowId"] as String

        val submission = mapOf(
            "items" to listOf(
                mapOf(
                    "stepId" to "plan",
                    "summary" to "Plan ready",
                    "artifacts" to emptyList<Any>(),
                    "attemptId" to "attempt-plan-1",
                    "caseId" to "case-plan-1",
                ),
            ),
            "instructions" to "Review the plan.",
        )
        service.listInteractions(scope, namespace, workflowId, openOnly = true)
        val interactionRepo = org.springframework.test.util.ReflectionTestUtils.getField(service, "interactionRepository")
            as io.whozoss.factory.workflow.persistence.HumanInteractionRepository
        interactionRepo.insert(
            scope,
            io.whozoss.factory.workflow.domain.HumanInteractionRecord(
                interactionId = "int-submission-http",
                namespaceId = namespace,
                workflowId = workflowId,
                stepId = "gate",
                interactionType = "checkpoint",
                status = "waiting",
                revision = 1,
                payload = mapOf(
                    "stepId" to "gate",
                    "actions" to listOf(mapOf("id" to "approve", "label" to "Approve")),
                    "submission" to submission,
                ),
            ),
        )

        val response = restTemplate.exchange(
            "/api/factory/workflows/$workflowId/interactions?namespaceId=$namespace",
            HttpMethod.GET,
            HttpEntity<Void>(headers()),
            jsonType(),
        )

        assertThat(response.statusCode).isEqualTo(HttpStatus.OK)
        val item = (data(response.body)["items"] as List<*>).map { it as Map<*, *> }
            .single { it["interactionId"] == "int-submission-http" }
        assertThat(item["submission"]).isEqualTo(submission)
    }
}
