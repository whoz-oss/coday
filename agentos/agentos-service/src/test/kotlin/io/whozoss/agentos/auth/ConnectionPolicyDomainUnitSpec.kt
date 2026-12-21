package io.whozoss.agentos.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import io.whozoss.agentos.authSetting.ApiKeyAuthSetting
import io.whozoss.agentos.authSetting.AuthSetting
import io.whozoss.agentos.authSetting.AuthSettingMergeStrategy
import io.whozoss.agentos.authSetting.AuthType
import io.whozoss.agentos.authSetting.OAuthDiscoverableAuthSetting
import io.whozoss.agentos.authSetting.OAuthMcpDiscoverableAuthSetting
import io.whozoss.agentos.authSetting.OAuthRegisteredAuthSetting
import io.whozoss.agentos.sdk.auth.ConnectionPolicyDeniedException

class ConnectionPolicyDomainUnitSpec : StringSpec({
    val auth = "https://accounts.google.com/o/oauth2/v2/auth"
    val token = "https://oauth2.googleapis.com/token"
    val readonly = "https://www.googleapis.com/auth/drive.readonly"
    fun google(domains: Set<String> = setOf("google.com", "googleapis.com")) = ConnectionPolicy(
        allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED), authorizationUrls = setOf(auth), tokenUrls = setOf(token),
        allowedIntegrationTypes = setOf("GOOGLE_WORKSPACE"), resourceOrigins = setOf("https://www.googleapis.com"),
        serviceScopes = mapOf("DRIVE" to setOf(readonly)), providerDomains = domains)
    val registry = ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("google-workspace" to google())))
    val legit = OAuthRegisteredAuthSetting(name = "ANY_NAME", authorizationUrl = auth, tokenUrl = token, scopes = readonly)
    val legacy = legit.copy(authorizationUrl = "https://accounts.google.com/o/oauth2/auth", tokenUrl = "https://accounts.google.com/o/oauth2/token")
    val atlassian = OAuthRegisteredAuthSetting(name = "ATLASSIAN", authorizationUrl = "https://auth.atlassian.com/authorize",
        tokenUrl = "https://auth.atlassian.com/oauth/token", scopes = "read:jira-work")

    fun refused(setting: AuthSetting) {
        registry.isGoverned(setting) shouldBe true
        registry.policyIds(setting) shouldBe setOf("google-workspace")
        listOf("HTTP_API", "MCP_HTTP", "GOOGLE_WORKSPACE").forEach { type ->
            shouldThrow<ConnectionPolicyDeniedException> { registry.requireIntegration(setting, type) }.message!! shouldStartWith ConnectionPolicyRegistry.DENIED
        }
    }
    fun ungoverned(setting: AuthSetting) {
        registry.isGoverned(setting) shouldBe false
        registry.requireIntegration(setting, "HTTP_API")
    }

    "the legitimate Google setting stays usable by GOOGLE_WORKSPACE only, whatever its name" {
        registry.isGoverned(legit) shouldBe true
        registry.requireIntegration(legit, "GOOGLE_WORKSPACE")
        shouldThrow<ConnectionPolicyDeniedException> { registry.requireIntegration(legit, "HTTP_API") }
    }
    "the legacy Google endpoints are governed by domain, hence refused" { refused(legacy) }
    "the exact v2 endpoints with an extra query parameter are refused" {
        refused(legit.copy(authorizationUrl = "$auth?hl=fr", tokenUrl = "$token?hl=fr"))
    }
    "moving only one endpoint to Google still binds the policy" {
        refused(legit.copy(authorizationUrl = "https://idp.example.test/auth", tokenUrl = "$token?x=1"))
        refused(legit.copy(authorizationUrl = "https://accounts.google.com/o/oauth2/auth", tokenUrl = "https://idp.example.test/token"))
    }
    "an OIDC discovery on Google is refused" {
        refused(OAuthDiscoverableAuthSetting(name = "DISCO", clientId = "synthetic",
            discoveryUrl = "https://accounts.google.com/.well-known/openid-configuration", scopes = readonly))
    }
    "an MCP discoverable resource on a Google domain is refused" {
        refused(OAuthMcpDiscoverableAuthSetting(name = "MCP", resourceUrl = "https://mcp.googleapis.com/mcp", scopes = readonly))
    }
    "host variants are recognized after parsing" {
        listOf(
            "https://ACCOUNTS.GOOGLE.COM/o/oauth2/auth",
            "https://accounts.google.com./o/oauth2/auth",
            "https://x@accounts.google.com/o/oauth2/auth",
            "https://accounts%2Egoogle.com/o/oauth2/auth",
            "https://accounts\u3002google\u3002com/o/oauth2/auth",
            "http://accounts.google.com/o/oauth2/auth",
            "https://accounts.google.com:notaport/o/oauth2/auth",
        ).forEach { variant -> refused(legacy.copy(authorizationUrl = variant, tokenUrl = "https://idp.example.test/token")) }
    }
    "a broad scope on the exact endpoints is still refused" {
        refused(legit.copy(scopes = "https://www.googleapis.com/auth/drive"))
    }
    "other providers and look-alike hosts stay ungoverned in compatibility mode" {
        ungoverned(atlassian)
        ungoverned(legit.copy(authorizationUrl = "https://accounts.google.com.evil.io/auth", tokenUrl = "https://accounts.google.com.evil.io/token"))
        ungoverned(legit.copy(authorizationUrl = "https://evilgoogle.com/auth", tokenUrl = "https://evilgoogle.com/token"))
        ungoverned(legit.copy(authorizationUrl = "https://idp.example.test/auth?next=accounts.google.com", tokenUrl = "https://idp.example.test/token"))
        ungoverned(ApiKeyAuthSetting(name = "KEY", apiKey = "synthetic"))
    }
    "a real endpoint on a provider domain is refused to a setting outside that provider's policy" {
        registry.requireEndpointOwner(legit, token)
        registry.requireEndpointOwner(atlassian, "https://auth.atlassian.com/oauth/token")
        listOf(token, "https://OAUTH2.GOOGLEAPIS.COM./token", auth).forEach { url ->
            shouldThrow<ConnectionPolicyDeniedException> { registry.requireEndpointOwner(atlassian, url) }.reason shouldBe
                "the endpoint is on the domain of a provider whose policy does not govern this Auth Setting"
        }
    }
    "a base governed by domain freezes its endpoints in overlays" {
        shouldThrow<ConnectionPolicyDeniedException> {
            AuthSettingMergeStrategy(registry).merge(legacy, legacy.copy(authorizationUrl = "https://idp.example.test/auth"))
        }
    }
    "invalid provider domains fail closed at startup" {
        listOf("*.google.com", "com", "https://google.com", "google.com/x", "google.com:443", "user@google.com", "", "goo gle.com").forEach { d ->
            shouldThrow<IllegalStateException> { ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("p" to google(setOf(d))))) }
        }
    }
    "provider domains are normalized: case and final dot" {
        ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("p" to google(setOf("Google.COM."))))).isGoverned(legacy) shouldBe true
    }
    "two policies cannot share or nest a provider domain" {
        listOf(setOf("google.com") to setOf("accounts.google.com"), setOf("google.com") to setOf("google.com")).forEach { (a, b) ->
            shouldThrow<IllegalStateException> {
                ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("a" to google(a), "b" to google(b))))
            }
        }
        ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("a" to google(setOf("google.com")), "b" to google(setOf("googleapis.com")))))
    }
})
