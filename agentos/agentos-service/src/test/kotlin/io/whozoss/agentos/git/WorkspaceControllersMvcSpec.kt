package io.whozoss.agentos.git

import com.ninjasquad.springmockk.MockkBean
import com.ninjasquad.springmockk.SpykBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.slot
import io.mockk.verify
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseRepository
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.exception.BadRequestException
import io.whozoss.agentos.exception.ConflictException
import io.whozoss.agentos.exchange.ExchangeStorageService
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.integrationConfig.IntegrationConfigService
import io.whozoss.agentos.namespace.Namespace
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.TestPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.nio.file.Path
import java.util.UUID

/**
 * Real MVC and method-security wiring, with the real workspace resolver and projection.
 * Permission answers and persistence are controlled fixtures: this verifies routing, filtering
 * and JSON contracts, not the Neo4j implementation of permission inheritance.
 *
 * Two rights are never confused: a case's files follow that case's own permission (each case has its own
 * exchange), and the family's worktree follows the permission on the **root** case that owns it.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@TestPropertySource(properties = ["agentos.git.workspaces.enabled=true"])
@Import(EmbeddedNeo4jTestConfiguration::class)
class WorkspaceControllersMvcSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc
    @Autowired lateinit var namespaces: NamespaceService

    @MockkBean(relaxed = true) lateinit var users: UserService
    @MockkBean(relaxed = true) lateinit var permissions: PermissionService
    @MockkBean(relaxed = true) lateinit var cases: CaseRepository
    @MockkBean(relaxed = true) lateinit var caseService: CaseService
    @MockkBean(relaxed = true) lateinit var bindings: CaseResourceBindingService
    @MockkBean(relaxed = true) lateinit var storage: ExchangeStorageService
    @MockkBean(relaxed = true) lateinit var lifecycle: GitWorkspaceLifecycleService
    @MockkBean(relaxed = true) lateinit var diffs: ExchangeGitDiff
    @MockkBean(relaxed = true) lateinit var associations: GitRepositoryAssociationService
    @MockkBean(relaxed = true) lateinit var integrationConfigs: IntegrationConfigService
    @MockkBean(relaxed = true) lateinit var checkoutProvisioner: RepositoryCheckoutProvisioner
    @MockkBean(relaxed = true) lateinit var gitAvailability: GitAvailability
    @SpykBean lateinit var statuses: GitWorkspaceStatusService

    private val user = User(
        metadata = EntityMetadata(id = UUID.randomUUID()),
        externalId = "workspace-reader@example.com",
        email = "workspace-reader@example.com",
        isAdmin = false,
    )

    private fun allow(type: EntityType, id: UUID, action: Action) {
        every { permissions.hasPermission(user.id.toString(), type, id.toString(), action) } returns true
    }

    private fun stubCase(case: Case, binding: CaseResourceBinding? = null) {
        every { cases.findByIds(listOf(case.id), any()) } returns listOf(case)
        every { caseService.findById(case.id) } returns case
        every { storage.caseRoot(case.namespaceId, case.id, case.metadata.created) } returns Path.of("/fixture/exchange/${case.id}")
        every { bindings.findByRootCaseId(case.id) } returns binding
    }

    init {
        beforeTest {
            every { users.getCurrentUser() } returns user
            every { permissions.hasPermission(any(), any(), any(), any()) } returns false
            every { gitAvailability.isAvailable() } returns true
        }

        "the configuration route reports the workspace routes as available" {
            mockMvc
                .perform(get("/api/git-workspaces-configuration"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.enabled").value(true))
        }

        "namespace Git settings do not exist while the GIT plugin is not loaded" {
            val namespaceId = UUID.randomUUID()
            allow(EntityType.NAMESPACE, namespaceId, Action.READ)
            allow(EntityType.NAMESPACE, namespaceId, Action.WRITE)
            every { gitAvailability.isAvailable() } returns false
            val body = """{"repositoryUrl":"https://example.com/repository.git","serviceAuthSettingId":"${UUID.randomUUID()}"}"""

            mockMvc.perform(get("/api/namespaces/$namespaceId/git")).andExpect(status().isNotFound)
            mockMvc.perform(put("/api/namespaces/$namespaceId/git").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isNotFound)
            mockMvc.perform(delete("/api/namespaces/$namespaceId/git")).andExpect(status().isNotFound)
            verify(exactly = 0) { associations.findSettings(namespaceId) }
            verify(exactly = 0) { integrationConfigs.findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE) }
        }

        "a non-Git case returns an unequipped JSON workspace" {
            val case = Case(namespaceId = UUID.randomUUID())
            stubCase(case)
            allow(EntityType.CASE, case.id, Action.READ)

            mockMvc.perform(get("/api/cases/${case.id}/workspace"))
                .andExpect(status().isOk)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.equipped").value(false))
        }

        "a caller without case READ cannot inspect a workspace, nor learn that the case exists" {
            val caseId = UUID.randomUUID()
            mockMvc.perform(get("/api/cases/$caseId/workspace"))
                .andExpect(status().isNotFound)
            verify(exactly = 0) { cases.findByIds(listOf(caseId), any()) }
        }

        "a caller without case READ cannot inspect workspace changes or diff" {
            val caseId = UUID.randomUUID()
            listOf("workspace/changes", "workspace/diff?path=secret.txt").forEach { suffix ->
                mockMvc.perform(get("/api/cases/$caseId/$suffix"))
                    .andExpect(status().isForbidden)
            }
            verify(exactly = 0) { cases.findByIds(listOf(caseId), any()) }
        }

        "a caller without namespace READ cannot inspect Git settings or workspace inventory" {
            val namespaceId = UUID.randomUUID()
            listOf("git", "workspaces").forEach { suffix ->
                mockMvc.perform(get("/api/namespaces/$namespaceId/$suffix"))
                    .andExpect(status().isForbidden)
            }
            verify(exactly = 0) { associations.findSettings(namespaceId) }
            verify(exactly = 0) { bindings.findByParent(namespaceId) }
        }

        "case READ alone cannot refresh or retry a workspace" {
            val caseId = UUID.randomUUID()
            allow(EntityType.CASE, caseId, Action.READ)
            listOf("refresh", "retry").forEach { action ->
                mockMvc.perform(post("/api/cases/$caseId/workspace/$action"))
                    .andExpect(status().isForbidden)
            }
            verify(exactly = 0) { cases.findByIds(listOf(caseId), any()) }
            verify(exactly = 0) { lifecycle.retry(caseId) }
        }

        "namespace READ alone cannot associate or remove its repository" {
            val namespaceId = UUID.randomUUID()
            allow(EntityType.NAMESPACE, namespaceId, Action.READ)
            val body = """{"repositoryUrl":"https://example.com/repository.git","serviceAuthSettingId":"${UUID.randomUUID()}"}"""
            mockMvc.perform(put("/api/namespaces/$namespaceId/git").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden)
            mockMvc.perform(delete("/api/namespaces/$namespaceId/git"))
                .andExpect(status().isForbidden)
            verify(exactly = 0) { integrationConfigs.findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE) }
        }

        "namespace inventory excludes private cases even when their bindings exist" {
            val namespaceId = UUID.randomUUID()
            val visible = Case(namespaceId = namespaceId)
            val hidden = Case(namespaceId = namespaceId)
            val visibleBinding = CaseResourceBinding(rootCaseId = visible.id, namespaceId = namespaceId, integrationConfigId = UUID.randomUUID())
            val hiddenBinding = CaseResourceBinding(rootCaseId = hidden.id, namespaceId = namespaceId, integrationConfigId = UUID.randomUUID())
            stubCase(visible, visibleBinding)
            stubCase(hidden, hiddenBinding)
            every { bindings.findByParent(namespaceId) } returns listOf(visibleBinding, hiddenBinding)
            allow(EntityType.NAMESPACE, namespaceId, Action.READ)
            allow(EntityType.CASE, visible.id, Action.READ)

            mockMvc.perform(get("/api/namespaces/$namespaceId/workspaces"))
                .andExpect(status().isOk)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].rootCaseId").value(visible.id.toString()))
                .andExpect(jsonPath("$[0].status").value("REQUESTED"))
            verify(exactly = 0) { cases.findByIds(listOf(hidden.id), any()) }
        }

        "the changes of a non-Git case report an unequipped workspace" {
            val case = Case(namespaceId = UUID.randomUUID())
            stubCase(case)
            allow(EntityType.CASE, case.id, Action.READ)
            mockMvc.perform(get("/api/cases/${case.id}/workspace/changes"))
                .andExpect(status().isOk)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.equipped").value(false))
        }

        "requesting a diff for a non-Git case returns not found" {
            val case = Case(namespaceId = UUID.randomUUID())
            stubCase(case)
            allow(EntityType.CASE, case.id, Action.READ)
            mockMvc.perform(get("/api/cases/${case.id}/workspace/diff").param("path", "README.md"))
                .andExpect(status().isNotFound)
        }

        "a root case missing from the store leaves the other workspaces of the namespace listed" {
            val namespaceId = UUID.randomUUID()
            val listed = Case(namespaceId = namespaceId)
            val vanishedId = UUID.randomUUID()
            val listedBinding = CaseResourceBinding(rootCaseId = listed.id, namespaceId = namespaceId, integrationConfigId = UUID.randomUUID())
            val vanishedBinding = CaseResourceBinding(rootCaseId = vanishedId, namespaceId = namespaceId, integrationConfigId = UUID.randomUUID())
            stubCase(listed, listedBinding)
            every { cases.findByIds(listOf(vanishedId), any()) } returns emptyList()
            every { bindings.findByParent(namespaceId) } returns listOf(vanishedBinding, listedBinding)
            allow(EntityType.NAMESPACE, namespaceId, Action.READ)
            allow(EntityType.CASE, listed.id, Action.READ)
            allow(EntityType.CASE, vanishedId, Action.READ)

            mockMvc.perform(get("/api/namespaces/$namespaceId/workspaces"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.length()").value(1))
                .andExpect(jsonPath("$[0].rootCaseId").value(listed.id.toString()))
        }

        "a sub-case permission never grants access to its root's worktree, and its files are its own" {
            val root = Case(namespaceId = UUID.randomUUID())
            val child = Case(namespaceId = root.namespaceId, parentCaseId = root.id)
            val binding = CaseResourceBinding(rootCaseId = root.id, namespaceId = root.namespaceId,
                integrationConfigId = UUID.randomUUID(), status = CaseResourceStatus.READY)
            stubCase(root, binding)
            stubCase(child)
            every { storage.listManifest(any(), any()) } returns emptyList()
            allow(EntityType.CASE, child.id, Action.READ)
            allow(EntityType.CASE, child.id, Action.WRITE)
            // The sub-case's files are its own directory, whatever its family looks like: no right on the root is asked.
            mockMvc.perform(get("/api/cases/${child.id}/files/manifest"))
                .andExpect(status().isOk).andExpect(jsonPath("$.capability").value("READ_WRITE"))
            verify { storage.listManifest(Path.of("/fixture/exchange/${child.id}"), any()) }
            verify(exactly = 0) { storage.listManifest(Path.of("/fixture/exchange/${root.id}"), any()) }
            // The worktree belongs to the root: holding the sub-case is not enough to see or drive it.
            mockMvc.perform(get("/api/cases/${child.id}/workspace")).andExpect(status().isNotFound)
            listOf("workspace/changes", "workspace/diff?path=private.txt").forEach { suffix ->
                mockMvc.perform(get("/api/cases/${child.id}/$suffix")).andExpect(status().isForbidden)
            }
            mockMvc.perform(post("/api/cases/${child.id}/workspace/refresh")).andExpect(status().isForbidden)
            mockMvc.perform(post("/api/cases/${child.id}/workspace/retry")).andExpect(status().isForbidden)
            verify(exactly = 0) { lifecycle.retry(any()) }
            verify(exactly = 0) { storage.readContent(Path.of("/fixture/exchange/${root.id}"), any()) }
            verify(exactly = 0) { storage.delete(Path.of("/fixture/exchange/${root.id}"), any()) }
        }

        "holding the root gives the worktree of the family from a sub-case, for reading and for writing" {
            val root = Case(namespaceId = UUID.randomUUID())
            val child = Case(namespaceId = root.namespaceId, parentCaseId = root.id)
            val binding = CaseResourceBinding(rootCaseId = root.id, namespaceId = root.namespaceId,
                integrationConfigId = UUID.randomUUID(), status = CaseResourceStatus.PREPARING)
            stubCase(root, binding)
            stubCase(child)
            allow(EntityType.CASE, child.id, Action.READ)
            allow(EntityType.CASE, root.id, Action.READ)

            mockMvc.perform(get("/api/cases/${child.id}/workspace"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.equipped").value(true))
                .andExpect(jsonPath("$.rootCaseId").value(root.id.toString()))
            mockMvc.perform(get("/api/cases/${child.id}/workspace/changes"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.status").value("PREPARING"))
            // READ on the root is not WRITE: the sub-case's own WRITE does not fill the gap.
            allow(EntityType.CASE, child.id, Action.WRITE)
            mockMvc.perform(post("/api/cases/${child.id}/workspace/refresh")).andExpect(status().isForbidden)
        }

        "a sub-case's exchange capability follows its own permission, not its root's" {
            val root = Case(namespaceId = UUID.randomUUID())
            val child = Case(namespaceId = root.namespaceId, parentCaseId = root.id)
            val binding = CaseResourceBinding(rootCaseId = root.id, namespaceId = root.namespaceId,
                integrationConfigId = UUID.randomUUID(), status = CaseResourceStatus.READY)
            stubCase(root, binding)
            stubCase(child)
            every { storage.listManifest(any(), any()) } returns emptyList()
            allow(EntityType.CASE, child.id, Action.READ)
            mockMvc.perform(get("/api/cases/${child.id}/files/manifest"))
                .andExpect(status().isOk).andExpect(jsonPath("$.capability").value("READ"))
            mockMvc.perform(delete("/api/cases/${child.id}/files").param("path", "private.txt"))
                .andExpect(status().isForbidden)
            allow(EntityType.CASE, child.id, Action.WRITE)
            mockMvc.perform(get("/api/cases/${child.id}/files/manifest"))
                .andExpect(status().isOk).andExpect(jsonPath("$.capability").value("READ_WRITE"))
        }

        "surviving children keep their own files and their family's workspace when their root is soft-deleted" {
            val root = Case(namespaceId = UUID.randomUUID(), metadata = EntityMetadata(removed = true))
            val child = Case(namespaceId = root.namespaceId, parentCaseId = root.id)
            val binding = CaseResourceBinding(rootCaseId = root.id, namespaceId = root.namespaceId,
                integrationConfigId = UUID.randomUUID(), status = CaseResourceStatus.READY)
            stubCase(root, binding)
            stubCase(child)
            every { cases.findByIds(listOf(root.id), false) } returns emptyList()
            every { storage.listManifest(any(), any()) } returns emptyList()
            allow(EntityType.CASE, root.id, Action.READ)
            allow(EntityType.CASE, child.id, Action.READ)
            mockMvc.perform(get("/api/cases/${child.id}/files/manifest")).andExpect(status().isOk)
            // Its files never needed the root, deleted or not.
            verify { storage.listManifest(Path.of("/fixture/exchange/${child.id}"), any()) }
            verify(exactly = 0) { storage.listManifest(Path.of("/fixture/exchange/${root.id}"), any()) }
            // The worktree still resolves through the removed root.
            mockMvc.perform(get("/api/cases/${child.id}/workspace"))
                .andExpect(status().isOk).andExpect(jsonPath("$.equipped").value(true))
            verify { cases.findByIds(listOf(root.id), true) }
        }

        "a writer can explicitly acknowledge setup replay and receives a JSON workspace" {
            val case = Case(namespaceId = UUID.randomUUID())
            stubCase(case)
            allow(EntityType.CASE, case.id, Action.WRITE)
            allow(EntityType.CASE, case.id, Action.READ)
            mockMvc.perform(
                post("/api/cases/${case.id}/workspace/retry")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"acknowledgeSetupReplay":true}"""),
            )
                .andExpect(status().isOk)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.equipped").value(false))
            verify(exactly = 1) { lifecycle.acknowledgeSetup(case.id) }
            verify(exactly = 0) { lifecycle.retry(case.id) }
        }

        "a writer refreshes the family's repository and receives what was observed" {
            val case = Case(namespaceId = UUID.randomUUID())
            val ready = CaseResourceBinding(rootCaseId = case.id, namespaceId = case.namespaceId,
                integrationConfigId = UUID.randomUUID(), status = CaseResourceStatus.READY)
            val observed = ready.copy(
                branchName = "agent-branch",
                summary = GitWorkspaceSummary(branchState = BranchState.PUSHED, prState = PrState.OPEN, prNumber = 42),
            )
            var refreshed = false
            stubCase(case)
            every { bindings.findByRootCaseId(case.id) } answers { if (refreshed) observed else ready }
            every { statuses.refresh(any(), any()) } answers { observed.also { refreshed = true } }
            allow(EntityType.CASE, case.id, Action.WRITE)
            allow(EntityType.CASE, case.id, Action.READ)

            mockMvc.perform(post("/api/cases/${case.id}/workspace/refresh"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.branchName").value("agent-branch"))
                .andExpect(jsonPath("$.git.branchState").value("PUSHED"))
                .andExpect(jsonPath("$.git.prState").value("OPEN"))
                .andExpect(jsonPath("$.git.prNumber").value(42))
            verify(exactly = 1) { statuses.refresh(ready, Path.of("/fixture/exchange/${case.id}/repo")) }
        }

        "a writer can restore the released worktree of a root case and receives the requested workspace" {
            val case = Case(namespaceId = UUID.randomUUID())
            val released = CaseResourceBinding(rootCaseId = case.id, namespaceId = case.namespaceId,
                integrationConfigId = UUID.randomUUID(), status = CaseResourceStatus.RELEASED)
            var restored = false
            stubCase(case, released)
            every { bindings.findByRootCaseId(case.id) } answers {
                if (restored) released.copy(status = CaseResourceStatus.REQUESTED) else released
            }
            every { lifecycle.restore(case.id) } answers {
                restored = true
                released.copy(status = CaseResourceStatus.REQUESTED)
            }
            allow(EntityType.CASE, case.id, Action.WRITE)
            allow(EntityType.CASE, case.id, Action.READ)

            mockMvc.perform(post("/api/cases/${case.id}/workspace/restore"))
                .andExpect(status().isOk)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.equipped").value(true))
                .andExpect(jsonPath("$.status").value("REQUESTED"))
            verify(exactly = 1) { lifecycle.restore(case.id) }
        }

        "restoring a worktree that is not released is a conflict" {
            val case = Case(namespaceId = UUID.randomUUID())
            val ready = CaseResourceBinding(rootCaseId = case.id, namespaceId = case.namespaceId,
                integrationConfigId = UUID.randomUUID(), status = CaseResourceStatus.READY)
            stubCase(case, ready)
            every { lifecycle.restore(case.id) } throws ConflictException("Only a released worktree can be restored")
            allow(EntityType.CASE, case.id, Action.WRITE)
            allow(EntityType.CASE, case.id, Action.READ)

            mockMvc.perform(post("/api/cases/${case.id}/workspace/restore")).andExpect(status().isConflict)
        }

        "case READ alone cannot restore a worktree, and a sub-case never restores its root's" {
            val root = Case(namespaceId = UUID.randomUUID())
            val child = Case(namespaceId = root.namespaceId, parentCaseId = root.id)
            val released = CaseResourceBinding(rootCaseId = root.id, namespaceId = root.namespaceId,
                integrationConfigId = UUID.randomUUID(), status = CaseResourceStatus.RELEASED)
            stubCase(root, released)
            stubCase(child)
            allow(EntityType.CASE, root.id, Action.READ)
            allow(EntityType.CASE, child.id, Action.READ)
            allow(EntityType.CASE, child.id, Action.WRITE)

            mockMvc.perform(post("/api/cases/${root.id}/workspace/restore")).andExpect(status().isForbidden)
            // WRITE on the sub-case alone does not give the right on the root that owns the worktree.
            mockMvc.perform(post("/api/cases/${child.id}/workspace/restore")).andExpect(status().isForbidden)
            verify(exactly = 0) { lifecycle.restore(any()) }
        }

        "even a super-admin cannot associate a missing or removed namespace" {
            every { users.getCurrentUser() } returns user.copy(isAdmin = true)
            val removed = namespaces.create(Namespace(name = "Removed Git namespace"))
            namespaces.delete(removed.id)
            for (namespaceId in listOf(UUID.randomUUID(), removed.id)) {
                allow(EntityType.NAMESPACE, namespaceId, Action.WRITE)
                val body = """{"repositoryUrl":"https://example.com/repository.git","serviceAuthSettingId":"${UUID.randomUUID()}"}"""
                mockMvc.perform(put("/api/namespaces/$namespaceId/git").contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isNotFound)
                verify(exactly = 0) { integrationConfigs.create(match { it.namespaceId == namespaceId }) }
                verify(exactly = 0) { integrationConfigs.update(match { it.namespaceId == namespaceId }) }
                verify(exactly = 0) { checkoutProvisioner.requestPreparation(match { it.namespaceId == namespaceId }) }
            }
        }

        "the Git root and worktrees paths round-trip through PUT then GET, with what they resolve to" {
            val namespace = namespaces.create(Namespace(name = "Git paths namespace"))
            val namespaceId = namespace.id
            allow(EntityType.NAMESPACE, namespaceId, Action.READ)
            allow(EntityType.NAMESPACE, namespaceId, Action.WRITE)
            val saved = slot<IntegrationConfig>()
            every { integrationConfigs.findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE) } returns null
            every { integrationConfigs.unsecuredCreate(capture(saved)) } answers { saved.captured }
            every { associations.findSettings(namespaceId) } returns null
            val authSettingId = UUID.randomUUID()
            val body = """{"repositoryUrl":"https://example.com/repository.git","serviceAuthSettingId":"$authSettingId",
                |"gitRootPath":"  /srv/work/clone ","worktreesPath":"/srv/trees"}""".trimMargin()

            mockMvc.perform(put("/api/namespaces/$namespaceId/git").contentType(MediaType.APPLICATION_JSON).content(body))

            saved.captured.parameters!!.get(GitRepositoryIntegration.PARAM_GIT_ROOT_PATH).asText() shouldBe "/srv/work/clone"
            saved.captured.parameters!!.get(GitRepositoryIntegration.PARAM_WORKTREES_PATH).asText() shouldBe "/srv/trees"

            every { associations.findSettings(namespaceId) } returns GitRepositorySettings(
                configId = UUID.randomUUID(), namespaceId = namespaceId, repositoryUrl = "https://example.com/repository.git",
                mainBranch = "main", serviceAuthSettingId = authSettingId, autoWorktreeForRootCases = true, setupCommand = null,
                gitRootPath = "/srv/work/clone", worktreesPath = "/srv/trees",
            )
            mockMvc.perform(get("/api/namespaces/$namespaceId/git"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.gitRootPath").value("/srv/work/clone"))
                .andExpect(jsonPath("$.worktreesPath").value("/srv/trees"))
                .andExpect(jsonPath("$.resolvedGitRootPath").value("/srv/work/clone"))
                .andExpect(jsonPath("$.resolvedWorktreesPath").value("/srv/trees"))

            // Without an explicit worktrees path the default is reported.
            every { associations.findSettings(namespaceId) } returns GitRepositorySettings(
                configId = UUID.randomUUID(), namespaceId = namespaceId, repositoryUrl = "https://example.com/repository.git",
                mainBranch = "main", serviceAuthSettingId = authSettingId, autoWorktreeForRootCases = false, setupCommand = null,
                gitRootPath = "/srv/work/clone",
            )
            mockMvc.perform(get("/api/namespaces/$namespaceId/git"))
                .andExpect(jsonPath("$.worktreesPath").doesNotExist())
                .andExpect(jsonPath("$.resolvedWorktreesPath").value("/srv/work/clone-worktrees"))
        }

        "an invalid Git root path is answered with a 400 and nothing is stored" {
            val namespace = namespaces.create(Namespace(name = "Git invalid paths namespace"))
            val namespaceId = namespace.id
            allow(EntityType.NAMESPACE, namespaceId, Action.WRITE)
            every { integrationConfigs.findActiveNamespaceSingleton(namespaceId, GitRepositoryIntegration.TYPE) } returns null
            // The rules live in the save policy of the configuration service (see GitWorkspaceLocationValidationSpec);
            // this proves the endpoint turns its refusal into a 400.
            every { integrationConfigs.unsecuredCreate(any()) } throws
                BadRequestException("'gitRootPath' must resolve to an absolute path, got 'some/repo'")
            val body = """{"repositoryUrl":"https://example.com/repository.git","serviceAuthSettingId":"${UUID.randomUUID()}",
                |"gitRootPath":"some/repo"}""".trimMargin()

            mockMvc.perform(put("/api/namespaces/$namespaceId/git").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest)
        }

        "an unassociated namespace returns its explicit JSON state" {
            val namespaceId = UUID.randomUUID()
            allow(EntityType.NAMESPACE, namespaceId, Action.READ)
            every { associations.findSettings(namespaceId) } returns null
            mockMvc.perform(get("/api/namespaces/$namespaceId/git"))
                .andExpect(status().isOk)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.associated").value(false))
        }

        "a PREPARING worktree returns 409 on workspace/diff" {
            val case = Case(namespaceId = UUID.randomUUID())
            val binding = CaseResourceBinding(
                rootCaseId = case.id,
                namespaceId = case.namespaceId,
                integrationConfigId = UUID.randomUUID(),
                status = CaseResourceStatus.PREPARING,
            )
            stubCase(case, binding)
            allow(EntityType.CASE, case.id, Action.READ)

            mockMvc.perform(get("/api/cases/${case.id}/workspace/diff").param("path", "README.md"))
                .andExpect(status().isConflict)
        }

        "a PREPARING worktree returns 200 on workspace/changes with equipped=true and status" {
            val case = Case(namespaceId = UUID.randomUUID())
            val binding = CaseResourceBinding(
                rootCaseId = case.id,
                namespaceId = case.namespaceId,
                integrationConfigId = UUID.randomUUID(),
                status = CaseResourceStatus.PREPARING,
            )
            stubCase(case, binding)
            allow(EntityType.CASE, case.id, Action.READ)

            mockMvc.perform(get("/api/cases/${case.id}/workspace/changes"))
                .andExpect(status().isOk)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.equipped").value(true))
                .andExpect(jsonPath("$.status").value("PREPARING"))
            verify(exactly = 0) { diffs.branch(any()) }
            verify(exactly = 0) { diffs.changes(any()) }
        }

        "refreshing a workspace-less case is a no-op that still returns the unequipped projection" {
            val case = Case(namespaceId = UUID.randomUUID())
            stubCase(case)
            allow(EntityType.CASE, case.id, Action.WRITE)
            allow(EntityType.CASE, case.id, Action.READ)

            mockMvc.perform(post("/api/cases/${case.id}/workspace/refresh"))
                .andExpect(status().isOk)
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.equipped").value(false))
                .andExpect(jsonPath("$.branchName").doesNotExist())
        }
    }
}
