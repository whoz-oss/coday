package io.whozoss.factory.workflow.web

import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.whozoss.factory.Neo4jDomainIntegrationTest
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.workflow.domain.CanonicalHash
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workstream.domain.Workstream
import io.whozoss.factory.workstream.domain.WorkstreamStatus
import io.whozoss.factory.workstream.persistence.Neo4jWorkstreamRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.test.web.client.TestRestTemplate
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.HttpEntity
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import java.nio.file.Files
import java.nio.file.Path

/**
 * Repository-file catalog (WZ-36733) against the real HTTP stack and embedded Neo4j. Only the AgentOS transport is a
 * double: it serves a temporary directory as the namespace `configPath`.
 */
@Import(WorkflowDefinitionRepositorySourceIntegrationTest.ProxyConfiguration::class)
class WorkflowDefinitionRepositorySourceIntegrationTest : Neo4jDomainIntegrationTest() {

    @TestConfiguration
    class ProxyConfiguration {
        @Bean
        @Primary
        fun repositorySourceProxy(): AgentOsProxyClient = mockk(relaxed = true)
    }

    @Autowired private lateinit var restTemplate: TestRestTemplate
    @Autowired private lateinit var proxy: AgentOsProxyClient
    @Autowired private lateinit var workflowRepository: WorkflowRepository
    @Autowired private lateinit var workstreamRepository: Neo4jWorkstreamRepository

    @TempDir
    lateinit var configDir: Path

    private val namespace = "0d4bd471-df37-43d8-a8f7-c989f95e71d7"
    private val type = "wf-repo-it"

    @BeforeEach
    fun prepare() {
        clearMocks(proxy)
        every { proxy.resolveConfigPath(namespace, any()) } returns configDir.toString()
        every { proxy.fetchNamespaces(any()) } returns listOf(mapOf("id" to namespace, "configPath" to configDir.toString()))
        every { proxy.resolveRepoRoot(any(), any()) } returns "/repo"
        every { proxy.getRunCost(any(), any()) } returns null
        workstreamRepository.create(
            scope,
            Workstream(
                organizationId = scope.organizationId,
                workstreamId = scope.workstreamId,
                namespaceId = namespace,
                name = "Repository workstream",
                status = WorkstreamStatus.ACTIVE,
            ),
        )
    }

    private fun definition(title: String = "Repository workflow"): Map<String, Any?> = linkedMapOf(
        "schemaVersion" to "1",
        "workflowType" to type,
        "version" to "1.0.0",
        "title" to title,
        "steps" to listOf(
            linkedMapOf(
                "id" to "gate",
                "name" to "Gate",
                "responsibility" to linkedMapOf("kind" to "human", "name" to "reviewer"),
                "dependsOn" to emptyList<String>(),
            ),
        ),
    )

    private fun filePath(): Path = configDir.resolve("factory/workflows/$type/1.0.0.json")

    private fun writeFile(title: String = "Repository workflow") {
        Files.createDirectories(filePath().parent)
        Files.writeString(filePath(), ObjectMapper().writeValueAsString(definition(title)))
    }

    private fun jsonType() = object : ParameterizedTypeReference<Map<String, Any?>>() {}

    private fun headers(key: String? = null) = HttpHeaders().apply {
        contentType = MediaType.APPLICATION_JSON
        if (key != null) set("Idempotency-Key", key)
    }

    private fun get(path: String): ResponseEntity<Map<String, Any?>> =
        restTemplate.exchange(path, HttpMethod.GET, HttpEntity<Void>(headers()), jsonType())

    private fun post(path: String, body: Any?, key: String? = null): ResponseEntity<Map<String, Any?>> =
        restTemplate.exchange(path, HttpMethod.POST, HttpEntity(body, headers(key)), jsonType())

    @Suppress("UNCHECKED_CAST")
    private fun data(response: ResponseEntity<Map<String, Any?>>): Map<String, Any?> =
        response.body?.get("data") as? Map<String, Any?> ?: emptyMap()

    @Suppress("UNCHECKED_CAST")
    private fun items(response: ResponseEntity<Map<String, Any?>>): List<Map<String, Any?>> =
        data(response)["items"] as? List<Map<String, Any?>> ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    private fun errorCode(response: ResponseEntity<Map<String, Any?>>): String? =
        (response.body?.get("error") as? Map<String, Any?>)?.get("code") as? String

    private fun listCatalog() = get("/api/factory/workflow-definitions?namespaceId=$namespace")

    private fun launch(key: String, body: Map<String, Any?> = emptyMap()) = post(
        "/api/factory/workflows",
        mapOf("namespaceId" to namespace, "workflowType" to type) + body,
        key,
    )

    @Test
    fun `a repository file is listed without any registry write and creating a flow writes no file`() {
        writeFile()

        val listed = items(listCatalog()).single { it["workflowType"] == type }
        assertThat(listed).containsEntry("sources", listOf("REPO")).containsEntry("launchable", true)
        assertThat(workflowRepository.findDefinition(scope, type, "1.0.0")).isNull()

        val registered = post("/api/factory/workflow-definitions", definition())
        assertThat(registered.statusCode).isEqualTo(HttpStatus.CREATED)
        val merged = items(listCatalog()).single { it["workflowType"] == type }
        assertThat(merged).containsEntry("sources", listOf("REGISTRY", "REPO")).containsEntry("conflict", false)

        val other = definition().toMutableMap().apply { put("workflowType", "wf-registry-only") }
        assertThat(post("/api/factory/workflow-definitions", other).statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(Files.exists(configDir.resolve("factory/workflows/wf-registry-only"))).isFalse()
    }

    @Test
    fun `launching a file only definition pins it in the registry and survives the file deletion and a relaunch`() {
        writeFile()
        val listed = items(listCatalog()).single { it["workflowType"] == type }
        val hash = listed["definitionHash"] as String

        val created = launch("launch-1", mapOf("definitionVersion" to "1.0.0", "definitionHash" to hash))

        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(workflowRepository.findDefinition(scope, type, "1.0.0")?.definitionHash).isEqualTo(hash)

        Files.delete(filePath())
        val source = data(created)["workflowId"] as String
        val relaunched = post("/api/factory/workflows/$source/relaunch", mapOf("namespaceId" to namespace), "relaunch-1")
        assertThat(relaunched.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(workflowRepository.findDefinition(scope, type, "1.0.0")?.definitionHash).isEqualTo(hash)
        // the catalog now only knows the registry entry
        assertThat(items(listCatalog()).single { it["workflowType"] == type }).containsEntry("sources", listOf("REGISTRY"))
    }

    @Test
    fun `a launch without a pin resolves the single file definition`() {
        writeFile()

        val created = launch("launch-unpinned")

        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(workflowRepository.findDefinition(scope, type, "1.0.0")).isNotNull()
    }

    @Test
    fun `a registry and file conflict is explicit and the launch is refused`() {
        writeFile("From the repository")
        assertThat(post("/api/factory/workflow-definitions", definition("From the registry")).statusCode).isEqualTo(HttpStatus.CREATED)

        val item = items(listCatalog()).single { it["workflowType"] == type }
        assertThat(item).containsEntry("conflict", true).containsEntry("launchable", false)

        val refused = launch("launch-conflict")
        assertThat(refused.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(errorCode(refused)).isEqualTo("WORKFLOW_DEFINITION_CONFLICT")
    }

    @Test
    fun `a run pinned to the registry copy keeps it and relaunches on it after a differing file appears`() {
        assertThat(post("/api/factory/workflow-definitions", definition("From the registry")).statusCode).isEqualTo(HttpStatus.CREATED)
        val registryHash = workflowRepository.findDefinition(scope, type, "1.0.0")!!.definitionHash
        val created = launch("pinned-active", mapOf("definitionVersion" to "1.0.0", "definitionHash" to registryHash))
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)

        writeFile("From the repository")
        val source = data(created)["workflowId"] as String
        val relaunched = post("/api/factory/workflows/$source/relaunch", mapOf("namespaceId" to namespace), "pinned-active-relaunch")

        assertThat(relaunched.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat((data(relaunched)["instance"] as Map<*, *>)["definitionHash"]).isEqualTo(registryHash)
        assertThat(workflowRepository.findDefinition(scope, type, "1.0.0")?.definitionHash).isEqualTo(registryHash)
    }

    @Test
    fun `a run pinned to an archived registry copy is never relaunched from a differing file`() {
        assertThat(post("/api/factory/workflow-definitions", definition("From the registry")).statusCode).isEqualTo(HttpStatus.CREATED)
        val registryHash = workflowRepository.findDefinition(scope, type, "1.0.0")!!.definitionHash
        val created = launch("pinned-archived", mapOf("definitionVersion" to "1.0.0", "definitionHash" to registryHash))
        assertThat(created.statusCode).isEqualTo(HttpStatus.CREATED)
        val source = data(created)["workflowId"] as String
        makeTerminal(source)

        val archived = restTemplate.exchange(
            "/api/factory/workflow-definitions/$type/1.0.0",
            HttpMethod.DELETE,
            HttpEntity<Void>(headers()),
            jsonType(),
        )
        assertThat(archived.statusCode).isEqualTo(HttpStatus.OK)
        writeFile("From the repository")

        val relaunched = post("/api/factory/workflows/$source/relaunch", mapOf("namespaceId" to namespace), "pinned-archived-relaunch")
        assertThat(relaunched.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(errorCode(relaunched)).isEqualTo("WORKFLOW_DEFINITION_DEPRECATED")

        val fileRow = items(listCatalog()).single { it["workflowType"] == type }
        assertThat(fileRow).containsEntry("sources", listOf("REPO")).containsEntry("launchable", false)
            .containsEntry("blockedReason", "WORKFLOW_DEFINITION_VERSION_ARCHIVED")
            .containsEntry("registryDefinitionHash", registryHash)

        val unpinned = launch("archived-unpinned")
        assertThat(unpinned.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(errorCode(unpinned)).isEqualTo("WORKFLOW_DEFINITION_CONFLICT")
        assertThat(workflowRepository.findDefinition(scope, type, "1.0.0")?.definitionHash).isEqualTo(registryHash)
    }

    /** Moves a run to `failed`, as `WorkflowControllerHttpTest` does, so that archiving its definition is allowed. */
    private fun makeTerminal(workflowId: String) {
        val current = workflowRepository.findInstance(scope, namespace, workflowId)!!
        val next = current.copy(revision = current.revision + 1, instance = current.instance + ("status" to "failed"))
        assertThat(workflowRepository.updateInstance(scope, namespace, workflowId, current.revision, next)).isTrue()
        val projection = workflowRepository.findProjection(scope, namespace, workflowId)!!
        val failed = projection.projection + ("status" to "failed")
        workflowRepository.publishProjection(
            scope,
            projection.copy(
                revision = 0,
                status = "failed",
                projection = failed,
                projectionHash = CanonicalHash.workflowProjectionHash(failed),
            ),
            null,
        )
    }

    @Test
    fun `a broken file is a diagnostic and is never launchable`() {
        Files.createDirectories(filePath().parent)
        Files.writeString(filePath(), "{ broken")

        val response = listCatalog()

        assertThat(items(response).filter { it["workflowType"] == type }).isEmpty()
        @Suppress("UNCHECKED_CAST")
        val diagnostics = data(response)["diagnostics"] as List<Map<String, Any?>>
        assertThat(diagnostics.single()).containsEntry("code", "WORKFLOW_FILE_INVALID_JSON")
        assertThat(launch("launch-broken").statusCode).isEqualTo(HttpStatus.NOT_FOUND)
    }

    @Test
    fun `an invalid namespace id is refused`() {
        val response = get("/api/factory/workflow-definitions?namespaceId=not-a-uuid")

        assertThat(response.statusCode).isEqualTo(HttpStatus.BAD_REQUEST)
        assertThat(errorCode(response)).isEqualTo("INVALID_NAMESPACE_ID")
    }

    @Test
    fun `the agent facade starts a file only definition and refuses a conflicting identity`() {
        writeFile()
        val facade = "/api/factory/workstream-service/workflows?namespaceId=$namespace"

        val started = post(facade, mapOf("workflowType" to type), "facade-file")
        assertThat(started.statusCode).isEqualTo(HttpStatus.CREATED)
        assertThat(workflowRepository.findDefinition(scope, type, "1.0.0")).isNotNull()

        // a changed file now differs from the registered copy: the identity is in conflict
        writeFile("Edited after publication")
        val refused = post(facade, mapOf("workflowType" to type), "facade-conflict")
        assertThat(refused.statusCode).isEqualTo(HttpStatus.CONFLICT)
        assertThat(errorCode(refused)).isEqualTo("WORKFLOW_DEFINITION_CONFLICT")
    }

    @Test
    fun `the cockpit create path enforces the allowed workflow types of the workstream`() {
        writeFile()
        val configured = workstreamRepository.findDomain(scope, scope.workstreamId)!!

        workstreamRepository.save(scope, configured.copy(allowedWorkflowTypes = listOf("another-type")))
        val denied = launch("boundary-denied")
        assertThat(denied.statusCode).isEqualTo(HttpStatus.FORBIDDEN)
        assertThat(errorCode(denied)).isEqualTo("WORKSTREAM_BOUNDARY_VIOLATION")
        assertThat(workflowRepository.listInstances(scope, namespace)).isEmpty()
        assertThat(workflowRepository.findDefinition(scope, type, "1.0.0")).isNull()

        workstreamRepository.save(scope, configured.copy(allowedWorkflowTypes = emptyList()))
        assertThat(launch("boundary-open").statusCode).isEqualTo(HttpStatus.CREATED)
    }
}
