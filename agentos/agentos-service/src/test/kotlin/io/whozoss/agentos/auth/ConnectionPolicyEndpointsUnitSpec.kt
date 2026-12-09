package io.whozoss.agentos.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.authSetting.AuthType
import io.whozoss.agentos.authSetting.OAuthRegisteredAuthSetting

/** The service endpoints of a connection policy: one MCP endpoint per service, offered as the services are. */
class ConnectionPolicyEndpointsUnitSpec : StringSpec({
    val auth = "https://accounts.google.com/o/oauth2/v2/auth"
    val token = "https://oauth2.googleapis.com/token"
    val drive = "https://www.googleapis.com/auth/drive.readonly"
    val gmail = "https://www.googleapis.com/auth/gmail.readonly"
    val endpoints = mapOf(
        "DRIVE" to "https://drivemcp.googleapis.com/mcp/v1self",
        "GMAIL" to "https://gmailmcp.googleapis.com/mcp/v1self",
        "PEOPLE" to "https://people.googleapis.com/mcp/v1",
    )
    fun policy(serviceEndpoints: Map<String, String> = endpoints) = ConnectionPolicy(
        allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED), authorizationUrls = setOf(auth), tokenUrls = setOf(token),
        allowedIntegrationTypes = setOf("GOOGLE_WORKSPACE"), resourceOrigins = setOf("https://www.googleapis.com"),
        serviceScopes = mapOf("DRIVE" to setOf(drive), "GMAIL" to setOf(gmail)), providerDomains = setOf("google.com", "googleapis.com"),
        serviceEndpoints = serviceEndpoints)
    fun registry(p: ConnectionPolicy = policy()) = ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("google" to p)))
    fun setting(scopes: String) = OAuthRegisteredAuthSetting(name = "GOOGLE", authorizationUrl = auth, tokenUrl = token, scopes = scopes)

    "the endpoints of the offered services are given, with the auxiliary ones" {
        registry().serviceEndpoints(setting("$drive $gmail")) shouldBe endpoints
    }
    "a service the setting does not request has no endpoint either" {
        registry().serviceEndpoints(setting(drive)) shouldBe mapOf(
            "DRIVE" to "https://drivemcp.googleapis.com/mcp/v1self", "PEOPLE" to "https://people.googleapis.com/mcp/v1")
    }
    "a setting no policy governs has no endpoint" {
        val other = OAuthRegisteredAuthSetting(name = "OTHER", authorizationUrl = "https://idp.example.test/auth",
            tokenUrl = "https://idp.example.test/token", scopes = "read")
        registry().serviceEndpoints(other) shouldBe emptyMap()
    }
    "without endpoints the policy behaves as before" {
        registry(policy(emptyMap())).serviceEndpoints(setting("$drive $gmail")) shouldBe emptyMap()
    }
    "an endpoint off the provider domains, not HTTPS, without a path, with a query or under a bad name fails startup" {
        listOf(
            mapOf("DRIVE" to "https://drivemcp.evil.test/mcp/v1self"),
            mapOf("DRIVE" to "http://drivemcp.googleapis.com/mcp/v1self"),
            mapOf("DRIVE" to "https://drivemcp.googleapis.com/"),
            mapOf("DRIVE" to "https://drivemcp.googleapis.com/mcp/v1self?x=1"),
            mapOf("DRIVE" to "https://user@drivemcp.googleapis.com/mcp/v1self"),
            mapOf("bad name" to "https://drivemcp.googleapis.com/mcp/v1self"),
            mapOf("DRIVE" to "not a url"),
        ).forEach { bad -> shouldThrow<IllegalStateException> { registry(policy(bad)) } }
    }
    "two governing policies give only the endpoints they agree on" {
        val other = policy(mapOf("DRIVE" to "https://drivemcp.googleapis.com/mcp/v1self", "GMAIL" to "https://gmailmcp.googleapis.com/mcp/v1"))
            .copy(providerDomains = emptySet())
        val both = ConnectionPolicyRegistry(ConnectionPolicyProperties(
            policies = mapOf("google" to policy(), "bound" to other), authSettingNames = mapOf("GOOGLE" to setOf("bound"))))
        both.serviceEndpoints(setting("$drive $gmail")) shouldBe mapOf("DRIVE" to "https://drivemcp.googleapis.com/mcp/v1self")
    }
})
