package io.whozoss.factory.settings.web

import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.factory.error.FactoryExceptionHandler
import io.whozoss.factory.settings.GitHubKeyAssignmentResultDto
import io.whozoss.factory.settings.GitHubKeyDeletionDto
import io.whozoss.factory.settings.GitHubKeyDto
import io.whozoss.factory.settings.GitHubKeyService
import io.whozoss.factory.settings.GitHubKeyWorkstreamDto
import io.whozoss.factory.settings.GitHubKeysOverviewDto
import io.whozoss.factory.settings.InvalidGitHubTokenException
import io.whozoss.factory.web.AuthenticatedUserArgumentResolver
import io.whozoss.factory.web.AuthenticationFilter
import io.whozoss.factory.web.FactoryHttpException
import io.whozoss.factory.web.LocalDevMembershipResolver
import io.whozoss.factory.web.security.IdentityResolver
import io.whozoss.factory.web.security.IdentityResult
import io.whozoss.factory.web.security.LocalIdentityResolver
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.not
import org.junit.jupiter.api.Test
import org.springframework.http.MediaType
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import org.springframework.test.web.servlet.setup.StandaloneMockMvcBuilder

/** HTTP mapping of `/api/factory/admin/github-keys` through the real filter chain, with a stubbed service. */
class GitHubKeyAdminControllerHttpTest {

    private val service = mockk<GitHubKeyService>()
    private val url = "/api/factory/admin/github-keys"
    private val organization = LocalDevMembershipResolver().resolveOrganizationId("alice")
    private val key = GitHubKeyDto(
        keyId = "k1", name = "Whoz", configured = true, maskedToken = "ghp_…6789", status = "connected",
        login = "octocat", message = null, checkedAt = "2026-01-01T00:00:00Z", workstreamIds = listOf("ws1"),
        createdAt = "2026-01-01T00:00:00Z", updatedAt = "2026-01-01T00:00:00Z", updatedBy = "alice",
    )
    private val workstream = GitHubKeyWorkstreamDto("ws1", "WS one", null, "active", "k1")
    private val json = MediaType.APPLICATION_JSON

    private fun buildMvc(identity: IdentityResolver = LocalIdentityResolver { "alice" }) =
        MockMvcBuilders.standaloneSetup(GitHubKeyAdminController(service))
            .setControllerAdvice(FactoryExceptionHandler())
            .setCustomArgumentResolvers(AuthenticatedUserArgumentResolver())
            .addFilters<StandaloneMockMvcBuilder>(AuthenticationFilter(identity, LocalDevMembershipResolver()))
            .build()

    private val mvc = buildMvc()

    @Test
    fun `GET returns the overview in the data envelope without any token`() {
        every { service.overview(organization) } returns GitHubKeysOverviewDto(listOf(key), listOf(workstream))

        mvc.perform(get(url))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.keys[0].name").value("Whoz"))
            .andExpect(jsonPath("$.data.keys[0].configured").value(true))
            .andExpect(jsonPath("$.data.keys[0].maskedToken").value("ghp_…6789"))
            .andExpect(jsonPath("$.data.keys[0].workstreamIds[0]").value("ws1"))
            .andExpect(jsonPath("$.data.workstreams[0].githubKeyId").value("k1"))
            .andExpect(jsonPath("$..token").doesNotExist())
    }

    @Test
    fun `POST creates a key, answers 201 and never echoes the token`() {
        every { service.create(organization, "Whoz", "ghp_secret_value", "alice") } returns key

        mvc.perform(post(url).contentType(json).content("""{"name":"Whoz","token":"ghp_secret_value"}"""))
            .andExpect(status().isCreated)
            .andExpect(jsonPath("$.data.keyId").value("k1"))
            .andExpect(jsonPath("$..token").doesNotExist())
            .andExpect(content().string(not(containsString("ghp_secret_value"))))
        verify(exactly = 1) { service.create(organization, "Whoz", "ghp_secret_value", "alice") }
    }

    @Test
    fun `POST errors keep their status and code`() {
        every { service.create(any(), "", any(), any()) } throws FactoryHttpException(400, "INVALID_GITHUB_KEY_NAME", "bad name")
        every { service.create(any(), "Dup", any(), any()) } throws FactoryHttpException(409, "GITHUB_KEY_NAME_CONFLICT", "taken")
        every { service.create(any(), "Bad", "tok", any()) } throws FactoryHttpException(422, "GITHUB_TOKEN_REJECTED", "rejected")
        every { service.create(any(), "NoToken", null, any()) } throws InvalidGitHubTokenException()

        mvc.perform(post(url).contentType(json).content("""{"name":"","token":"tok"}"""))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error.code").value("INVALID_GITHUB_KEY_NAME"))
        mvc.perform(post(url).contentType(json).content("""{"name":"Dup","token":"tok"}"""))
            .andExpect(status().isConflict).andExpect(jsonPath("$.error.code").value("GITHUB_KEY_NAME_CONFLICT"))
        mvc.perform(post(url).contentType(json).content("""{"name":"Bad","token":"tok"}"""))
            .andExpect(status().isUnprocessableEntity).andExpect(jsonPath("$.error.code").value("GITHUB_TOKEN_REJECTED"))
        mvc.perform(post(url).contentType(json).content("""{"name":"NoToken"}"""))
            .andExpect(status().isBadRequest).andExpect(jsonPath("$.error.code").value("INVALID_VALUE"))
    }

    @Test
    fun `PUT renames and replaces the token for the caller organization`() {
        every { service.update(organization, "k1", "Renamed", "ghp_new", "alice") } returns key.copy(name = "Renamed")
        every { service.update(organization, "missing", any(), any(), any()) } throws
            FactoryHttpException(404, "GITHUB_KEY_NOT_FOUND", "nope")

        mvc.perform(put("$url/k1").contentType(json).content("""{"name":"Renamed","token":"ghp_new"}"""))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.name").value("Renamed"))
            .andExpect(content().string(not(containsString("ghp_new"))))
        mvc.perform(put("$url/missing").contentType(json).content("""{"name":"x"}"""))
            .andExpect(status().isNotFound).andExpect(jsonPath("$.error.code").value("GITHUB_KEY_NOT_FOUND"))
    }

    @Test
    fun `PUT workstreams sets the assignment and passes transfer through`() {
        val result = GitHubKeyAssignmentResultDto(key, listOf(workstream), listOf("ws2"), listOf("ws1"))
        every { service.assign(organization, "k1", listOf("ws1"), true, "alice") } returns result
        every { service.assign(organization, "k1", listOf("ws1"), false, "alice") } throws FactoryHttpException(
            409, "GITHUB_KEY_TRANSFER_REQUIRED", "transfer",
            mapOf("conflicts" to listOf(mapOf("workstreamId" to "ws1", "workstreamName" to "WS one", "currentKeyId" to "k2", "currentKeyName" to "Other"))),
        )
        every { service.assign(organization, "k1", listOf("ghost"), any(), "alice") } throws FactoryHttpException(
            404, "WORKSTREAM_NOT_FOUND", "unknown", mapOf("workstreamIds" to listOf("ghost")),
        )

        mvc.perform(put("$url/k1/workstreams").contentType(json).content("""{"workstreamIds":["ws1"],"transfer":true}"""))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.unassignedWorkstreamIds[0]").value("ws2"))
            .andExpect(jsonPath("$.data.transferredWorkstreamIds[0]").value("ws1"))
            .andExpect(jsonPath("$.data.key.keyId").value("k1"))
        mvc.perform(put("$url/k1/workstreams").contentType(json).content("""{"workstreamIds":["ws1"]}"""))
            .andExpect(status().isConflict)
            .andExpect(jsonPath("$.error.code").value("GITHUB_KEY_TRANSFER_REQUIRED"))
            .andExpect(jsonPath("$.error.details.conflicts[0].currentKeyName").value("Other"))
        mvc.perform(put("$url/k1/workstreams").contentType(json).content("""{"workstreamIds":["ghost"]}"""))
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error.code").value("WORKSTREAM_NOT_FOUND"))
            .andExpect(jsonPath("$.error.details.workstreamIds[0]").value("ghost"))
    }

    @Test
    fun `PUT workstreams passes namespaceIds through and keeps the service refusals`() {
        val namespace = "3f2b8c1e-0d4a-4b6e-9a7c-5e1d2f3a4b5c"
        val result = GitHubKeyAssignmentResultDto(key, listOf(workstream), emptyList(), emptyList())
        every { service.assign(organization, "k1", emptyList(), false, "alice", listOf(namespace)) } returns result
        every { service.assign(organization, "k1", listOf("ws1"), false, "alice", emptyList()) } returns result
        every { service.assign(organization, "k1", emptyList(), false, "alice", listOf("ghost-ns")) } throws FactoryHttpException(
            404, "NAMESPACE_NOT_FOUND", "unknown", mapOf("namespaceIds" to listOf("ghost-ns")),
        )
        every { service.assign(organization, "k1", emptyList(), false, "alice", listOf("down-ns")) } throws
            io.whozoss.factory.proxy.AgentOsUnavailableException("AgentOS is down")

        mvc.perform(put("$url/k1/workstreams").contentType(json).content("""{"workstreamIds":[],"namespaceIds":["$namespace"]}"""))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.key.keyId").value("k1"))
        // Absent or null namespaceIds is the former contract.
        mvc.perform(put("$url/k1/workstreams").contentType(json).content("""{"workstreamIds":["ws1"]}"""))
            .andExpect(status().isOk)
        mvc.perform(put("$url/k1/workstreams").contentType(json).content("""{"workstreamIds":["ws1"],"namespaceIds":null}"""))
            .andExpect(status().isOk)
        mvc.perform(put("$url/k1/workstreams").contentType(json).content("""{"workstreamIds":[],"namespaceIds":["ghost-ns"]}"""))
            .andExpect(status().isNotFound)
            .andExpect(jsonPath("$.error.code").value("NAMESPACE_NOT_FOUND"))
            .andExpect(jsonPath("$.error.details.namespaceIds[0]").value("ghost-ns"))
        mvc.perform(put("$url/k1/workstreams").contentType(json).content("""{"workstreamIds":[],"namespaceIds":["down-ns"]}"""))
            .andExpect(status().isBadGateway)
            .andExpect(jsonPath("$.error.code").value("AGENTOS_UNAVAILABLE"))
    }

    @Test
    fun `PUT workstreams with a malformed body is a 400`() {
        listOf(
            """{}""", """{"workstreamIds":"ws1"}""", """{"workstreamIds":[1]}""", """{"workstreamIds":[],"transfer":"yes"}""",
            """{"workstreamIds":[],"namespaceIds":"ns"}""", """{"workstreamIds":[],"namespaceIds":[1]}""",
            """{"workstreamIds":[],"namespaceIds":{"a":"b"}}""",
        ).forEach { body ->
            mvc.perform(put("$url/k1/workstreams").contentType(json).content(body))
                .andExpect(status().isBadRequest)
                .andExpect(jsonPath("$.error.code").value("BAD_REQUEST"))
        }
    }

    @Test
    fun `DELETE returns the impacted workstreams`() {
        every { service.delete(organization, "k1", "alice") } returns GitHubKeyDeletionDto("k1", listOf("ws1"))
        every { service.delete(organization, "missing", "alice") } throws FactoryHttpException(404, "GITHUB_KEY_NOT_FOUND", "nope")

        mvc.perform(delete("$url/k1"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.deletedKeyId").value("k1"))
            .andExpect(jsonPath("$.data.unassignedWorkstreamIds[0]").value("ws1"))
        mvc.perform(delete("$url/missing")).andExpect(status().isNotFound)
    }

    @Test
    fun `POST test re-verifies the key`() {
        every { service.test(organization, "k1") } returns key.copy(status = "invalid", message = "GitHub rejected this token (HTTP 401).")

        mvc.perform(post("$url/k1/test"))
            .andExpect(status().isOk)
            .andExpect(jsonPath("$.data.status").value("invalid"))
            .andExpect(jsonPath("$..token").doesNotExist())
        verify(exactly = 1) { service.test(organization, "k1") }
    }

    @Test
    fun `a request without identity is refused 401 and never reaches the service`() {
        val anonymous = buildMvc(object : IdentityResolver {
            override fun resolve(request: jakarta.servlet.http.HttpServletRequest) = IdentityResult.Unauthenticated
        })

        anonymous.perform(get(url)).andExpect(status().isUnauthorized)
        anonymous.perform(post(url).contentType(json).content("""{"name":"x","token":"y"}""")).andExpect(status().isUnauthorized)
        anonymous.perform(delete("$url/k1")).andExpect(status().isUnauthorized)
        verify(exactly = 0) { service.overview(any()) }
        verify(exactly = 0) { service.create(any(), any(), any(), any()) }
    }
}
