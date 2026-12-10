package io.whozoss.agentos.exchange

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.mockk.every
import io.mockk.verify
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.project.Project
import io.whozoss.agentos.project.ProjectAccessPolicy
import io.whozoss.agentos.project.ProjectService
import io.whozoss.agentos.sdk.api.exchange.ExchangeDirectoryEntry
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileEntry
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.http.MediaType
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.nio.file.Path
import java.time.Instant
import java.util.UUID

/**
 * MVC-layer test for [ProjectExchangeController], the third file scope (#2121).
 *
 * Same approach as [ExchangeControllerMvcIntegrationSpec]: the permission and access beans are mocked so that each test
 * drives who the caller is, and the storage is mocked so that nothing touches the disk. What is checked is the security
 * and MVC wiring of the project tree:
 * - a caller with no relation on the project gets 404 on every read and write (the project is hidden);
 * - a member (who contributes) reads and writes, and sees `READ_WRITE`;
 * - a guest (who reads but does not contribute) reads, sees `READ`, and gets 403 on every write;
 * - a project that does not exist is a 404, whoever asks.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ProjectExchangeControllerMvcIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var permissionService: PermissionService

    @MockkBean(relaxed = true) lateinit var projectService: ProjectService

    @MockkBean(relaxed = true) lateinit var projectAccessPolicy: ProjectAccessPolicy

    @MockkBean(relaxed = true) lateinit var exchangeStorageService: ExchangeStorageService

    private val user =
        User(
            metadata = EntityMetadata(id = UUID.randomUUID()),
            externalId = "member@example.com",
            email = "member@example.com",
            isAdmin = false,
        )
    private val userId = user.id.toString()
    private val root: Path = Path.of("/tmp/agentos-test-project-root")

    /** A project of a namespace, with the caller who may read it (`READ`), and may or may not contribute. */
    private fun stubProject(
        projectId: UUID,
        reads: Boolean = true,
        contributes: Boolean = true,
    ) {
        val namespaceId = UUID.randomUUID()
        every { userService.getCurrentUser() } returns user
        every { projectService.findById(projectId) } returns
            Project(metadata = EntityMetadata(id = projectId), namespaceId = namespaceId, name = "Alpha", description = null)
        every { exchangeStorageService.projectRoot(namespaceId, projectId) } returns root
        every { permissionService.hasPermission(userId, EntityType.PROJECT, projectId.toString(), Action.READ) } returns reads
        every { projectAccessPolicy.canContribute(user.id, projectId) } returns contributes
    }

    /** No operation that changes the storage was called: a refused write is refused before it touches the disk. */
    private fun verifyNothingWritten() {
        verify(exactly = 0) { exchangeStorageService.writeNew(any(), any(), any(), any()) }
        verify(exactly = 0) { exchangeStorageService.writeNewIn(any(), any(), any(), any(), any()) }
        verify(exactly = 0) { exchangeStorageService.writeContent(any(), any(), any(), any()) }
        verify(exactly = 0) { exchangeStorageService.createDirectory(any(), any()) }
        verify(exactly = 0) { exchangeStorageService.move(any(), any(), any()) }
        verify(exactly = 0) { exchangeStorageService.delete(any(), any()) }
        verify(exactly = 0) { exchangeStorageService.deleteDirectory(any(), any()) }
    }

    private fun entry(path: String) =
        ExchangeFileEntry(
            path = path,
            filename = path.substringAfterLast('/'),
            size = 4L,
            lastModified = Instant.parse("2026-01-01T00:00:00Z"),
            mimeType = "text/plain",
            scope = ExchangeScope.PROJECT,
            etag = "abc",
        )

    init {
        // -------------------------------------------------------------------------
        // Reads
        // -------------------------------------------------------------------------

        "GET project directory lists the files with READ_WRITE for a member who contributes" {
            val projectId = UUID.randomUUID()
            stubProject(projectId)
            every { exchangeStorageService.listDirectory(root, "", 0, 200, ExchangeDirectorySort.NAME) } returns
                (listOf(ExchangeDirectoryEntry(path = "MEMORY.md", name = "MEMORY.md", directory = false)) to 1)

            mockMvc.perform(get("/api/projects/$projectId/files/directory"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.entries[0].path").value("MEMORY.md"))
                .andExpect(jsonPath("$.capability").value("READ_WRITE"))
        }

        "GET project directory shows READ to a guest, who reads the files but does not write them" {
            val projectId = UUID.randomUUID()
            stubProject(projectId, contributes = false)
            every { exchangeStorageService.listDirectory(root, "", 0, 200, any()) } returns
                (emptyList<ExchangeDirectoryEntry>() to 0)

            mockMvc.perform(get("/api/projects/$projectId/files/directory"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.capability").value("READ"))
        }

        "GET project directory passes the requested sort and defaults to NAME" {
            val projectId = UUID.randomUUID()
            stubProject(projectId)
            every { exchangeStorageService.listDirectory(root, "", 0, 200, any()) } returns
                (emptyList<ExchangeDirectoryEntry>() to 0)

            mockMvc.perform(get("/api/projects/$projectId/files/directory").param("sort", "MODIFIED")).andExpect(status().isOk)
            mockMvc.perform(get("/api/projects/$projectId/files/directory")).andExpect(status().isOk)

            verify(exactly = 1) { exchangeStorageService.listDirectory(root, "", 0, 200, ExchangeDirectorySort.MODIFIED) }
            verify(exactly = 1) { exchangeStorageService.listDirectory(root, "", 0, 200, ExchangeDirectorySort.NAME) }
        }

        "GET project manifest returns the files of the project, scoped PROJECT" {
            val projectId = UUID.randomUUID()
            stubProject(projectId)
            every { exchangeStorageService.listManifest(root, ExchangeScope.PROJECT) } returns listOf(entry("MEMORY.md"))

            mockMvc.perform(get("/api/projects/$projectId/files/manifest"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.capability").value("READ_WRITE"))
                .andExpect(jsonPath("$.files[0].scope").value("PROJECT"))
        }

        // -------------------------------------------------------------------------
        // A caller with no relation on the project: hidden, 404 everywhere
        // -------------------------------------------------------------------------

        "every read answers 404 to a caller with no relation on the project, whatever the route" {
            val projectId = UUID.randomUUID()
            stubProject(projectId, reads = false, contributes = false)

            for (route in listOf("files/directory", "files/manifest", "files/content?path=a.md", "files/download?path=a.md")) {
                mockMvc.perform(get("/api/projects/$projectId/$route")).andExpect(status().isNotFound)
            }
            mockMvc.perform(get("/api/projects/$projectId/folders/summary").param("path", "docs")).andExpect(status().isNotFound)
            verify(exactly = 0) { exchangeStorageService.listDirectory(any(), any(), any(), any(), any()) }
        }

        "every write answers 404 to a caller with no relation on the project, and touches nothing" {
            val projectId = UUID.randomUUID()
            stubProject(projectId, reads = false, contributes = false)

            mockMvc.perform(
                multipart("/api/projects/$projectId/files").file(MockMultipartFile("file", "a.md", "text/markdown", "x".toByteArray())),
            ).andExpect(status().isNotFound)
            mockMvc.perform(delete("/api/projects/$projectId/files").param("path", "a.md")).andExpect(status().isNotFound)
            mockMvc.perform(
                post("/api/projects/$projectId/folders").contentType(MediaType.APPLICATION_JSON).content("""{"path":"docs"}"""),
            ).andExpect(status().isNotFound)
            mockMvc.perform(
                post("/api/projects/$projectId/files/move")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"from":"a.md","to":"b.md"}"""),
            ).andExpect(status().isNotFound)
            mockMvc.perform(
                put("/api/projects/$projectId/files/content")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"path":"a.md","content":"x"}"""),
            ).andExpect(status().isNotFound)
            mockMvc.perform(delete("/api/projects/$projectId/folders").param("path", "docs")).andExpect(status().isNotFound)

            verifyNothingWritten()
        }

        // -------------------------------------------------------------------------
        // A guest: reads, never writes (403, the project is not hidden from them)
        // -------------------------------------------------------------------------

        "every write answers 403 to a guest, who reads the project" {
            val projectId = UUID.randomUUID()
            stubProject(projectId, contributes = false)

            mockMvc.perform(
                multipart("/api/projects/$projectId/files").file(MockMultipartFile("file", "a.md", "text/markdown", "x".toByteArray())),
            ).andExpect(status().isForbidden)
            mockMvc.perform(delete("/api/projects/$projectId/files").param("path", "a.md")).andExpect(status().isForbidden)
            mockMvc.perform(
                post("/api/projects/$projectId/folders").contentType(MediaType.APPLICATION_JSON).content("""{"path":"docs"}"""),
            ).andExpect(status().isForbidden)
            mockMvc.perform(
                post("/api/projects/$projectId/files/move")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"from":"a.md","to":"b.md"}"""),
            ).andExpect(status().isForbidden)
            mockMvc.perform(
                put("/api/projects/$projectId/files/content")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"path":"a.md","content":"x"}"""),
            ).andExpect(status().isForbidden)
            mockMvc.perform(delete("/api/projects/$projectId/folders").param("path", "docs")).andExpect(status().isForbidden)

            verifyNothingWritten()
        }

        // -------------------------------------------------------------------------
        // A member who contributes writes
        // -------------------------------------------------------------------------

        "DELETE project file removes it for a member who contributes" {
            val projectId = UUID.randomUUID()
            stubProject(projectId)

            mockMvc.perform(delete("/api/projects/$projectId/files").param("path", "old.md")).andExpect(status().isOk)

            verify { exchangeStorageService.delete(root, "old.md") }
        }

        // -------------------------------------------------------------------------
        // A project that does not exist
        // -------------------------------------------------------------------------

        "an unknown project is a 404 even for a caller who would read it" {
            val projectId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { projectService.findById(projectId) } returns null
            every { permissionService.hasPermission(userId, EntityType.PROJECT, projectId.toString(), Action.READ) } returns true

            mockMvc.perform(get("/api/projects/$projectId/files/directory")).andExpect(status().isNotFound)
        }
    }
}
