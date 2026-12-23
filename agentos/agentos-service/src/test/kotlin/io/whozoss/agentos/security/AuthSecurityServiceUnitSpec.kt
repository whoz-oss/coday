package io.whozoss.agentos.security

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import org.springframework.http.HttpStatus
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.server.ResponseStatusException
import java.util.Base64

class AuthSecurityServiceUnitSpec : StringSpec({
    timeout = 5000

    val token = "unit-test-gateway-token-0123456789abcdef"
    val service = AuthSecurityService(SecurityConfigProperties(mode = SecurityMode.AUTH, gatewayToken = token))

    afterEach {
        RequestContextHolder.resetRequestAttributes()
    }

    // A token anyone can forge: no signature at all.
    fun unsignedJwt(claim: String, value: String): String {
        val encoder = Base64.getUrlEncoder().withoutPadding()
        val header = encoder.encodeToString("{\"alg\":\"none\",\"typ\":\"JWT\"}".toByteArray())
        val payload = encoder.encodeToString("{\"$claim\":\"$value\"}".toByteArray())
        return "$header.$payload.anything-here"
    }

    fun setRequest(
        gatewayToken: String? = token,
        block: MockHttpServletRequest.() -> Unit = {},
    ) {
        val req = MockHttpServletRequest().apply {
            gatewayToken?.let { addHeader(AuthSecurityService.GATEWAY_TOKEN_HEADER, it) }
            block()
        }
        RequestContextHolder.setRequestAttributes(ServletRequestAttributes(req))
    }

    fun statusOf(block: () -> Unit): Int? =
        (runCatching(block).exceptionOrNull() as? ResponseStatusException)?.statusCode?.value()

    // -------------------------------------------------------------------------
    // The gateway token is required before any identity header is read
    // -------------------------------------------------------------------------

    "an identity header without the gateway token is refused with 401" {
        setRequest(gatewayToken = null) { addHeader(AuthSecurityService.X_EXTERNAL_USER_ID_HEADER, "admin@example.com") }

        statusOf { service.resolveCurrentIdentity() } shouldBe HttpStatus.UNAUTHORIZED.value()
    }

    "an identity header with a wrong gateway token is refused with 401" {
        listOf("", "wrong", token.dropLast(1), "${token}x").forEach { wrong ->
            setRequest(gatewayToken = wrong) { addHeader(AuthSecurityService.X_FORWARDED_EMAIL_HEADER, "admin@example.com") }

            statusOf { service.resolveCurrentIdentity() } shouldBe HttpStatus.UNAUTHORIZED.value()
        }
    }

    "no configured gateway token trusts nobody" {
        val unconfigured = AuthSecurityService(SecurityConfigProperties(mode = SecurityMode.AUTH, gatewayToken = ""))
        setRequest(gatewayToken = "") { addHeader(AuthSecurityService.X_EXTERNAL_USER_ID_HEADER, "admin@example.com") }

        statusOf { unconfigured.resolveCurrentIdentity() } shouldBe HttpStatus.UNAUTHORIZED.value()
    }

    // -------------------------------------------------------------------------
    // With the gateway token
    // -------------------------------------------------------------------------

    "returns X-External-User-Id when present" {
        setRequest { addHeader(AuthSecurityService.X_EXTERNAL_USER_ID_HEADER, "alice@example.com") }

        service.resolveCurrentIdentity() shouldBe "alice@example.com"
    }

    "prefers X-External-User-Id over x-forwarded-email" {
        setRequest {
            addHeader(AuthSecurityService.X_EXTERNAL_USER_ID_HEADER, "gateway@example.com")
            addHeader(AuthSecurityService.X_FORWARDED_EMAIL_HEADER, "forwarded@example.com")
        }

        service.resolveCurrentIdentity() shouldBe "gateway@example.com"
    }

    "falls back to x-forwarded-email" {
        setRequest { addHeader(AuthSecurityService.X_FORWARDED_EMAIL_HEADER, "carol@example.com") }

        service.resolveCurrentIdentity() shouldBe "carol@example.com"
    }

    "never reads a Cf-Access-Jwt-Assertion nor an Authorization bearer, signed or not" {
        setRequest {
            addHeader("Cf-Access-Jwt-Assertion", unsignedJwt("email", "admin@example.com"))
            addHeader("Authorization", "Bearer ${unsignedJwt("preferred_username", "admin@example.com")}")
        }
        statusOf { service.resolveCurrentIdentity() } shouldBe HttpStatus.UNAUTHORIZED.value()

        setRequest {
            addHeader("Authorization", "Bearer ${unsignedJwt("preferred_username", "admin@example.com")}")
            addHeader(AuthSecurityService.X_FORWARDED_EMAIL_HEADER, "me@example.com")
        }
        service.resolveCurrentIdentity() shouldBe "me@example.com"
    }

    "blank identity headers are no identity" {
        setRequest {
            addHeader(AuthSecurityService.X_EXTERNAL_USER_ID_HEADER, "  ")
            addHeader(AuthSecurityService.X_FORWARDED_EMAIL_HEADER, "")
        }

        statusOf { service.resolveCurrentIdentity() } shouldBe HttpStatus.UNAUTHORIZED.value()
    }

    // -------------------------------------------------------------------------
    // Allowed email domains
    // -------------------------------------------------------------------------

    "an identity outside the allowed email domains is refused with 403" {
        val restricted = AuthSecurityService(
            SecurityConfigProperties(mode = SecurityMode.AUTH, gatewayToken = token, allowedEmailDomains = listOf("@Example.com")),
        )

        setRequest { addHeader(AuthSecurityService.X_EXTERNAL_USER_ID_HEADER, "alice@EXAMPLE.com") }
        restricted.resolveCurrentIdentity() shouldBe "alice@EXAMPLE.com"

        listOf("mallory@evil.test", "alice@example.com.evil.test", "alice@sub.example.com", "example.com", "@example.com").forEach {
            setRequest { addHeader(AuthSecurityService.X_EXTERNAL_USER_ID_HEADER, it) }
            statusOf { restricted.resolveCurrentIdentity() } shouldBe HttpStatus.FORBIDDEN.value()
        }
    }

    // -------------------------------------------------------------------------
    // Provisioning policy
    // -------------------------------------------------------------------------

    "auth mode does not auto-provision by default and never promotes the first user" {
        service.autoProvisionsUsers() shouldBe false
        service.promotesFirstUser() shouldBe false
        AuthSecurityService(SecurityConfigProperties(gatewayToken = token, autoProvisionUsers = true)).autoProvisionsUsers() shouldBe true
    }

    // -------------------------------------------------------------------------
    // Startup checks
    // -------------------------------------------------------------------------

    "local mode refuses to start on a non-loopback address" {
        listOf(null, "", "0.0.0.0", "192.168.1.10", "::").forEach { address ->
            shouldThrow<IllegalStateException> {
                SecurityConfiguration.checkSafe(SecurityConfigProperties(mode = SecurityMode.LOCAL), address)
            }
        }
        listOf("127.0.0.1", "::1", "localhost").forEach { address ->
            SecurityConfiguration.checkSafe(SecurityConfigProperties(mode = SecurityMode.LOCAL), address)
        }
    }

    "auth mode refuses to start without a long enough gateway token" {
        listOf("", "short", "x".repeat(SecurityConfigProperties.MIN_GATEWAY_TOKEN_LENGTH - 1)).forEach { weak ->
            shouldThrow<IllegalStateException> {
                SecurityConfiguration.checkSafe(SecurityConfigProperties(mode = SecurityMode.AUTH, gatewayToken = weak), "0.0.0.0")
            }
        }
        SecurityConfiguration.checkSafe(SecurityConfigProperties(mode = SecurityMode.AUTH, gatewayToken = token), "0.0.0.0")
    }
})
