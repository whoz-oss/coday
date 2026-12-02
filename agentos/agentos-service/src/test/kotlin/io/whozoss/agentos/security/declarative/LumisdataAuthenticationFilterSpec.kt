package io.whozoss.agentos.security.declarative

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.lumisdata.LumisdataPaths
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import jakarta.servlet.FilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import java.util.UUID

/**
 * The paths [AgentOsAuthenticationFilter] resolves a user for, and the ones it does not.
 *
 * Resolving the user is not harmless: [UserService.getCurrentUser] auto-creates a user. The Lumisdata bridge endpoint is
 * therefore exempted, so that a request to it (which authenticates the bridge, not a user) never resolves nor creates
 * one, whatever identity header it carries. The exemption is narrow: every other path, the neighbours of the bridge
 * path included, still resolves its user as before.
 */
class LumisdataAuthenticationFilterSpec :
    StringSpec({
        val userService = mockk<UserService>()
        val filter = AgentOsAuthenticationFilter(userService)
        val user = User(metadata = EntityMetadata(id = UUID.randomUUID()), externalId = "alice@example.com", email = "alice@example.com")

        var chainReached = false
        val chain = FilterChain { _, _ -> chainReached = true }

        beforeTest {
            SecurityContextHolder.clearContext()
            clearMocks(userService)
            every { userService.getCurrentUser() } returns user
            chainReached = false
        }
        afterTest { SecurityContextHolder.clearContext() }

        fun call(
            path: String,
            identityHeader: String? = null,
        ) {
            val request = MockHttpServletRequest("POST", path)
            request.requestURI = path
            identityHeader?.let { request.addHeader("X-External-User-Id", it) }
            filter.doFilter(request, MockHttpServletResponse(), chain)
        }

        "a request to the bridge endpoint resolves no user, and still reaches the controller" {
            call(LumisdataPaths.EVENTS_PATH)

            verify(exactly = 0) { userService.getCurrentUser() }
            chainReached shouldBe true
        }

        "an identity header on the bridge endpoint changes nothing: no user is resolved" {
            call(LumisdataPaths.EVENTS_PATH, identityHeader = "intruder@example.com")

            verify(exactly = 0) { userService.getCurrentUser() }
            SecurityContextHolder.getContext().authentication shouldBe null
            chainReached shouldBe true
        }

        "everything below the bridge path is exempted, and the path itself" {
            call(LumisdataPaths.BASE_PATH)
            call("${LumisdataPaths.BASE_PATH}/")
            call("${LumisdataPaths.BASE_PATH}/anything/else")

            verify(exactly = 0) { userService.getCurrentUser() }
        }

        "a sibling of the bridge path is not exempted: the prefix is a directory, not a string" {
            call("/api/integrations/lumisdata-evil/events")
            call("/api/integrations/lumisdataX")
            call("/api/integrations")

            verify(exactly = 3) { userService.getCurrentUser() }
        }

        "another endpoint still resolves its user, as before" {
            call("/api/cases")
            call("/api/users/me", identityHeader = "alice@example.com")

            verify(exactly = 2) { userService.getCurrentUser() }
            chainReached shouldBe true
        }

        "the management endpoints are still exempted" {
            call("/management/health")

            verify(exactly = 0) { userService.getCurrentUser() }
        }

        "another endpoint populates the security context during the chain, the bridge endpoint does not" {
            fun authenticationSeenOn(path: String): Any? {
                var seen: Any? = null
                val request = MockHttpServletRequest("POST", path).also { it.requestURI = path }
                filter.doFilter(request, MockHttpServletResponse(), FilterChain { _, _ -> seen = SecurityContextHolder.getContext().authentication })
                return seen
            }

            (authenticationSeenOn("/api/cases") is AgentOsAuthentication) shouldBe true
            authenticationSeenOn(LumisdataPaths.EVENTS_PATH) shouldBe null
        }
    })
