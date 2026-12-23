package io.whozoss.factory.workflow.service

import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.error.FactoryException
import io.whozoss.factory.persistence.OrganizationScope
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionStatuses
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidation
import io.whozoss.factory.workflow.domain.WorkflowDefinitionValidator
import io.whozoss.factory.workflow.domain.WorkflowInstanceRecord
import io.whozoss.factory.workflow.domain.WorkflowException
import io.whozoss.factory.workflow.domain.hashWorkflowDefinition
import io.whozoss.factory.workflow.persistence.WorkflowDefinitionCreator
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workstream.WorkstreamService
import io.whozoss.factory.workstream.domain.Workstream
import io.whozoss.factory.workstream.domain.WorkstreamStatus
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class WorkflowDefinitionCatalogTest {
    private val org = "org-a"
    private val orgScope = OrganizationScope(org)
    private val scope = TenantScope(org, "ws-a")
    private val nsA = "0d4bd471-df37-43d8-a8f7-c989f95e71d7"
    private val nsB = "1e5ce582-ea48-49e9-b9f8-d0a0b6f82e28"
    private val mapper = ObjectMapper()

    private val repository = mockk<WorkflowRepository>()
    private val creator = mockk<WorkflowDefinitionCreator>()
    private val proxy = mockk<AgentOsProxyClient>()
    private val workstreams = mockk<WorkstreamService>()
    private val catalog = WorkflowDefinitionCatalog(repository, creator, RepositoryWorkflowDefinitionSource(mapper), proxy, workstreams)

    @TempDir
    lateinit var dirA: Path

    @TempDir
    lateinit var dirB: Path

    private val registry = mutableListOf<WorkflowDefinitionRecord>()
    private var allowed: List<String> = emptyList()

    @BeforeEach
    fun setUp() {
        registry.clear()
        allowed = emptyList()
        every { repository.listDefinitions(orgScope) } answers { registry.toList() }
        every { repository.findDefinition(orgScope, any(), any()) } answers {
            registry.firstOrNull { it.workflowType == secondArg<String>() && it.version == thirdArg<String>() }
        }
        every { repository.findInstance(any(), any(), any()) } returns null
        every { proxy.resolveConfigPath(nsA, any()) } returns dirA.toString()
        every { proxy.resolveConfigPath(nsB, any()) } returns dirB.toString()
        every { proxy.fetchNamespaces(any()) } returns listOf(
            mapOf("id" to nsA, "configPath" to dirA.toString()),
            mapOf("id" to nsB, "configPath" to dirB.toString()),
        )
        every { workstreams.findByNamespace(org, any()) } answers {
            Workstream(org, "ws-a", secondArg<String>(), "ws", WorkstreamStatus.ACTIVE, allowedWorkflowTypes = allowed)
        }
        every { workstreams.findDomain(scope, "ws-a") } answers {
            Workstream(org, "ws-a", nsA, "ws", WorkstreamStatus.ACTIVE, allowedWorkflowTypes = allowed)
        }
        every { creator.createIfAbsent(orgScope, any()) } answers {
            val record = secondArg<WorkflowDefinitionRecord>()
            val exists = registry.any { it.workflowType == record.workflowType && it.version == record.version }
            if (!exists) registry += record
            !exists
        }
    }

    private fun definitionJson(type: String = "wf-x", version: String = "1.0.0", title: String = "Workflow X") = """
        {"schemaVersion":"1","workflowType":"$type","version":"$version","title":"$title",
         "steps":[{"id":"gate","name":"Gate","responsibility":{"kind":"human","name":"reviewer"},"dependsOn":[]}]}
    """.trimIndent()

    private fun recordOf(json: String, status: String = WorkflowDefinitionStatuses.ACTIVE): WorkflowDefinitionRecord {
        val valid = WorkflowDefinitionValidator.validate(mapper.readValue(json, Any::class.java)) as WorkflowDefinitionValidation.Valid
        return WorkflowDefinitionRecord(
            workflowType = valid.definition["workflowType"] as String,
            version = valid.definition["version"] as String,
            definitionHash = hashWorkflowDefinition(valid.definition),
            definition = valid.definition,
            status = status,
        )
    }

    private fun file(dir: Path, json: String, type: String = "wf-x", version: String = "1.0.0") {
        val target = dir.resolve("factory/workflows/$type/$version.json")
        Files.createDirectories(target.parent)
        Files.writeString(target, json)
    }

    @Suppress("UNCHECKED_CAST")
    private fun items(data: Map<String, Any?>) = data["items"] as List<Map<String, Any?>>

    @Suppress("UNCHECKED_CAST")
    private fun diagnostics(data: Map<String, Any?>) = data["diagnostics"] as List<Map<String, Any?>>

    private fun errorCodeOf(block: () -> Unit): String? =
        runCatching(block).exceptionOrNull().let { (it as? FactoryException)?.errorCode }

    @Test
    fun `a file only definition is listed as repo and launchable`() {
        file(dirA, definitionJson())

        val data = catalog.list(org, nsA, "user", false)

        val item = items(data).single()
        assertThat(item).containsEntry("sources", listOf("REPO")).containsEntry("status", "ACTIVE")
            .containsEntry("launchable", true).containsEntry("conflict", false)
            .containsEntry("repoPath", "factory/workflows/wf-x/1.0.0.json").containsEntry("namespaceIds", listOf(nsA))
        assertThat(diagnostics(data)).isEmpty()
        verify(exactly = 0) { creator.createIfAbsent(any(), any()) }
    }

    @Test
    fun `a registry only definition is listed as registry`() {
        registry += recordOf(definitionJson())

        val item = items(catalog.list(org, nsA, "user", false)).single()

        assertThat(item).containsEntry("sources", listOf("REGISTRY")).containsEntry("repoPath", null).containsEntry("namespaceIds", emptyList<String>())
    }

    @Test
    fun `an identical copy in registry and repo is one entry with both provenances`() {
        registry += recordOf(definitionJson())
        file(dirA, definitionJson())

        val item = items(catalog.list(org, nsA, "user", false)).single()

        assertThat(item).containsEntry("sources", listOf("REGISTRY", "REPO")).containsEntry("conflict", false).containsEntry("launchable", true)
    }

    @Test
    fun `different hashes are a conflict, not launchable and refused at launch`() {
        val registered = recordOf(definitionJson(title = "Registry"))
        val fileRecord = recordOf(definitionJson(title = "Repo"))
        registry += registered
        file(dirA, definitionJson(title = "Repo"))

        val item = items(catalog.list(org, nsA, "user", false)).single()

        assertThat(item).containsEntry("conflict", true).containsEntry("launchable", false)
            .containsEntry("blockedReason", "WORKFLOW_DEFINITION_CONFLICT")
            .containsEntry("definitionHash", registered.definitionHash)
            .containsEntry("repoDefinitionHash", fileRecord.definitionHash)
        // unpinned
        assertThat(errorCodeOf { catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", null, null) })
            .isEqualTo("WORKFLOW_DEFINITION_CONFLICT")
        // pinned to the file hash
        assertThat(errorCodeOf { catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", "1.0.0", fileRecord.definitionHash) })
            .isEqualTo("WORKFLOW_DEFINITION_CONFLICT")
        // pinned to the registry hash: the existing registry rules apply (relaunch rule)
        assertThat(catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", "1.0.0", registered.definitionHash)).isNull()
        verify(exactly = 0) { creator.createIfAbsent(any(), any()) }
    }

    @Test
    fun `an archived registry copy with a differing file lists the file alone as not launchable`() {
        val registered = recordOf(definitionJson(title = "Registry"), WorkflowDefinitionStatuses.DEPRECATED)
        val fileRecord = recordOf(definitionJson(title = "Repo"))
        registry += registered
        file(dirA, definitionJson(title = "Repo"))

        val item = items(catalog.list(org, nsA, "user", false)).single()
        assertThat(item).containsEntry("sources", listOf("REPO")).containsEntry("conflict", true)
            .containsEntry("status", "ACTIVE")
            .containsEntry("definitionHash", fileRecord.definitionHash)
            .containsEntry("registryDefinitionHash", registered.definitionHash)
            .containsEntry("repoPath", "factory/workflows/wf-x/1.0.0.json")
            .containsEntry("namespaceIds", listOf(nsA))
            .containsEntry("launchable", false)
            .containsEntry("blockedReason", "WORKFLOW_DEFINITION_VERSION_ARCHIVED")

        val both = items(catalog.list(org, nsA, "user", true))
        assertThat(both).hasSize(2)
        val registryRow = both.single { "REGISTRY" in (it["sources"] as List<*>) }
        assertThat(registryRow).containsEntry("sources", listOf("REGISTRY")).containsEntry("status", "DEPRECATED")
            .containsEntry("conflict", true).containsEntry("repoDefinitionHash", fileRecord.definitionHash)
            .containsEntry("repoPath", null).containsEntry("launchable", false)
            .containsEntry("blockedReason", "WORKFLOW_DEFINITION_DEPRECATED")

        // unpinned and pinned to the file: refused, and the message says the registry copy is archived
        for ((version, hash) in listOf<Pair<String?, String?>>(null to null, "1.0.0" to fileRecord.definitionHash)) {
            assertThatThrownBy { catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", version, hash) }
                .isInstanceOfSatisfying(FactoryException::class.java) {
                    assertThat(it.errorCode).isEqualTo("WORKFLOW_DEFINITION_CONFLICT")
                    assertThat(it.message).contains("archived").contains("new version")
                }
        }
        // pinned to the archived registry copy: left to the start, which refuses it as deprecated
        assertThat(catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", "1.0.0", registered.definitionHash)).isNull()
        verify(exactly = 0) { creator.createIfAbsent(any(), any()) }
    }

    @Test
    fun `the global view lists the file of an archived registry copy with the registry hash and the archived reason`() {
        val registered = recordOf(definitionJson(title = "Registry"), WorkflowDefinitionStatuses.DEPRECATED)
        val fileRecord = recordOf(definitionJson(title = "Repo"))
        registry += registered
        file(dirA, definitionJson(title = "Repo"))

        val item = items(catalog.list(org, null, "user", false)).single()

        assertThat(item).containsEntry("sources", listOf("REPO")).containsEntry("conflict", true)
            .containsEntry("definitionHash", fileRecord.definitionHash)
            .containsEntry("registryDefinitionHash", registered.definitionHash)
            .containsEntry("launchable", false)
            .containsEntry("blockedReason", "WORKFLOW_DEFINITION_VERSION_ARCHIVED")
        verify(exactly = 0) { creator.createIfAbsent(any(), any()) }
    }

    @Test
    fun `an archived registry version is never reactivated by an identical file`() {
        registry += recordOf(definitionJson(), WorkflowDefinitionStatuses.DEPRECATED)
        file(dirA, definitionJson())

        assertThat(items(catalog.list(org, nsA, "user", false))).isEmpty()
        val item = items(catalog.list(org, nsA, "user", true)).single()
        assertThat(item).containsEntry("status", "DEPRECATED").containsEntry("launchable", false)
            .containsEntry("blockedReason", "WORKFLOW_DEFINITION_DEPRECATED")
        val pinned = recordOf(definitionJson())
        assertThat(catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", "1.0.0", pinned.definitionHash)).isNull()
        assertThat(catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", null, null)).isNull()
        verify(exactly = 0) { creator.createIfAbsent(any(), any()) }
    }

    @Test
    fun `an empty allowed list means no restriction and a non empty list without the type is refused`() {
        allowed = emptyList()
        catalog.assertWorkflowTypeAllowed(scope, "anything")

        allowed = listOf("other")
        assertThatThrownBy { catalog.assertWorkflowTypeAllowed(scope, "wf-x") }
            .isInstanceOfSatisfying(FactoryException::class.java) {
                assertThat(it.statusCode).isEqualTo(403)
                assertThat(it.errorCode).isEqualTo("WORKSTREAM_BOUNDARY_VIOLATION")
            }
        catalog.assertWorkflowTypeAllowed(scope, "other")

        file(dirA, definitionJson())
        assertThat(items(catalog.list(org, nsA, "user", false)).single())
            .containsEntry("launchable", false).containsEntry("blockedReason", "WORKSTREAM_BOUNDARY_VIOLATION")
        assertThat(errorCodeOf { catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", null, null) })
            .isEqualTo("WORKSTREAM_BOUNDARY_VIOLATION")
    }

    @Test
    fun `the destination view never shows the files of another namespace`() {
        file(dirB, definitionJson("only-b"), "only-b")

        assertThat(items(catalog.list(org, nsA, "user", false))).isEmpty()
        assertThat(items(catalog.list(org, nsB, "user", false)).single()).containsEntry("workflowType", "only-b")
        assertThat(catalog.prepareLaunch(scope, nsA, "user", "w1", "only-b", null, null)).isNull()
        verify(exactly = 0) { creator.createIfAbsent(any(), any()) }
    }

    @Test
    fun `an inaccessible namespace has no files and one diagnostic while the registry stays listed`() {
        registry += recordOf(definitionJson())
        every { proxy.resolveConfigPath(nsA, any()) } returns null

        val data = catalog.list(org, nsA, "user", false)

        assertThat(items(data).single()).containsEntry("sources", listOf("REGISTRY"))
        assertThat(diagnostics(data).single()).containsEntry("code", "WORKFLOW_REPOSITORY_UNAVAILABLE").containsEntry("namespaceId", nsA)
    }

    @Test
    fun `an AgentOS failure degrades to the registry with a diagnostic`() {
        registry += recordOf(definitionJson())
        every { proxy.fetchNamespaces(any()) } throws IllegalStateException("down")

        val data = catalog.list(org, null, "user", false)

        assertThat(items(data)).hasSize(1)
        assertThat(diagnostics(data).single()).containsEntry("code", "WORKFLOW_REPOSITORY_UNAVAILABLE")
    }

    @Test
    fun `the global view aggregates namespaces and two contents of one identity are two conflicting rows`() {
        file(dirA, definitionJson("wf-a"), "wf-a")
        file(dirA, definitionJson(title = "From A"))
        file(dirB, definitionJson(title = "From B"))

        val rows = items(catalog.list(org, null, "user", false))

        assertThat(rows).hasSize(3)
        val shared = rows.filter { it["workflowType"] == "wf-x" }
        assertThat(shared).hasSize(2)
        assertThat(shared.map { it["conflict"] }).containsOnly(true)
        assertThat(shared.map { it["definitionHash"] }.toSet()).hasSize(2)
        assertThat(rows.single { it["workflowType"] == "wf-a" }).containsEntry("conflict", false)
    }

    @Test
    fun `launching a file only definition materializes the exact content once`() {
        file(dirA, definitionJson())
        val expected = recordOf(definitionJson())

        val pinnedUnpinned = catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", null, null)
        assertThat(pinnedUnpinned).isEqualTo("1.0.0" to expected.definitionHash)
        assertThat(registry.single().definitionHash).isEqualTo(expected.definitionHash)

        // a second launch resolves the registry entry and creates nothing
        assertThat(catalog.prepareLaunch(scope, nsA, "user", "w2", "wf-x", "1.0.0", expected.definitionHash)).isNull()
        verify(exactly = 1) { creator.createIfAbsent(any(), any()) }
    }

    @Test
    fun `a pinned launch of a file only definition checks the hash`() {
        file(dirA, definitionJson())
        val expected = recordOf(definitionJson())

        assertThat(errorCodeOf { catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", "1.0.0", "0".repeat(64)) })
            .isEqualTo("WORKFLOW_DEFINITION_MISMATCH")
        assertThat(catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", "1.0.0", expected.definitionHash))
            .isEqualTo("1.0.0" to expected.definitionHash)
    }

    @Test
    fun `a lost creation race with the same hash is accepted and a different hash is a conflict`() {
        file(dirA, definitionJson())
        val expected = recordOf(definitionJson())
        every { creator.createIfAbsent(orgScope, any()) } answers {
            registry += expected
            false
        }
        assertThat(catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", "1.0.0", expected.definitionHash))
            .isEqualTo("1.0.0" to expected.definitionHash)

        registry.clear()
        every { creator.createIfAbsent(orgScope, any()) } answers {
            registry += recordOf(definitionJson(title = "Someone else"))
            false
        }
        assertThat(errorCodeOf { catalog.prepareLaunch(scope, nsA, "user", "w2", "wf-x", "1.0.0", expected.definitionHash) })
            .isEqualTo("WORKFLOW_DEFINITION_CONFLICT")
    }

    @Test
    fun `an existing instance is a replay and nothing is read or created`() {
        file(dirA, definitionJson())
        every { repository.findInstance(scope, nsA, "w1") } returns mockk<WorkflowInstanceRecord>(relaxed = true)

        assertThat(catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", null, null)).isNull()
        verify(exactly = 0) { creator.createIfAbsent(any(), any()) }
        verify(exactly = 0) { proxy.resolveConfigPath(any(), any()) }
    }

    @Test
    fun `a partial pin is left to the start validation`() {
        file(dirA, definitionJson())
        val expected = recordOf(definitionJson())

        assertThat(catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", "1.0.0", null)).isNull()
        assertThat(catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", null, expected.definitionHash)).isNull()
        verify(exactly = 0) { creator.createIfAbsent(any(), any()) }
        verify(exactly = 0) { proxy.resolveConfigPath(any(), any()) }
    }

    @Test
    fun `two active versions of a type are ambiguous without a pin`() {
        registry += recordOf(definitionJson())
        file(dirA, definitionJson(version = "2.0.0"), version = "2.0.0")

        assertThat(errorCodeOf { catalog.prepareLaunch(scope, nsA, "user", "w1", "wf-x", null, null) })
            .isEqualTo("WORKFLOW_DEFINITION_AMBIGUOUS")
    }

    @Test
    fun `detail resolves the registry entry first then the file`() {
        file(dirA, definitionJson("only-file"), "only-file")
        registry += recordOf(definitionJson())

        assertThat(catalog.get(org, "wf-x", "1.0.0", nsA, "user")).containsEntry("sources", listOf("REGISTRY"))
        assertThat(catalog.get(org, "only-file", "1.0.0", nsA, "user")).containsEntry("sources", listOf("REPO"))
        assertThat(catalog.get(org, "only-file", "1.0.0", null, "user")).containsEntry("sources", listOf("REPO"))
        assertThat(catalog.get(org, "missing", "1.0.0", nsA, "user")).isNull()
    }
}
