package io.whozoss.agentos.security.declarative

import com.ninjasquad.springmockk.MockkBean
import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import java.util.UUID

/** A user of the management endpoints, and who the mocked [UserService] resolves. */
internal object ManagementTestUsers {
    val superAdmin =
        User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "root@example.com", email = "root@example.com", isAdmin = true)
    val regularUser =
        User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "alice@example.com", email = "alice@example.com", isAdmin = false)
}

/**
 * The management endpoints on the main port, with the shipped configuration: `health` and `info` anonymous, every other
 * path for a super-admin only (404 otherwise), and the extended endpoints not exposed.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    // Only the ping contributor and the like: the health of the embedded test database is not what is under test.
    properties = ["management.health.defaults.enabled=false"],
)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ManagementExposureMvcSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @MockkBean(relaxed = true) lateinit var userService: UserService

    private fun anonymous() = every { userService.getCurrentUser() } throws IllegalStateException("no identity")

    private fun signedInAs(user: User) = every { userService.getCurrentUser() } returns user

    init {
        "health answers 200 anonymously" {
            anonymous()

            mockMvc.perform(get("/management/health")).andExpect(status().isOk)
        }

        "metrics answers 404 anonymously" {
            anonymous()

            mockMvc.perform(get("/management/metrics")).andExpect(status().isNotFound)
        }

        "metrics answers 404 to a user who is not a super-admin" {
            signedInAs(ManagementTestUsers.regularUser)

            mockMvc.perform(get("/management/metrics")).andExpect(status().isNotFound)
        }

        "metrics answers 200 to a super-admin" {
            signedInAs(ManagementTestUsers.superAdmin)

            mockMvc.perform(get("/management/metrics")).andExpect(status().isOk)
        }

        "the encoded and upper-case spellings of a restricted path are refused too" {
            anonymous()

            listOf("/%6Danagement/metrics", "/management/%6Detrics").forEach { path ->
                mockMvc.perform(get(path)).andExpect(status().isNotFound)
            }
        }

        "jolokia answers 404 by default, even to a super-admin" {
            signedInAs(ManagementTestUsers.superAdmin)

            mockMvc.perform(get("/management/jolokia")).andExpect(status().isNotFound)
        }

        "the extended endpoints are not listed by default" {
            signedInAs(ManagementTestUsers.superAdmin)

            val links = mockMvc.perform(get("/management")).andExpect(status().isOk).andReturn().response.contentAsString

            links shouldContain "health"
            links shouldContain "metrics"
            listOf("jolokia", "scheduler", "gitworkspaces").forEach { links shouldNotContain it }
        }
    }
}

/** The same endpoints once `agentos.management.extended-exposure` is on: the extended ones exist, and stay behind the super-admin. */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.MOCK,
    properties = ["management.health.defaults.enabled=false", "agentos.management.extended-exposure=true"],
)
@AutoConfigureMockMvc
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ManagementExtendedExposureMvcSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired lateinit var mockMvc: MockMvc

    @MockkBean(relaxed = true) lateinit var userService: UserService

    init {
        "jolokia is exposed with the property" {
            every { userService.getCurrentUser() } returns ManagementTestUsers.superAdmin

            val links = mockMvc.perform(get("/management")).andExpect(status().isOk).andReturn().response.contentAsString

            links shouldContain "jolokia"
        }

        "an exposed extended endpoint still answers 404 anonymously" {
            every { userService.getCurrentUser() } throws IllegalStateException("no identity")

            mockMvc.perform(get("/management/jolokia")).andExpect(status().isNotFound)
            mockMvc.perform(get("/management/metrics")).andExpect(status().isNotFound)
        }

        "health stays anonymous" {
            every { userService.getCurrentUser() } throws IllegalStateException("no identity")

            mockMvc.perform(get("/management/health")).andExpect(status().isOk)
        }
    }
}
