package io.whozoss.agentos.security.declarative

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.user.UserService
import jakarta.servlet.FilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder

/**
 * The management paths of [AgentOsAuthenticationFilter]: `health` and `info` are anonymous and resolve no user; every
 * other path below `/management` reaches the chain for a super-admin only, and is a 404 otherwise.
 */
class ManagementAuthenticationFilterSpec :
    StringSpec({
        val userService = mockk<UserService>()
        val filter = AgentOsAuthenticationFilter(userService)

        var chainReached = false
        val chain = FilterChain { _, _ -> chainReached = true }

        beforeTest {
            SecurityContextHolder.clearContext()
            clearMocks(userService)
            chainReached = false
        }
        afterTest { SecurityContextHolder.clearContext() }

        fun call(path: String): MockHttpServletResponse {
            val request = MockHttpServletRequest("GET", path)
            request.requestURI = path
            return MockHttpServletResponse().also { filter.doFilter(request, it, chain) }
        }

        val restricted =
            listOf(
                "/management",
                "/management/metrics",
                "/management/prometheus",
                "/management/jolokia",
                "/management/jolokia/list",
                "/management/scheduler/all",
                "/management/gitworkspaces",
                "/management/healthy",
                "/management/information",
                "/%6Danagement/metrics",
                "/management/%6Detrics",
                "/Management/metrics",
            )

        "health and info resolve no user and reach the chain" {
            listOf("/management/health", "/management/health/liveness", "/management/info", "/%6Danagement/health").forEach {
                val response = call(it)

                response.status shouldBe 200
                chainReached shouldBe true
                chainReached = false
            }
            verify(exactly = 0) { userService.getCurrentUser() }
        }

        "another management path is a 404 without an identity, and never reaches the chain" {
            every { userService.getCurrentUser() } throws IllegalStateException("no identity")

            restricted.forEach {
                call(it).status shouldBe 404
                chainReached shouldBe false
            }
        }

        "another management path is a 404 for a user who is not a super-admin" {
            every { userService.getCurrentUser() } returns ManagementTestUsers.regularUser

            restricted.forEach {
                call(it).status shouldBe 404
                chainReached shouldBe false
            }
        }

        "another management path reaches the chain for a super-admin" {
            every { userService.getCurrentUser() } returns ManagementTestUsers.superAdmin

            listOf("/management/metrics", "/management/jolokia", "/management").forEach {
                call(it).status shouldBe 200
                chainReached shouldBe true
                chainReached = false
            }
        }

        "a path that only looks like the management one is not restricted" {
            every { userService.getCurrentUser() } throws IllegalStateException("no identity")

            call("/api/management/metrics").status shouldBe 200
            call("/managementx").status shouldBe 200
        }
    })
