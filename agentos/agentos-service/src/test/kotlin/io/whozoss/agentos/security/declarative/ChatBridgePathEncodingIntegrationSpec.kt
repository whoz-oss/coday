package io.whozoss.agentos.security.declarative

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID

/**
 * The bridge exemption of [AgentOsAuthenticationFilter] through a real servlet container. The container hands the
 * filter the raw, percent-encoded URI while MVC maps the decoded path, so an encoded bridge path reaches the
 * controller; a filter that compares the raw URI would auto-create the user of `X-External-User-Id` first. MockMvc does
 * not reproduce this.
 *
 * Auth mode, where the header resolves and creates a user; the control (an ordinary endpoint does create its user)
 * proves the harness reaches the filter.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = [
        "agentos.security.mode=auth",
        "agentos.security.gateway-token=path-test-gateway-token-0123456789abcdef",
        "agentos.security.auto-provision-users=true",
        "agentos.chat-bridge.enabled=true",
        "agentos.chat-bridge.inbound-token=path-test-inbound-token",
        "agentos.chat-bridge.signing-secret=path-test-signing-secret-0123456789abcdef",
        "agentos.chat-bridge.answer-url=http://localhost:9/product/answers",
    ],
)
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class ChatBridgePathEncodingIntegrationSpec : StringSpec() {
    private companion object {
        const val GATEWAY_TOKEN = "path-test-gateway-token-0123456789abcdef"
    }

    override fun extensions() = listOf(SpringExtension)

    @LocalServerPort var port: Int = 0

    @Autowired lateinit var userService: UserService

    private val client = HttpClient.newHttpClient()

    /** A request with the raw path as written, an identity header and no bridge credentials. */
    private fun post(
        rawPath: String,
        probe: String,
    ): Int =
        client
            .send(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port$rawPath"))
                    .header("X-External-User-Id", probe)
                    .header("X-Gateway-Token", GATEWAY_TOKEN)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{}"))
                    .build(),
                HttpResponse.BodyHandlers.discarding(),
            ).statusCode()

    private fun probeId() = "probe-${UUID.randomUUID().toString().take(8)}@example.com"

    init {
        "control: an ordinary endpoint called with an identity header creates its user, so the harness reaches the filter" {
            val probe = probeId()
            val status =
                client
                    .send(
                        HttpRequest
                            .newBuilder(URI.create("http://localhost:$port/api/users/me"))
                            .header("X-External-User-Id", probe)
                            .header("X-Gateway-Token", GATEWAY_TOKEN)
                            .GET()
                            .build(),
                        HttpResponse.BodyHandlers.discarding(),
                    ).statusCode()

            status shouldBe 200
            (userService.findByExternalId(probe) != null) shouldBe true
        }

        "the exact path answers 401 and creates no user" {
            val probe = probeId()

            post("/api/integrations/chat-bridge/events", probe) shouldBe 401
            userService.findByExternalId(probe) shouldBe null
        }

        // Encoded in a way the container decodes before MVC maps it: still the bridge, still no user.
        listOf(
            "/api/integrations/%63hat-bridge/events",
            "/api/integrations/chat%2Dbridge/events",
            "/api/%69ntegrations/chat-bridge/events",
            "/api/integrations/chat-bridge/%65vents",
        ).forEach { rawPath ->
            "the encoded path $rawPath reaches the bridge, answers 401 and creates no user" {
                val probe = probeId()

                post(rawPath, probe) shouldBe 401
                userService.findByExternalId(probe) shouldBe null
            }
        }

        // The firewall refuses these before the filter runs.
        listOf(
            "/api/integrations/chat-bridge%2Fevents",
            "/api/integrations/chat-bridge/events;x=1",
        ).forEach { rawPath ->
            "the path $rawPath is refused by the firewall and creates no user" {
                val probe = probeId()

                post(rawPath, probe) shouldBe 400
                userService.findByExternalId(probe) shouldBe null
            }
        }
    }
}
