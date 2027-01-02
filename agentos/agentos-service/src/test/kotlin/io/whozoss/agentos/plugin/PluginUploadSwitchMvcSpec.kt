package io.whozoss.agentos.plugin

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.mockk.every
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.mock.web.MockMultipartFile
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.nio.file.Files
import java.nio.file.Paths
import java.util.UUID

private const val UPLOADED_JAR = "upload-switch-test.jar"

private val superAdmin =
    User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "root@example.com", email = "root@example.com", isAdmin = true)

private fun MockMvc.upload() =
    perform(multipart("/api/plugins/upload").file(MockMultipartFile("file", UPLOADED_JAR, "application/java-archive", "jar content".toByteArray())))

/** `POST /api/plugins/upload` with the shipped default: the upload is off, and the endpoint does not exist. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class PluginUploadDisabledMvcSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var pluginService: PluginService

    init {
        "the upload answers 404 to a super-admin when it is not enabled" {
            every { userService.getCurrentUser() } returns superAdmin

            mockMvc.upload().andExpect(status().isNotFound)
        }
    }
}

/** The same endpoint with `agentos.plugins.upload-enabled=true`: a super-admin uploads a jar. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK, properties = ["agentos.plugins.upload-enabled=true"])
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class PluginUploadEnabledMvcSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @MockkBean(relaxed = true) lateinit var userService: UserService

    @MockkBean(relaxed = true) lateinit var pluginService: PluginService

    init {
        afterSpec {
            // The controller writes to plugins/ relative to the working directory.
            Files.deleteIfExists(Paths.get("plugins", UPLOADED_JAR))
        }

        "the upload answers 201 to a super-admin when it is enabled" {
            every { userService.getCurrentUser() } returns superAdmin

            mockMvc.upload().andExpect(status().isCreated)
        }

        "the upload stays refused to a user who is not a super-admin" {
            every { userService.getCurrentUser() } returns
                User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "alice@example.com", email = "alice@example.com", isAdmin = false)

            mockMvc.upload().andExpect(status().isForbidden)
        }
    }
}
