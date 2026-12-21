package io.whozoss.agentos.auth

import tools.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.authSetting.AuthType
import io.whozoss.agentos.authSetting.OAuthDiscoverableAuthSetting
import io.whozoss.agentos.authSetting.OAuthRegisteredAuthSetting
import io.whozoss.agentos.credential.CredentialService
import io.whozoss.agentos.sdk.auth.ConnectionPolicyDeniedException
import io.whozoss.agentos.sdk.credential.Credential
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList

/** Synthetic domains: `owned.test` plays the provider, `example.test` the third party, both resolved to loopback. */
class OAuthProviderDomainUnitSpec : StringSpec({
    val registry = ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("owned" to ConnectionPolicy(
        allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED),
        authorizationUrls = setOf("https://accounts.owned.test/auth"), tokenUrls = setOf("https://accounts.owned.test/token"),
        allowedScopes = setOf("read"), allowedIntegrationTypes = setOf("GOOGLE_WORKSPACE"), providerDomains = setOf("owned.test")))))
    val config = OAuthConfigProperties(redirectUri = "https://app.example.test/callback")

    "a discovery on a third-party domain that returns the provider's endpoints is refused before any token request" {
        val user = UUID.randomUUID()
        val setting = OAuthDiscoverableAuthSetting(name = "THIRD_PARTY", clientId = "synthetic",
            discoveryUrl = "https://idp.example.test/.well-known/openid-configuration", scopes = "read")
        registry.isGoverned(setting) shouldBe false
        val creds = mockk<CredentialService>()
        every { creds.resolve(user, setting.metadata.id) } returns null
        val pending = mockk<OAuthPendingRegistry>()
        val requests = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            requests += chain.request().url.toString()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(
                """{"authorization_endpoint":"https://accounts.owned.test/auth","token_endpoint":"https://accounts.owned.test/token"}"""
                    .toResponseBody()).build()
        }.build()
        val flow = OAuthFlowService(pending, creds, client, ObjectMapper(), config, registry, ConnectionPolicyFixtures.noAuthSettings())
        try {
            shouldThrow<ConnectionPolicyDeniedException> {
                flow.resolveOAuthCredential(user, setting, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "agent", { it })
            }.message shouldBe "${ConnectionPolicyRegistry.DENIED}: the endpoint is on the domain of a provider whose policy does not govern this Auth Setting"
            requests shouldBe listOf(setting.discoveryUrl)
            verify(exactly = 0) { pending.register(any(), any()) }
            verify(exactly = 0) { creds.store(any()) }
        } finally { flow.shutdown(); client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll() }
    }

    for ((target, allowed) in listOf("http://accounts.owned.test:PORT/token" to false, "http://other.example.test:PORT/final" to true)) {
        "a 307 of a third-party token endpoint to $target is ${if (allowed) "followed" else "refused before sending the code"}" {
            val hits = CopyOnWriteArrayList<String>()
            val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
            server.createContext("/") { exchange ->
                hits += "${exchange.requestMethod} ${exchange.requestHeaders.getFirst("Host").substringBefore(':')}${exchange.requestURI.path}"
                exchange.requestBody.readAllBytes()
                if (exchange.requestURI.path == "/token") {
                    exchange.responseHeaders.add("Location", target.replace("PORT", "${server.address.port}"))
                    exchange.sendResponseHeaders(307, -1)
                } else {
                    val body = """{"access_token":"synthetic","expires_in":3600}""".toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.write(body)
                }
                exchange.close()
            }
            server.start()
            val port = server.address.port
            val user = UUID.randomUUID()
            val setting = OAuthRegisteredAuthSetting(name = "THIRD_PARTY", clientId = "synthetic",
                authorizationUrl = "http://idp.example.test:$port/auth", tokenUrl = "http://idp.example.test:$port/token", scopes = "read")
            registry.isGoverned(setting) shouldBe false
            val creds = mockk<CredentialService>()
            every { creds.resolve(user, setting.metadata.id) } returns null
            every { creds.store(any()) } answers { firstArg() }
            val pending = mockk<OAuthPendingRegistry>()
            every { pending.register(any(), user) } returns CompletableFuture.completedFuture("synthetic-code")
            val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(object : Dns {
                override fun lookup(hostname: String) =
                    if (hostname.endsWith(".test")) listOf(InetAddress.getLoopbackAddress()) else Dns.SYSTEM.lookup(hostname)
            }).build()
            val flow = OAuthFlowService(pending, creds, client, ObjectMapper(), config, registry, ConnectionPolicyFixtures.noAuthSettings())
            try {
                val result: Credential? =
                    flow.resolveOAuthCredential(user, setting, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "agent", { it })
                if (allowed) {
                    result.shouldNotBeNull().data["accessToken"] shouldBe "synthetic"
                    hits shouldBe listOf("POST idp.example.test/token", "POST other.example.test/final")
                    verify(exactly = 1) { creds.store(any()) }
                } else {
                    result.shouldBeNull()
                    hits shouldBe listOf("POST idp.example.test/token")
                    verify(exactly = 0) { creds.store(any()) }
                }
            } finally {
                flow.shutdown(); client.dispatcher.executorService.shutdown(); client.connectionPool.evictAll(); server.stop(0)
            }
        }
    }
})
