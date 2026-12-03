package io.whozoss.agentos.security.declarative

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.chatbridge.ChatBridgePaths
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import jakarta.servlet.FilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import java.util.UUID

/**
 * The paths [AgentOsAuthenticationFilter] resolves a user for, and the ones it does not. The bridge endpoint is exempt,
 * since resolving a user auto-creates one; the exemption is narrow, so its neighbours still resolve theirs.
 */
class ChatBridgeAuthenticationFilterSpec :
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
            call(ChatBridgePaths.EVENTS_PATH)

            verify(exactly = 0) { userService.getCurrentUser() }
            chainReached shouldBe true
        }

        "an identity header on the bridge endpoint changes nothing: no user is resolved" {
            call(ChatBridgePaths.EVENTS_PATH, identityHeader = "intruder@example.com")

            verify(exactly = 0) { userService.getCurrentUser() }
            SecurityContextHolder.getContext().authentication shouldBe null
            chainReached shouldBe true
        }

        "the literal URL of the bridge is exempted, and the URL of the previous vendor-named path is not" {
            call("/api/integrations/chat-bridge/events")
            verify(exactly = 0) { userService.getCurrentUser() }

            call("/api/integrations/lumisdata/events")
            verify(exactly = 1) { userService.getCurrentUser() }
        }

        "everything below the bridge path is exempted, and the path itself" {
            call(ChatBridgePaths.BASE_PATH)
            call("${ChatBridgePaths.BASE_PATH}/")
            call("${ChatBridgePaths.BASE_PATH}/anything/else")

            verify(exactly = 0) { userService.getCurrentUser() }
        }

        "a sibling of the bridge path is not exempted: the prefix is a directory, not a string" {
            call("/api/integrations/chat-bridge-evil/events")
            call("/api/integrations/chat-bridgeX")
            call("/api/integrations")

            verify(exactly = 3) { userService.getCurrentUser() }
        }

        // MVC maps the decoded path, so the filter must compare that one; ChatBridgePathEncodingIntegrationSpec is the
        // real-container twin.
        "the bridge path written with percent-encoded characters is exempted like the plain one" {
            call("/api/integrations/%63hat-bridge/events", identityHeader = "intruder@example.com")
            call("/api/integrations/chat%2Dbridge/events")
            call("/api/%69ntegrations/chat-bridge/events")
            call("/api/integrations/chat-bridge/%65vents")
            call("/%6Danagement/health")

            verify(exactly = 0) { userService.getCurrentUser() }
        }

        "an encoded sibling of the bridge path is still not exempted" {
            call("/api/integrations/%63hat-bridge-evil/events")
            call("/API/integrations/chat-bridge/events")

            verify(exactly = 2) { userService.getCurrentUser() }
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
            authenticationSeenOn(ChatBridgePaths.EVENTS_PATH) shouldBe null
        }
    })
