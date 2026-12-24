package io.whozoss.agentos.exchange

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.verify
import io.whozoss.agentos.caseFlow.Case
import io.whozoss.agentos.caseFlow.CaseService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.api.exchange.ExchangeDirectoryEntry
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileContent
import io.whozoss.agentos.sdk.api.exchange.ExchangeFileEntry
import io.whozoss.agentos.sdk.api.exchange.ExchangeScope
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.mock.web.MockMultipartFile
import org.springframework.http.MediaType
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.NoSuchFileException
import java.io.IOException
import java.time.Instant
import java.util.UUID

/**
 * MVC-layer test for [ExchangeController].
 *
 * Mirrors [io.whozoss.agentos.security.declarative.MethodSecurityIntegrationSpec]: the
 * permissive `test`-profile [PermissionService] / [UserService] beans are replaced with
 * `@MockkBean(relaxed = true)` so each test drives `hasPermission` per call. That lets us
 * exercise the full security + MVC stack:
 * - server-computed capability (`READ_WRITE` vs `READ`) embedded in every manifest,
 * - `@HideOnAccessDenied` translating a denied READ into 404 (hide existence),
 * - multipart upload wiring,
 * - the storage-error mapping (`FileExistsException` -> 409, missing path -> 404, bad path -> 400).
 *
 * [ExchangeStorageService] and [CaseService] are mocked so the controller is tested in
 * isolation from the filesystem and the graph store.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ExchangeControllerMvcIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var permissionService: PermissionService

    @MockkBean(relaxed = true) lateinit var caseService: CaseService

    @MockkBean(relaxed = true) lateinit var exchangeStorageService: ExchangeStorageService

    private val user = User(
        metadata = EntityMetadata(id = UUID.randomUUID()),
        externalId = "member@example.com",
        email = "member@example.com",
        isAdmin = false,
    )
    private val userId = user.id.toString()

    /** Stub the case lookup so the controller can resolve the namespace root. */
    private fun stubCase(caseId: UUID, namespaceId: UUID = UUID.randomUUID()) {
        every { userService.getCurrentUser() } returns user
        every { caseService.findById(caseId) } returns
            Case(metadata = EntityMetadata(id = caseId), namespaceId = namespaceId)
    }

    private fun entry(path: String, scope: ExchangeScope) = ExchangeFileEntry(
        path = path,
        filename = path.substringAfterLast('/'),
        size = 4L,
        lastModified = Instant.parse("2026-01-01T00:00:00Z"),
        mimeType = "text/plain",
        scope = scope,
        etag = "abc",
    )

    private companion object {
        /** What a macOS browser sends: decomposed accents (`e` + U+0301, `a` + U+0300) and a narrow no-break space (U+202F). */
        const val NFD_SCREENSHOT_NAME =
            "Capture d\u2019e\u0301cran 2026-12-11 a\u0300\u202F14.47.48.png"
        const val CLEANED_SCREENSHOT_NAME = "Capture d'ecran 2026-12-11 a 14.47.48.png"
    }

    init {

        "GET case directory returns a bounded JSON page and the caller capability" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns false
            every { exchangeStorageService.listDirectory(any(), "docs", 0, 500, ExchangeDirectorySort.NAME) } returns
                (listOf(ExchangeDirectoryEntry(path = "docs/report.txt", name = "report.txt", directory = false)) to 700)

            mockMvc.perform(get("/api/cases/$caseId/files/directory").param("path", "docs").param("page", "-5").param("size", "99999"))
                .andExpect(status().isOk)
                .andExpect(header().string("Content-Type", "application/json"))
                .andExpect(jsonPath("$.entries[0].path").value("docs/report.txt"))
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.pageSize").value(500))
                .andExpect(jsonPath("$.hasMore").value(true))
                .andExpect(jsonPath("$.capability").value("READ"))
            verify { exchangeStorageService.listDirectory(any(), "docs", 0, 500, ExchangeDirectorySort.NAME) }
        }

        "GET case directory passes the requested sort to the storage" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { exchangeStorageService.listDirectory(any(), "", 0, 200, ExchangeDirectorySort.MODIFIED) } returns
                (emptyList<ExchangeDirectoryEntry>() to 0)

            mockMvc.perform(get("/api/cases/$caseId/files/directory").param("sort", "MODIFIED"))
                .andExpect(status().isOk)
            verify { exchangeStorageService.listDirectory(any(), "", 0, 200, ExchangeDirectorySort.MODIFIED) }
        }

        "GET namespace directory passes the requested sort to the storage, and defaults to NAME" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } returns true
            every { exchangeStorageService.listDirectory(any(), "", 0, 200, any()) } returns
                (emptyList<ExchangeDirectoryEntry>() to 0)

            mockMvc.perform(get("/api/namespaces/$namespaceId/files/directory").param("sort", "MODIFIED"))
                .andExpect(status().isOk)
            mockMvc.perform(get("/api/namespaces/$namespaceId/files/directory"))
                .andExpect(status().isOk)
            verify(exactly = 1) { exchangeStorageService.listDirectory(any(), "", 0, 200, ExchangeDirectorySort.MODIFIED) }
            verify(exactly = 1) { exchangeStorageService.listDirectory(any(), "", 0, 200, ExchangeDirectorySort.NAME) }
        }

        "GET case directory rejects an unknown sort with 400" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true

            mockMvc.perform(get("/api/cases/$caseId/files/directory").param("sort", "bogus"))
                .andExpect(status().isBadRequest)
        }

        "GET namespace directory returns no content when READ is denied" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } returns false
            mockMvc.perform(get("/api/namespaces/$namespaceId/files/directory"))
                .andExpect(status().isNotFound)
        }

        "GET case directory maps a vanished subdirectory to 404" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { exchangeStorageService.listDirectory(any(), "vanished", 0, 200, any()) } throws NoSuchFileException("vanished")
            mockMvc.perform(get("/api/cases/$caseId/files/directory").param("path", "vanished"))
                .andExpect(status().isNotFound)
        }

        "GET case directory maps storage failures without exposing server paths" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { exchangeStorageService.listDirectory(any(), "docs", 0, 200, any()) } throws IOException("/srv/private/exchange/docs")
            val result = mockMvc.perform(get("/api/cases/$caseId/files/directory").param("path", "docs"))
                .andExpect(status().isBadRequest)
                .andReturn()
            result.resolvedException?.message shouldBe "Invalid file operation"
        }

        // -------------------------------------------------------------------------
        // Case manifest — capability is server-computed and fail-closed
        // -------------------------------------------------------------------------

        "GET case manifest returns files and READ_WRITE capability for a writer" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.listManifest(any(), ExchangeScope.CASE) } returns
                listOf(entry("report.txt", ExchangeScope.CASE))

            mockMvc.perform(get("/api/cases/$caseId/files/manifest"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.capability").value("READ_WRITE"))
                .andExpect(jsonPath("$.files[0].path").value("report.txt"))
                .andExpect(jsonPath("$.files[0].scope").value("CASE"))
        }

        "GET case manifest returns READ capability when caller lacks write" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns false
            every { exchangeStorageService.listManifest(any(), ExchangeScope.CASE) } returns emptyList()

            mockMvc.perform(get("/api/cases/$caseId/files/manifest"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.capability").value("READ"))
        }

        "GET case manifest returns 404 when READ is denied (HideOnAccessDenied)" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns false

            mockMvc.perform(get("/api/cases/$caseId/files/manifest"))
                .andExpect(status().isNotFound)
        }

        // -------------------------------------------------------------------------
        // Case content / download — storage-error mapping (B3 hardening)
        // -------------------------------------------------------------------------

        "GET case content and download hide files when READ is denied" {
            val caseId = UUID.randomUUID()
            val path = "private-${UUID.randomUUID()}.txt"
            val sentinel = "sentinel-${UUID.randomUUID()}"
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns false
            every { exchangeStorageService.readContent(any(), path) } returns
                ExchangeFileContent(content = sentinel, etag = "test", mimeType = "text/plain", size = sentinel.length.toLong())
            every { exchangeStorageService.readBytes(any(), path) } returns (sentinel.toByteArray() to "text/plain")

            for (endpoint in listOf("content", "download")) {
                val response = mockMvc.perform(get("/api/cases/$caseId/files/$endpoint").param("path", path))
                    .andExpect(status().isNotFound)
                    .andReturn().response
                response.contentAsString.contains(sentinel) shouldBe false
                response.contentAsString.contains(path) shouldBe false
                response.getHeader("Content-Disposition") shouldBe null
            }
            verify(exactly = 2) { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) }
            verify(exactly = 0) { exchangeStorageService.readContent(any(), path) }
            verify(exactly = 0) { exchangeStorageService.readBytes(any(), path) }
        }

        "GET case content returns the file content" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { exchangeStorageService.readContent(any(), "report.txt") } returns
                ExchangeFileContent(content = "hello", etag = "abc", mimeType = "text/plain", size = 5L)

            mockMvc.perform(get("/api/cases/$caseId/files/content").param("path", "report.txt"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.content").value("hello"))
        }

        "GET case content returns 404 when the file is missing" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { exchangeStorageService.readContent(any(), "gone.txt") } throws
                NoSuchFileException("gone.txt")

            mockMvc.perform(get("/api/cases/$caseId/files/content").param("path", "gone.txt"))
                .andExpect(status().isNotFound)
        }

        "GET case content returns 400 for a traversal path" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { exchangeStorageService.readContent(any(), "../escape.txt") } throws
                InvalidExchangePathException("Invalid path: path traversal not allowed (../escape.txt)")

            mockMvc.perform(get("/api/cases/$caseId/files/content").param("path", "../escape.txt"))
                .andExpect(status().isBadRequest)
        }

        "GET case content returns 422 when the file exceeds the read size limit" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { exchangeStorageService.readContent(any(), "huge.csv") } throws
                ExchangeFileTooLargeException("File is too large to read")

            mockMvc.perform(get("/api/cases/$caseId/files/content").param("path", "huge.csv"))
                .andExpect(status().isUnprocessableEntity)
        }

        "GET case download streams bytes with a sanitized Content-Disposition filename" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { exchangeStorageService.readBytes(any(), "nested/report.txt") } returns
                ("data".toByteArray() to "text/plain")

            mockMvc.perform(get("/api/cases/$caseId/files/download").param("path", "nested/report.txt"))
                .andExpect(status().isOk)
                // path component stripped — header carries only the leaf name
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"report.txt\""))
        }

        // -------------------------------------------------------------------------
        // Case upload (multipart) — write gate + 409 / 400 mapping
        // -------------------------------------------------------------------------

        "POST case file (multipart) creates and returns the entry" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns true
            every { exchangeStorageService.writeNewIn(any(), "", "report.txt", any(), ExchangeScope.CASE) } returns
                entry("report.txt", ExchangeScope.CASE)

            val file = MockMultipartFile("file", "report.txt", "text/plain", "data".toByteArray())

            mockMvc.perform(multipart("/api/cases/$caseId/files").file(file))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("report.txt"))
                .andExpect(jsonPath("$.scope").value("CASE"))
        }

        "POST case file with ?path= uploads into that folder" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns true
            every { exchangeStorageService.writeNewIn(any(), "docs/sub", "report.txt", any(), ExchangeScope.CASE) } returns
                entry("docs/sub/report.txt", ExchangeScope.CASE)

            val file = MockMultipartFile("file", "report.txt", "text/plain", "data".toByteArray())

            mockMvc.perform(multipart("/api/cases/$caseId/files").file(file).param("path", "docs/sub"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("docs/sub/report.txt"))
            verify { exchangeStorageService.writeNewIn(any(), "docs/sub", "report.txt", any(), ExchangeScope.CASE) }
        }

        "POST case file cleans a name holding a separator before storage" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns true
            every { exchangeStorageService.writeNewIn(any(), "", ".._x.txt", any(), ExchangeScope.CASE) } returns
                entry(".._x.txt", ExchangeScope.CASE)

            val file = MockMultipartFile("file", "../x.txt", "text/plain", "data".toByteArray())

            mockMvc.perform(multipart("/api/cases/$caseId/files").file(file))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.filename").value(".._x.txt"))
            verify { exchangeStorageService.writeNewIn(any(), "", ".._x.txt", any(), ExchangeScope.CASE) }
        }

        "POST case file stores a cleaned ASCII name for a macOS screenshot name" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns true
            every { exchangeStorageService.writeNewIn(any(), "", CLEANED_SCREENSHOT_NAME, any(), ExchangeScope.CASE) } returns
                entry(CLEANED_SCREENSHOT_NAME, ExchangeScope.CASE)

            val file = MockMultipartFile("file", NFD_SCREENSHOT_NAME, "image/png", "data".toByteArray())

            mockMvc.perform(multipart("/api/cases/$caseId/files").file(file))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.filename").value(CLEANED_SCREENSHOT_NAME))
            verify { exchangeStorageService.isUploadAllowed(CLEANED_SCREENSHOT_NAME) }
            verify { exchangeStorageService.writeNewIn(any(), "", CLEANED_SCREENSHOT_NAME, any(), ExchangeScope.CASE) }
        }

        "POST case file returns 409 when the cleaned name collides with an existing file" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns true
            every { exchangeStorageService.writeNewIn(any(), "", CLEANED_SCREENSHOT_NAME, any(), ExchangeScope.CASE) } throws
                FileExistsException("File already exists: $CLEANED_SCREENSHOT_NAME")

            val file = MockMultipartFile("file", NFD_SCREENSHOT_NAME, "image/png", "data".toByteArray())

            mockMvc.perform(multipart("/api/cases/$caseId/files").file(file))
                .andExpect(status().isConflict)
        }

        "POST case file returns 409 when the target already exists" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns true
            every { exchangeStorageService.writeNewIn(any(), "", "report.txt", any(), ExchangeScope.CASE) } throws
                FileExistsException("File already exists: report.txt")

            val file = MockMultipartFile("file", "report.txt", "text/plain", "data".toByteArray())

            mockMvc.perform(multipart("/api/cases/$caseId/files").file(file))
                .andExpect(status().isConflict)
        }

        "POST case file returns 409 without leaking the absolute path on a raw FileAlreadyExistsException" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns true
            // e.g. createDirectories on a parent segment that is an existing file: the raw NIO exception's
            // message is the absolute server path, which must not reach the 409 response.
            val leakyPath = "/srv/exchange/$caseId/report.txt"
            every { exchangeStorageService.writeNewIn(any(), "", "report.txt", any(), ExchangeScope.CASE) } throws
                FileAlreadyExistsException(leakyPath)

            val file = MockMultipartFile("file", "report.txt", "text/plain", "data".toByteArray())

            val result = mockMvc.perform(multipart("/api/cases/$caseId/files").file(file))
                .andExpect(status().isConflict)
                .andReturn()
            // the mapped 409 must carry a generic message, not the raw absolute server path
            // (which server.error.include-message=always would otherwise render into the body).
            result.resolvedException?.message shouldBe "File already exists"
        }

        "POST case file returns 403 when WRITE is denied" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns false

            val file = MockMultipartFile("file", "report.txt", "text/plain", "data".toByteArray())

            // POST is not @HideOnAccessDenied, so a denied write surfaces as 403 (not 404).
            mockMvc.perform(multipart("/api/cases/$caseId/files").file(file))
                .andExpect(status().isForbidden)
        }

        "POST case file returns 400 when the extension is not allowed" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns false

            val file = MockMultipartFile("file", "malware.exe", "application/octet-stream", "data".toByteArray())

            mockMvc.perform(multipart("/api/cases/$caseId/files").file(file))
                .andExpect(status().isBadRequest)
        }

        // -------------------------------------------------------------------------
        // Case delete
        // -------------------------------------------------------------------------

        "DELETE case file returns 403 and does not delete when WRITE is denied" {
            val caseId = UUID.randomUUID()
            val path = "private-${UUID.randomUUID()}.txt"
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns false

            mockMvc.perform(delete("/api/cases/$caseId/files").param("path", path))
                .andExpect(status().isForbidden)
            verify(exactly = 1) { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) }
            verify(exactly = 0) { exchangeStorageService.delete(any(), path) }
        }

        "DELETE case file returns a success body" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.delete(any(), "report.txt") } returns Unit

            mockMvc.perform(delete("/api/cases/$caseId/files").param("path", "report.txt"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.success").value(true))
        }

        "DELETE case file returns 404 when the target is missing" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.delete(any(), "gone.txt") } throws NoSuchFileException("gone.txt")

            mockMvc.perform(delete("/api/cases/$caseId/files").param("path", "gone.txt"))
                .andExpect(status().isNotFound)
        }

        "DELETE case file returns 400 without leaking the absolute path on a raw IOException" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            // deleting a non-empty directory throws DirectoryNotEmptyException, whose message is the
            // absolute server path; it must not reach the 400 body (server.error.include-message=always).
            val leakyPath = "/srv/exchange/$caseId/reports"
            every { exchangeStorageService.delete(any(), "reports") } throws DirectoryNotEmptyException(leakyPath)

            val result = mockMvc.perform(delete("/api/cases/$caseId/files").param("path", "reports"))
                .andExpect(status().isBadRequest)
                .andReturn()
            result.resolvedException?.message shouldBe "Invalid file operation"
        }

        // -------------------------------------------------------------------------
        // Edit content (PUT) — write gate + 409 / 404 mapping
        // -------------------------------------------------------------------------

        "PUT case file content saves the text and returns the new content metadata" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.writeContent(any(), "doc.md", "edited", "abc") } returns
                ExchangeFileContent(content = "edited", etag = "def", mimeType = "text/plain", size = 6L)

            mockMvc.perform(
                put("/api/cases/$caseId/files/content")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"path":"doc.md","content":"edited","etag":"abc"}"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.content").value("edited"))
                .andExpect(jsonPath("$.etag").value("def"))
            verify { exchangeStorageService.writeContent(any(), "doc.md", "edited", "abc") }
        }

        "PUT case file content returns 403 when WRITE is denied" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns false

            mockMvc.perform(
                put("/api/cases/$caseId/files/content")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"path":"doc.md","content":"edited"}"""),
            )
                .andExpect(status().isForbidden)
            verify(exactly = 0) { exchangeStorageService.writeContent(any(), any(), any(), any()) }
        }

        "PUT case file content returns 409 when the file changed since it was opened" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.writeContent(any(), "doc.md", "edited", "stale") } throws
                ExchangeEditConflictException("The file was modified since it was opened")

            val result = mockMvc.perform(
                put("/api/cases/$caseId/files/content")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"path":"doc.md","content":"edited","etag":"stale"}"""),
            )
                .andExpect(status().isConflict)
                .andReturn()
            result.resolvedException?.message shouldBe "The file was modified since it was opened"
        }

        "PUT case file content returns 404 when the file is missing" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.writeContent(any(), "gone.md", "x", null) } throws NoSuchFileException("gone.md")

            mockMvc.perform(
                put("/api/cases/$caseId/files/content")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"path":"gone.md","content":"x"}"""),
            )
                .andExpect(status().isNotFound)
        }

        "PUT case file content returns 422 when the content is too large" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.writeContent(any(), "doc.md", "x", null) } throws
                ExchangeFileTooLargeException("Content is too large to save")

            mockMvc.perform(
                put("/api/cases/$caseId/files/content")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"path":"doc.md","content":"x"}"""),
            )
                .andExpect(status().isUnprocessableEntity)
        }

        "PUT namespace file content saves the text for an admin" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true
            every { exchangeStorageService.writeContent(any(), "shared.md", "edited", null) } returns
                ExchangeFileContent(content = "edited", etag = "def", mimeType = "text/plain", size = 6L)

            mockMvc.perform(
                put("/api/namespaces/$namespaceId/files/content")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"path":"shared.md","content":"edited"}"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.etag").value("def"))
        }

        "PUT namespace file content returns 403 for a namespace member (MAINTAIN denied)" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns false

            mockMvc.perform(
                put("/api/namespaces/$namespaceId/files/content")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"path":"shared.md","content":"edited"}"""),
            )
                .andExpect(status().isForbidden)
        }

        // -------------------------------------------------------------------------
        // Namespace manifest — READ for a member, READ_WRITE for an admin, 404 when denied
        // -------------------------------------------------------------------------

        "GET namespace manifest returns READ capability for a member" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } returns true
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns false
            every { exchangeStorageService.listManifest(any(), ExchangeScope.NAMESPACE) } returns
                listOf(entry("shared.txt", ExchangeScope.NAMESPACE))

            mockMvc.perform(get("/api/namespaces/$namespaceId/files/manifest"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.capability").value("READ"))
                .andExpect(jsonPath("$.files[0].scope").value("NAMESPACE"))
        }

        "GET namespace manifest returns READ_WRITE capability for a namespace admin" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } returns true
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true
            every { exchangeStorageService.listManifest(any(), ExchangeScope.NAMESPACE) } returns emptyList()

            mockMvc.perform(get("/api/namespaces/$namespaceId/files/manifest"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.capability").value("READ_WRITE"))
        }

        "GET namespace manifest returns 404 when READ is denied (HideOnAccessDenied)" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } returns false

            mockMvc.perform(get("/api/namespaces/$namespaceId/files/manifest"))
                .andExpect(status().isNotFound)
        }

        "GET namespace content and download hide files when READ is denied" {
            val namespaceId = UUID.randomUUID()
            val path = "private-${UUID.randomUUID()}.txt"
            val sentinel = "sentinel-${UUID.randomUUID()}"
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } returns false
            every { exchangeStorageService.readContent(any(), path) } returns
                ExchangeFileContent(content = sentinel, etag = "test", mimeType = "text/plain", size = sentinel.length.toLong())
            every { exchangeStorageService.readBytes(any(), path) } returns (sentinel.toByteArray() to "text/plain")

            for (endpoint in listOf("content", "download")) {
                val response = mockMvc.perform(get("/api/namespaces/$namespaceId/files/$endpoint").param("path", path))
                    .andExpect(status().isNotFound)
                    .andReturn().response
                response.contentAsString.contains(sentinel) shouldBe false
                response.contentAsString.contains(path) shouldBe false
                response.getHeader("Content-Disposition") shouldBe null
            }
            verify(exactly = 2) { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.READ) }
            verify(exactly = 0) { exchangeStorageService.readContent(any(), path) }
            verify(exactly = 0) { exchangeStorageService.readBytes(any(), path) }
        }

        "GET namespace download streams bytes" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } returns true
            every { exchangeStorageService.readBytes(any(), "shared.txt") } returns ("data".toByteArray() to "text/plain")

            mockMvc.perform(get("/api/namespaces/$namespaceId/files/download").param("path", "shared.txt"))
                .andExpect(status().isOk)
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"shared.txt\""))
        }

        // -------------------------------------------------------------------------
        // Namespace upload / delete — WRITE (= namespace admin); a member is read-only → 403
        // -------------------------------------------------------------------------

        "POST namespace file (multipart) creates and returns the entry for an admin" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns true
            every { exchangeStorageService.writeNewIn(any(), "", "doc.md", any(), ExchangeScope.NAMESPACE) } returns
                entry("doc.md", ExchangeScope.NAMESPACE)

            val file = MockMultipartFile("file", "doc.md", "text/markdown", "data".toByteArray())

            mockMvc.perform(multipart("/api/namespaces/$namespaceId/files").file(file))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("doc.md"))
                .andExpect(jsonPath("$.scope").value("NAMESPACE"))
        }

        "POST namespace file stores a cleaned ASCII name for a macOS screenshot name" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns true
            every { exchangeStorageService.writeNewIn(any(), "", CLEANED_SCREENSHOT_NAME, any(), ExchangeScope.NAMESPACE) } returns
                entry(CLEANED_SCREENSHOT_NAME, ExchangeScope.NAMESPACE)

            val file = MockMultipartFile("file", NFD_SCREENSHOT_NAME, "image/png", "data".toByteArray())

            mockMvc.perform(multipart("/api/namespaces/$namespaceId/files").file(file))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.filename").value(CLEANED_SCREENSHOT_NAME))
            verify { exchangeStorageService.isUploadAllowed(CLEANED_SCREENSHOT_NAME) }
            verify { exchangeStorageService.writeNewIn(any(), "", CLEANED_SCREENSHOT_NAME, any(), ExchangeScope.NAMESPACE) }
        }

        "POST namespace file returns 403 for a namespace member (MAINTAIN denied)" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns false

            val file = MockMultipartFile("file", "doc.md", "text/markdown", "data".toByteArray())

            mockMvc.perform(multipart("/api/namespaces/$namespaceId/files").file(file))
                .andExpect(status().isForbidden)
        }

        "POST namespace file returns 409 when the target already exists" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns true
            every { exchangeStorageService.writeNewIn(any(), "", "doc.md", any(), ExchangeScope.NAMESPACE) } throws
                FileExistsException("File already exists: doc.md")

            val file = MockMultipartFile("file", "doc.md", "text/markdown", "data".toByteArray())

            mockMvc.perform(multipart("/api/namespaces/$namespaceId/files").file(file))
                .andExpect(status().isConflict)
        }

        "POST namespace file returns 400 when the extension is not allowed" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns false

            val file = MockMultipartFile("file", "malware.exe", "application/octet-stream", "data".toByteArray())

            mockMvc.perform(multipart("/api/namespaces/$namespaceId/files").file(file))
                .andExpect(status().isBadRequest)
        }

        "DELETE namespace file returns a success body for an admin" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true
            every { exchangeStorageService.delete(any(), "shared.md") } returns Unit

            mockMvc.perform(delete("/api/namespaces/$namespaceId/files").param("path", "shared.md"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.success").value(true))
        }

        "DELETE namespace file returns 403 for a namespace member (MAINTAIN denied)" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns false

            mockMvc.perform(delete("/api/namespaces/$namespaceId/files").param("path", "shared.md"))
                .andExpect(status().isForbidden)
        }

        // -------------------------------------------------------------------------
        // File manager: create folder, move / rename, folder summary, delete folder (both scopes)
        // -------------------------------------------------------------------------

        "POST namespace file with ?path= uploads into that folder for an admin" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true
            every { exchangeStorageService.isUploadAllowed(any()) } returns true
            every { exchangeStorageService.writeNewIn(any(), "docs", "doc.md", any(), ExchangeScope.NAMESPACE) } returns
                entry("docs/doc.md", ExchangeScope.NAMESPACE)

            val file = MockMultipartFile("file", "doc.md", "text/markdown", "data".toByteArray())

            mockMvc.perform(multipart("/api/namespaces/$namespaceId/files").file(file).param("path", "docs"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("docs/doc.md"))
        }

        "POST case folder creates the folder and returns its entry" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.createDirectory(any(), "docs/new") } returns
                ExchangeDirectoryEntry(path = "docs/new", name = "new", directory = true)

            mockMvc.perform(
                post("/api/cases/$caseId/folders").contentType(MediaType.APPLICATION_JSON).content("""{"path":"docs/new"}"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("docs/new"))
                .andExpect(jsonPath("$.directory").value(true))
        }

        "POST case folder returns 403 when WRITE is denied" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns false

            mockMvc.perform(
                post("/api/cases/$caseId/folders").contentType(MediaType.APPLICATION_JSON).content("""{"path":"docs/new"}"""),
            )
                .andExpect(status().isForbidden)
            verify(exactly = 0) { exchangeStorageService.createDirectory(any(), any()) }
        }

        "POST case folder maps conflict, missing parent and traversal without leaking the absolute path" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.createDirectory(any(), "dup") } throws FileAlreadyExistsException("/srv/exchange/$caseId/dup")
            every { exchangeStorageService.createDirectory(any(), "no/parent") } throws NoSuchFileException("/srv/exchange/$caseId/no")
            every { exchangeStorageService.createDirectory(any(), "../x") } throws InvalidExchangePathException("Invalid path: path traversal not allowed (../x)")

            val conflict = mockMvc.perform(
                post("/api/cases/$caseId/folders").contentType(MediaType.APPLICATION_JSON).content("""{"path":"dup"}"""),
            ).andExpect(status().isConflict).andReturn()
            conflict.resolvedException?.message shouldBe "File already exists"
            mockMvc.perform(
                post("/api/cases/$caseId/folders").contentType(MediaType.APPLICATION_JSON).content("""{"path":"no/parent"}"""),
            ).andExpect(status().isNotFound)
            mockMvc.perform(
                post("/api/cases/$caseId/folders").contentType(MediaType.APPLICATION_JSON).content("""{"path":"../x"}"""),
            ).andExpect(status().isBadRequest)
        }

        "POST namespace folder creates the folder for an admin and is a 403 for a member" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { exchangeStorageService.createDirectory(any(), "docs") } returns
                ExchangeDirectoryEntry(path = "docs", name = "docs", directory = true)
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true

            mockMvc.perform(
                post("/api/namespaces/$namespaceId/folders").contentType(MediaType.APPLICATION_JSON).content("""{"path":"docs"}"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("docs"))

            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns false
            mockMvc.perform(
                post("/api/namespaces/$namespaceId/folders").contentType(MediaType.APPLICATION_JSON).content("""{"path":"docs"}"""),
            )
                .andExpect(status().isForbidden)
        }

        "POST case move renames and returns the destination entry" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.move(any(), "docs/a.md", "docs/b.md") } returns
                ExchangeDirectoryEntry(path = "docs/b.md", name = "b.md", directory = false)

            mockMvc.perform(
                post("/api/cases/$caseId/files/move")
                    .contentType(MediaType.APPLICATION_JSON)
                    .content("""{"from":"docs/a.md","to":"docs/b.md"}"""),
            )
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("docs/b.md"))
        }

        "POST case move returns 403 without WRITE, 409 on an existing destination, 400 on a protected folder" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            val body = """{"from":"a","to":"b"}"""
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns false
            mockMvc.perform(post("/api/cases/$caseId/files/move").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden)
            verify(exactly = 0) { exchangeStorageService.move(any(), any(), any()) }

            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.move(any(), "a", "b") } throws FileExistsException("An item with this name already exists: b")
            mockMvc.perform(post("/api/cases/$caseId/files/move").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isConflict)

            every { exchangeStorageService.move(any(), "a", "b") } throws
                InvalidExchangePathException("Folder contains protected entries and cannot be moved")
            mockMvc.perform(post("/api/cases/$caseId/files/move").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest)
        }

        "POST namespace move renames for an admin and is a 403 for a member" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            val body = """{"from":"a.md","to":"b.md"}"""
            every { exchangeStorageService.move(any(), "a.md", "b.md") } returns
                ExchangeDirectoryEntry(path = "b.md", name = "b.md", directory = false)
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true
            mockMvc.perform(post("/api/namespaces/$namespaceId/files/move").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("b.md"))

            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns false
            mockMvc.perform(post("/api/namespaces/$namespaceId/files/move").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden)
        }

        "GET case folder summary returns the counts, and 404 when READ is denied" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { exchangeStorageService.folderSummary(any(), "docs") } returns ExchangeFolderSummary("docs", 3, 2)

            mockMvc.perform(get("/api/cases/$caseId/folders/summary").param("path", "docs"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.files").value(3))
                .andExpect(jsonPath("$.directories").value(2))

            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns false
            mockMvc.perform(get("/api/cases/$caseId/folders/summary").param("path", "docs"))
                .andExpect(status().isNotFound)
        }

        "GET namespace folder summary returns the counts, and 404 when READ is denied" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { exchangeStorageService.folderSummary(any(), "docs") } returns ExchangeFolderSummary("docs", 1, 0)
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } returns true
            mockMvc.perform(get("/api/namespaces/$namespaceId/folders/summary").param("path", "docs"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.files").value(1))

            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } returns false
            mockMvc.perform(get("/api/namespaces/$namespaceId/folders/summary").param("path", "docs"))
                .andExpect(status().isNotFound)
        }

        "DELETE case folder returns the deleted count, 403 without WRITE, 404 and 400 mapped" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns false
            mockMvc.perform(delete("/api/cases/$caseId/folders").param("path", "docs"))
                .andExpect(status().isForbidden)
            verify(exactly = 0) { exchangeStorageService.deleteDirectory(any(), any()) }

            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.deleteDirectory(any(), "docs") } returns 5
            mockMvc.perform(delete("/api/cases/$caseId/folders").param("path", "docs"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.success").value(true))
                .andExpect(jsonPath("$.message").value("Deleted 5 items"))

            every { exchangeStorageService.deleteDirectory(any(), "gone") } throws NoSuchFileException("/srv/exchange/gone")
            mockMvc.perform(delete("/api/cases/$caseId/folders").param("path", "gone"))
                .andExpect(status().isNotFound)

            every { exchangeStorageService.deleteDirectory(any(), "repo") } throws
                InvalidExchangePathException("Folder contains protected entries and cannot be deleted")
            mockMvc.perform(delete("/api/cases/$caseId/folders").param("path", "repo"))
                .andExpect(status().isBadRequest)
        }

        "DELETE namespace folder returns the deleted count for an admin and is a 403 for a member" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { exchangeStorageService.deleteDirectory(any(), "docs") } returns 2
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true
            mockMvc.perform(delete("/api/namespaces/$namespaceId/folders").param("path", "docs"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.message").value("Deleted 2 items"))

            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns false
            mockMvc.perform(delete("/api/namespaces/$namespaceId/folders").param("path", "docs"))
                .andExpect(status().isForbidden)
        }

        // -------------------------------------------------------------------------
        // Zip archives: the `archive` parameter of the reads, and the extract routes
        // -------------------------------------------------------------------------

        "GET case directory, content and download route to the archive reads only when archive is given" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { exchangeStorageService.listArchiveDirectory(any(), "docs/a.zip", "sub", 0, 200, ExchangeDirectorySort.NAME) } returns
                (listOf(ExchangeDirectoryEntry(path = "sub/n.md", name = "n.md", directory = false)) to 1)
            every { exchangeStorageService.readArchiveContent(any(), "docs/a.zip", "sub/n.md") } returns
                ExchangeFileContent(content = "inside", etag = "e", mimeType = "text/plain", size = 6L)
            every { exchangeStorageService.readArchiveBytes(any(), "docs/a.zip", "sub/n.md") } returns
                ("inside".toByteArray() to "text/plain")

            mockMvc.perform(get("/api/cases/$caseId/files/directory").param("path", "sub").param("archive", "docs/a.zip"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("sub"))
                .andExpect(jsonPath("$.entries[0].path").value("sub/n.md"))
            mockMvc.perform(get("/api/cases/$caseId/files/content").param("path", "sub/n.md").param("archive", "docs/a.zip"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.content").value("inside"))
            mockMvc.perform(get("/api/cases/$caseId/files/download").param("path", "sub/n.md").param("archive", "docs/a.zip"))
                .andExpect(status().isOk)
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"n.md\""))
            verify(exactly = 0) { exchangeStorageService.listDirectory(any(), any(), any(), any(), any()) }
            verify(exactly = 0) { exchangeStorageService.readContent(any(), any()) }
            verify(exactly = 0) { exchangeStorageService.readBytes(any(), any()) }
        }

        "GET case directory, content and download without archive never reach the archive reads" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true
            every { exchangeStorageService.listDirectory(any(), "", 0, 200, ExchangeDirectorySort.NAME) } returns
                (emptyList<ExchangeDirectoryEntry>() to 0)
            every { exchangeStorageService.readContent(any(), "a.txt") } returns
                ExchangeFileContent(content = "x", etag = "e", mimeType = "text/plain", size = 1L)
            every { exchangeStorageService.readBytes(any(), "a.txt") } returns ("x".toByteArray() to "text/plain")

            mockMvc.perform(get("/api/cases/$caseId/files/directory").param("archive", "  ")).andExpect(status().isOk)
            mockMvc.perform(get("/api/cases/$caseId/files/content").param("path", "a.txt")).andExpect(status().isOk)
            mockMvc.perform(get("/api/cases/$caseId/files/download").param("path", "a.txt")).andExpect(status().isOk)
            verify(exactly = 0) { exchangeStorageService.listArchiveDirectory(any(), any(), any(), any(), any(), any()) }
            verify(exactly = 0) { exchangeStorageService.readArchiveContent(any(), any(), any()) }
            verify(exactly = 0) { exchangeStorageService.readArchiveBytes(any(), any(), any()) }
        }

        "GET namespace directory, content and download route to the archive reads when archive is given" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.READ) } returns true
            every { exchangeStorageService.listArchiveDirectory(any(), "a.zip", "", 0, 200, ExchangeDirectorySort.MODIFIED) } returns
                (emptyList<ExchangeDirectoryEntry>() to 0)
            every { exchangeStorageService.readArchiveContent(any(), "a.zip", "n.md") } returns
                ExchangeFileContent(content = "inside", etag = "e", mimeType = "text/plain", size = 6L)
            every { exchangeStorageService.readArchiveBytes(any(), "a.zip", "n.md") } returns
                ("inside".toByteArray() to "text/plain")

            mockMvc.perform(get("/api/namespaces/$namespaceId/files/directory").param("archive", "a.zip").param("sort", "MODIFIED"))
                .andExpect(status().isOk)
            mockMvc.perform(get("/api/namespaces/$namespaceId/files/content").param("path", "n.md").param("archive", "a.zip"))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.content").value("inside"))
            mockMvc.perform(get("/api/namespaces/$namespaceId/files/download").param("path", "n.md").param("archive", "a.zip"))
                .andExpect(status().isOk)
            verify(exactly = 0) { exchangeStorageService.readContent(any(), any()) }
        }

        "GET with archive maps archive failures: 400 invalid, 404 missing, 422 too large, no server path" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns true

            every { exchangeStorageService.readArchiveContent(any(), "bad.zip", "n.md") } throws
                ExchangeArchiveException("Not a valid zip archive")
            val invalid = mockMvc.perform(get("/api/cases/$caseId/files/content").param("path", "n.md").param("archive", "bad.zip"))
                .andExpect(status().isBadRequest)
                .andReturn()
            invalid.resolvedException?.message shouldBe "Not a valid zip archive"

            every { exchangeStorageService.readArchiveContent(any(), "gone.zip", "n.md") } throws
                NoSuchFileException("/srv/private/exchange/gone.zip")
            val missing = mockMvc.perform(get("/api/cases/$caseId/files/content").param("path", "n.md").param("archive", "gone.zip"))
                .andExpect(status().isNotFound)
                .andReturn()
            missing.resolvedException?.message shouldBe "File not found"

            every { exchangeStorageService.readArchiveBytes(any(), "a.zip", "bomb.bin") } throws
                ExchangeFileTooLargeException("File is too large to read")
            mockMvc.perform(get("/api/cases/$caseId/files/download").param("path", "bomb.bin").param("archive", "a.zip"))
                .andExpect(status().isUnprocessableEntity)

            every { exchangeStorageService.listArchiveDirectory(any(), "a.zip", "n.md", 0, 200, any()) } throws
                java.nio.file.NotDirectoryException("/srv/private/exchange/n.md")
            val notDirectory = mockMvc.perform(get("/api/cases/$caseId/files/directory").param("path", "n.md").param("archive", "a.zip"))
                .andExpect(status().isBadRequest)
                .andReturn()
            notDirectory.resolvedException?.message shouldBe "Not a directory"
        }

        "GET with archive returns 404 when READ is denied" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.READ) } returns false

            mockMvc.perform(get("/api/cases/$caseId/files/directory").param("archive", "a.zip"))
                .andExpect(status().isNotFound)
            mockMvc.perform(get("/api/cases/$caseId/files/content").param("path", "n.md").param("archive", "a.zip"))
                .andExpect(status().isNotFound)
            verify(exactly = 0) { exchangeStorageService.readArchiveContent(any(), any(), any()) }
        }

        "POST case extract returns the created folder, 403 without WRITE" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            val body = """{"path":"docs/report.zip"}"""
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns false
            mockMvc.perform(post("/api/cases/$caseId/files/extract").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden)
            verify(exactly = 0) { exchangeStorageService.extractArchive(any(), any()) }

            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            every { exchangeStorageService.extractArchive(any(), "docs/report.zip") } returns
                ExchangeDirectoryEntry(path = "docs/report", name = "report", directory = true)
            mockMvc.perform(post("/api/cases/$caseId/files/extract").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("docs/report"))
                .andExpect(jsonPath("$.directory").value(true))
        }

        "POST case extract maps 409, 422, 400 and 404 without exposing server paths" {
            val caseId = UUID.randomUUID()
            stubCase(caseId)
            every { permissionService.hasPermission(userId, EntityType.CASE, caseId.toString(), Action.WRITE) } returns true
            val body = """{"path":"a.zip"}"""
            fun extract() = mockMvc.perform(post("/api/cases/$caseId/files/extract").contentType(MediaType.APPLICATION_JSON).content(body))

            every { exchangeStorageService.extractArchive(any(), "a.zip") } throws FileExistsException("A folder named \"a\" already exists")
            extract().andExpect(status().isConflict)

            every { exchangeStorageService.extractArchive(any(), "a.zip") } throws
                ExchangeExtractLimitException("Archive exceeds the extraction limit of 10000 entries")
            extract().andExpect(status().isUnprocessableEntity).andReturn()
                .resolvedException?.message shouldBe "Archive exceeds the extraction limit of 10000 entries"

            every { exchangeStorageService.extractArchive(any(), "a.zip") } throws
                ExchangeArchiveException("Archive contains an unsafe entry name")
            extract().andExpect(status().isBadRequest).andReturn()
                .resolvedException?.message shouldBe "Archive contains an unsafe entry name"

            every { exchangeStorageService.extractArchive(any(), "a.zip") } throws NoSuchFileException("/srv/private/exchange/a.zip")
            extract().andExpect(status().isNotFound).andReturn()
                .resolvedException?.message shouldBe "File not found"
        }

        "POST namespace extract returns the created folder for a maintainer and is a 403 for a member" {
            val namespaceId = UUID.randomUUID()
            every { userService.getCurrentUser() } returns user
            val body = """{"path":"a.zip"}"""
            every { exchangeStorageService.extractArchive(any(), "a.zip") } returns
                ExchangeDirectoryEntry(path = "a", name = "a", directory = true)
            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns true
            mockMvc.perform(post("/api/namespaces/$namespaceId/files/extract").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk)
                .andExpect(jsonPath("$.path").value("a"))

            every { permissionService.hasPermission(userId, EntityType.NAMESPACE, namespaceId.toString(), Action.MAINTAIN) } returns false
            mockMvc.perform(post("/api/namespaces/$namespaceId/files/extract").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden)
        }
    }
}
