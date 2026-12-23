package io.whozoss.agentos.plugins.mcp

import ch.qos.logback.classic.Level
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.whozoss.agentos.sdk.auth.CredentialProvider
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.credential.CredentialType
import io.whozoss.agentos.sdk.tool.ToolContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

private fun mockConnection(): PooledMcpConnection {
    val mock = mockk<PooledMcpConnection>()
    every { mock.isAlive() } returns true
    every { mock.close() } just runs
    every { mock.lastUsed } returns Instant.now()
    every { mock.tools } returns emptyList()
    return mock
}

/**
 * [McpToolProvider] with a pool built on a capturing factory: no process is started, what the factory receives
 * is what [StdioMcpConnection] would be given.
 */
private class Fixture(
    private val mapper: ObjectMapper = jacksonObjectMapper(),
    newConnection: () -> PooledMcpConnection = ::mockConnection,
) {
    /** The configs the pool was asked to start a process for. */
    val configs = mutableListOf<McpServerConfig>()
    private val pool =
        McpConnectionPool(
            connectionFactory = { config, _ ->
                configs += config
                newConnection()
            },
        )
    private val provider = McpToolProvider(pool)

    fun provide(
        env: Map<String, String> = mapOf("PLAIN" to "value"),
        context: ToolContext?,
    ) = provider.provideTools(
        mapper.valueToTree<JsonNode>(mapOf("command" to "npx", "env" to env)),
        "playwright",
        context,
    )
}

class McpToolProviderUnitSpec :
    StringSpec({
        val secret = "s3cr3t-pass"

        fun credential(
            type: CredentialType,
            vararg data: Pair<String, String>,
        ) = Credential(
            userId = UUID.randomUUID(),
            authSettingId = UUID.randomUUID(),
            credentialType = type,
            data = mapOf(*data),
        )

        fun context(
            name: String?,
            provider: CredentialProvider?,
        ) = ToolContext(
            namespaceId = UUID.randomUUID(),
            userId = null,
            userExternalId = null,
            caseEvents = emptyList(),
            credentialProvider = provider,
            authSettingName = name,
        )

        "the bound basic auth reaches the environment given to the connection, next to the original env" {
            val fixture = Fixture()
            val ctx =
                context(
                    "PLAYWRIGHT_BASIC_AUTH_WHOZ",
                    { credential(CredentialType.BASIC_AUTH, "username" to "alice", "password" to secret) },
                )

            val logs = LogCapture.capturing { fixture.provide(context = ctx) }

            fixture.configs shouldHaveSize 1
            fixture.configs.single().env shouldBe
                mapOf(
                    "PLAIN" to "value",
                    "PLAYWRIGHT_BASIC_AUTH_WHOZ" to secret,
                    "PLAYWRIGHT_BASIC_AUTH_WHOZ_USERNAME" to "alice",
                )
            logs.messages.forEach { it shouldNotContain secret }
            logs.messages.forEach { it shouldNotContain "alice" }
        }

        "without a provider the original env is given and nothing is consulted" {
            val fixture = Fixture()

            fixture.provide(context = context(null, null))
            fixture.provide(context = null)

            fixture.configs shouldHaveSize 1
            fixture.configs.single().env shouldBe mapOf("PLAIN" to "value")
        }

        "on a name clash the Auth Setting wins and one WARN names the variable, not its value" {
            val fixture = Fixture()
            val ctx = context("X_TOKEN", { credential(CredentialType.BEARER_TOKEN, "token" to secret) })

            val logs = LogCapture.capturing { fixture.provide(env = mapOf("X_TOKEN" to "plain-env-value"), context = ctx) }

            fixture.configs.single().env shouldBe mapOf("X_TOKEN" to secret)
            val clashWarnings = logs.messagesAt(Level.WARN).filter { it.contains("override") }
            clashWarnings shouldHaveSize 1
            clashWarnings.single() shouldContain "X_TOKEN"
            logs.messages.forEach {
                it shouldNotContain secret
                it shouldNotContain "plain-env-value"
            }
        }

        "an invalid name is refused without consulting the provider" {
            val fixture = Fixture()
            val calls = AtomicInteger()

            val logs =
                LogCapture.capturing {
                    fixture
                        .provide(
                            context =
                                context("my-token", {
                                    calls.incrementAndGet()
                                    credential(CredentialType.API_KEY, "key" to secret)
                                }),
                        ).shouldBeEmpty()
                }

            fixture.configs.shouldBeEmpty()
            calls.get() shouldBe 0
            logs.messagesAt(Level.WARN).filter { it.contains("no tools") }.single() shouldContain "not a valid environment variable name"
        }

        "a reserved name is refused without consulting the provider" {
            val fixture = Fixture()
            val calls = AtomicInteger()

            val logs =
                LogCapture.capturing {
                    fixture
                        .provide(
                            context =
                                context("LD_PRELOAD", {
                                    calls.incrementAndGet()
                                    credential(CredentialType.API_KEY, "key" to secret)
                                }),
                        ).shouldBeEmpty()
                }

            fixture.configs.shouldBeEmpty()
            calls.get() shouldBe 0
            logs.messagesAt(Level.WARN).filter { it.contains("no tools") }.single() shouldContain "reserved"
        }

        "a provider returning null gives no tools and starts no process" {
            val fixture = Fixture()

            val logs = LogCapture.capturing { fixture.provide(context = context("K", { null })).shouldBeEmpty() }

            fixture.configs.shouldBeEmpty()
            logs.messagesAt(Level.WARN).filter { it.contains("no tools") }.single() shouldContain "gave no credential"
        }

        "blank material gives no tools and starts no process" {
            val fixture = Fixture()

            val logs =
                LogCapture.capturing {
                    fixture
                        .provide(context = context("K", { credential(CredentialType.API_KEY, "key" to " ") }))
                        .shouldBeEmpty()
                }

            fixture.configs.shouldBeEmpty()
            logs.messagesAt(Level.WARN).filter { it.contains("no tools") }.single() shouldContain "carries no usable secret"
        }

        "a throwing provider logs an ERROR and gives no tools, without the exception message in the reason" {
            val fixture = Fixture()

            val logs =
                LogCapture.capturing {
                    fixture.provide(context = context("K", { error("boom-internal-id-42") })).shouldBeEmpty()
                }

            fixture.configs.shouldBeEmpty()
            logs.messagesAt(Level.ERROR) shouldHaveSize 1
            val warning = logs.messagesAt(Level.WARN).filter { it.contains("no tools") }.single()
            warning shouldContain "could not be resolved"
            warning shouldNotContain "boom-internal-id-42"
        }

        "an OAuth credential gives no tools and starts no process" {
            val fixture = Fixture()

            val logs =
                LogCapture.capturing {
                    fixture
                        .provide(context = context("K", { credential(CredentialType.OAUTH_TOKENS, "accessToken" to secret) }))
                        .shouldBeEmpty()
                }

            fixture.configs.shouldBeEmpty()
            logs.messagesAt(Level.WARN).filter { it.contains("no tools") }.single() shouldContain "not supported for MCP_STDIO"
            logs.messages.forEach { it shouldNotContain secret }
        }
    })
