package io.whozoss.agentos.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.authSetting.OAuthRegisteredAuthSetting
import io.whozoss.agentos.authSetting.AuthType

class ConnectionPolicyUnitSpec : StringSpec({
    "strict mode denies a missing policy before connection use" {
        val registry = ConnectionPolicyRegistry(ConnectionPolicyProperties(mode = ConnectionPolicyMode.STRICT))
        shouldThrow<IllegalStateException> { registry.requireSetting(OAuthRegisteredAuthSetting(name = "unknown")) }
    }
    "administrator endpoint policy also binds an OAuth alias and denies shadow integration" {
        val policy = ConnectionPolicy(allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED),
            authorizationUrls = setOf("https://auth.example.test/authorize"), tokenUrls = setOf("https://auth.example.test/token"),
            allowedScopes = setOf("read"), allowedIntegrationTypes = setOf("GOOGLE_WORKSPACE"),
            resourceOrigins = setOf("https://api.example.test"))
        val registry = ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("read" to policy)))
        val setting = OAuthRegisteredAuthSetting(name = "alias", authorizationUrl = "https://auth.example.test/authorize",
            tokenUrl = "https://auth.example.test/token", scopes = "read")
        shouldThrow<IllegalStateException> { registry.requireIntegration(setting, "HTTP_API") }
    }
    "a governed overlay cannot widen the lower layer requested scopes" {
        val base = OAuthRegisteredAuthSetting(name = "READ", authorizationUrl = "https://auth.example.test/auth", tokenUrl = "https://auth.example.test/token", scopes = "read")
        val strategy = io.whozoss.agentos.authSetting.AuthSettingMergeStrategy(ConnectionPolicyRegistry(ConnectionPolicyProperties(
            policies = mapOf("read" to ConnectionPolicy(allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED),
                authorizationUrls = setOf(base.authorizationUrl), tokenUrls = setOf(base.tokenUrl), allowedScopes = setOf("read", "write"))),
            authSettingNames = mapOf("READ" to setOf("read")))))
        shouldThrow<IllegalStateException> { strategy.merge(base, base.copy(scopes = "read write")) }
    }
    "unknown policy bindings fail closed at startup" {
        shouldThrow<IllegalStateException> { ConnectionPolicyRegistry(ConnectionPolicyProperties(authSettingNames = mapOf("READ" to setOf("unknown")))) }
    }
    "normalized HTTPS endpoints allow host case and default port but not query redirection" {
        val setting = OAuthRegisteredAuthSetting(name = "READ", authorizationUrl = "https://AUTH.example.test:443/auth", tokenUrl = "https://auth.example.test/token", scopes = "read")
        val registry = ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("read" to ConnectionPolicy(allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED), authorizationUrls = setOf("https://auth.example.test/auth"), tokenUrls = setOf(setting.tokenUrl), allowedScopes = setOf("read"), allowedIntegrationTypes = setOf("HTTP_API"), resourceOrigins = setOf("https://api.example.test"))), authSettingNames = mapOf("READ" to setOf("read"))))
        registry.requireResource(setting, "HTTP_API", "https://api.example.test/items?q=1")
        shouldThrow<IllegalStateException> { registry.requireSetting(setting.copy(tokenUrl = setting.tokenUrl + "?redirect=evil")) }
        shouldThrow<IllegalStateException> { registry.requireResource(setting, "HTTP_API", "https://attacker.example.test/items") }
        shouldThrow<IllegalStateException> { registry.requireSetting(setting.copy(scopes = "read write")) }
    }
    "governed overlays reject endpoint redirect and accept narrowing" {
        val base = OAuthRegisteredAuthSetting(name = "READ", authorizationUrl = "https://auth.example.test/auth", tokenUrl = "https://auth.example.test/token", scopes = "read metadata")
        val registry = ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("read" to ConnectionPolicy(allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED), authorizationUrls = setOf(base.authorizationUrl), tokenUrls = setOf(base.tokenUrl), allowedScopes = setOf("read", "metadata")))))
        val strategy = io.whozoss.agentos.authSetting.AuthSettingMergeStrategy(registry)
        (strategy.merge(base, base.copy(scopes = "read")) as OAuthRegisteredAuthSetting).scopes shouldBe "read"
        shouldThrow<IllegalStateException> { strategy.merge(base, base.copy(tokenUrl = "https://attacker.example.test/token")) }
    }
    "platform policy snapshot cannot be widened through mutated config maps" {
        val names = mutableMapOf("READ" to setOf("unknown"))
        shouldThrow<IllegalStateException> { ConnectionPolicyRegistry(ConnectionPolicyProperties(authSettingNames = names)) }
        val policies = mutableMapOf("read" to ConnectionPolicy(allowedAuthTypes = setOf(AuthType.BEARER_TOKEN), allowedIntegrationTypes = setOf("HTTP_API")))
        names["READ"] = setOf("read")
        val registry = ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = policies, authSettingNames = names))
        policies.clear(); names.clear()
        shouldThrow<IllegalStateException> { registry.requireIntegration(io.whozoss.agentos.authSetting.BearerTokenAuthSetting(name = "READ"), "BASH") }
    }
    "compatibility preserves unbound legacy settings" {
        ConnectionPolicyRegistry().requireSetting(OAuthRegisteredAuthSetting(name = "legacy"))
    }
    "service scopes are declared once: they are part of the allowed scopes and narrowed by the requested scopes" {
        val policy = ConnectionPolicy(allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED),
            authorizationUrls = setOf("https://auth.example.test/auth"), tokenUrls = setOf("https://auth.example.test/token"),
            serviceScopes = mapOf("DRIVE" to setOf("drive.read"), "CALENDAR" to setOf("cal.read")),
            resourceOrigins = setOf("https://api.example.test"))
        val registry = ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("p" to policy)))
        val both = OAuthRegisteredAuthSetting(name = "S", authorizationUrl = "https://auth.example.test/auth",
            tokenUrl = "https://auth.example.test/token", scopes = "drive.read cal.read")
        registry.serviceScopes(both) shouldBe mapOf("DRIVE" to setOf("drive.read"), "CALENDAR" to setOf("cal.read"))
        registry.serviceScopes(both.copy(scopes = "drive.read")) shouldBe mapOf("DRIVE" to setOf("drive.read"))
        registry.resourceOrigins(both) shouldBe setOf("https://api.example.test:443")
        // A scope that no service declares is not allowed at all.
        shouldThrow<IllegalStateException> { registry.requireSetting(both.copy(scopes = "drive.read other")) }
    }
    "in the shipped Google policy, a read-only Auth Setting is offered no write service, and a compose one only its own" {
        val readonly = "https://www.googleapis.com/auth/drive.readonly https://www.googleapis.com/auth/calendar.readonly https://www.googleapis.com/auth/gmail.readonly"
        val google = ConnectionPolicy(allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED),
            authorizationUrls = setOf("https://accounts.google.com/o/oauth2/v2/auth"), tokenUrls = setOf("https://oauth2.googleapis.com/token"),
            allowedIntegrationTypes = setOf("GOOGLE_WORKSPACE"), resourceOrigins = setOf("https://www.googleapis.com"),
            providerDomains = setOf("google.com", "googleapis.com"),
            serviceScopes = mapOf(
                "DRIVE" to setOf("https://www.googleapis.com/auth/drive.readonly"),
                "CALENDAR" to setOf("https://www.googleapis.com/auth/calendar.readonly"),
                "GMAIL" to setOf("https://www.googleapis.com/auth/gmail.readonly"),
                "GMAIL_DRAFTS" to setOf("https://www.googleapis.com/auth/gmail.compose"),
                "CALENDAR_WRITE" to setOf("https://www.googleapis.com/auth/calendar.events"),
            ))
        val registry = ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("google-workspace-readonly" to google)))
        val read = OAuthRegisteredAuthSetting(name = "GOOGLE_WORKSPACE", authorizationUrl = "https://accounts.google.com/o/oauth2/v2/auth",
            tokenUrl = "https://oauth2.googleapis.com/token", scopes = readonly)
        registry.requireIntegration(read, "GOOGLE_WORKSPACE")
        registry.serviceScopes(read).keys shouldBe setOf("DRIVE", "CALENDAR", "GMAIL")
        val compose = read.copy(name = "GOOGLE_COMPOSE", scopes = "https://www.googleapis.com/auth/gmail.compose")
        registry.requireIntegration(compose, "GOOGLE_WORKSPACE")
        registry.serviceScopes(compose).keys shouldBe setOf("GMAIL_DRAFTS")
        // A scope the policy does not list, such as full Gmail access, is still refused.
        shouldThrow<IllegalStateException> { registry.requireSetting(compose.copy(scopes = "https://mail.google.com/")) }
        // A legacy Google endpoint is governed by domain, so a generic HTTP_API on it is refused, whatever its name.
        shouldThrow<IllegalStateException> { registry.requireIntegration(read.copy(
            authorizationUrl = "https://accounts.google.com/o/oauth2/auth", tokenUrl = "https://accounts.google.com/o/oauth2/token"), "HTTP_API") }
    }
    "an ungoverned setting exposes no service and no origin" {
        val setting = OAuthRegisteredAuthSetting(name = "free", scopes = "anything")
        ConnectionPolicyRegistry().serviceScopes(setting) shouldBe emptyMap()
        ConnectionPolicyRegistry().resourceOrigins(setting) shouldBe emptySet()
    }
    "several governing policies intersect their services" {
        fun policy(vararg services: Pair<String, Set<String>>) = ConnectionPolicy(allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED),
            authorizationUrls = setOf("https://auth.example.test/auth"), tokenUrls = setOf("https://auth.example.test/token"),
            serviceScopes = mapOf(*services))
        val registry = ConnectionPolicyRegistry(ConnectionPolicyProperties(
            policies = mapOf("a" to policy("DRIVE" to setOf("drive.read"), "GMAIL" to setOf("mail.read")), "b" to policy("DRIVE" to setOf("drive.read"))),
            authSettingNames = mapOf("S" to setOf("a", "b"))))
        // Every governing policy must allow every requested scope, so the setting asks only for what both allow.
        val setting = OAuthRegisteredAuthSetting(name = "S", authorizationUrl = "https://auth.example.test/auth",
            tokenUrl = "https://auth.example.test/token", scopes = "drive.read")
        registry.serviceScopes(setting) shouldBe mapOf("DRIVE" to setOf("drive.read"))
        // A scope only one of the two policies allows is refused for the setting as a whole.
        shouldThrow<IllegalStateException> { registry.requireSetting(setting.copy(scopes = "drive.read mail.read")) }
    }
    "a malformed service declaration fails closed at startup" {
        listOf(mapOf("bad name" to setOf("x")), mapOf("DRIVE" to emptySet<String>()), mapOf("DRIVE" to setOf("two words"))).forEach { services ->
            shouldThrow<IllegalStateException> {
                ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("p" to ConnectionPolicy(serviceScopes = services))))
            }
        }
    }
})
