package io.whozoss.agentos.integrationConfig

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.agent.customize
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.user.User
import io.whozoss.agentos.user.UserService
import java.time.Instant
import java.util.UUID

class UserExternalIdRunIntegrationUnitSpec : StringSpec() {
    private val namespaceId = UUID.randomUUID()
    private val userId = UUID.randomUUID()
    private val run =
        AgentExecutionContext(namespaceId = namespaceId, caseId = UUID.randomUUID(), caseCreatedAt = Instant.now(), userId = userId)
    private val preview = AgentExecutionContext(namespaceId = namespaceId, userId = userId)
    private val userService = mockk<UserService>()
    private val customizer = UserExternalIdRunIntegration(userService)

    private fun config(
        name: String,
        parameters: String?,
        description: String? = null,
    ) = IntegrationConfig(
        metadata = EntityMetadata(id = UUID.randomUUID()),
        namespaceId = namespaceId,
        name = name,
        integrationType = "HTTP_API",
        description = description,
        parameters = parameters?.let { jacksonObjectMapper().readTree(it) },
    )

    init {
        "identity is substituted in headers, nested arrays and repeated values without mutating the saved config" {
            every { userService.findById(userId) } returns User(externalId = "alice@example.com")
            val original =
                config(
                    "{{USER_EXTERNAL_ID}}",
                    """{
                      "defaultHeaders": {"X-External-User-Id": "{{USER_EXTERNAL_ID}}"},
                      "nested": ["x={{USER_EXTERNAL_ID}}/{{USER_EXTERNAL_ID}}", {"id": "{{USER_EXTERNAL_ID}}"}],
                      "count": 42, "enabled": true
                    }""".trimIndent(),
                    "{{USER_EXTERNAL_ID}}",
                )

            val result = customizer.customize(listOf(original), run).single()

            result.parameters?.get("defaultHeaders")?.get("X-External-User-Id")?.asText() shouldBe "alice@example.com"
            result.parameters?.get("nested")?.get(0)?.asText() shouldBe "x=alice@example.com/alice@example.com"
            result.parameters?.get("nested")?.get(1)?.get("id")?.asText() shouldBe "alice@example.com"
            result.parameters?.get("count")?.intValue() shouldBe 42
            result.parameters?.get("enabled")?.booleanValue() shouldBe true
            result.name shouldBe "{{USER_EXTERNAL_ID}}"
            result.description shouldBe "{{USER_EXTERNAL_ID}}"
            result.integrationType shouldBe "HTTP_API"
            original.parameters?.get("defaultHeaders")?.get("X-External-User-Id")?.asText() shouldBe "{{USER_EXTERNAL_ID}}"
        }

        "no token returns the same list without looking up the user" {
            val configs = listOf(config("plain", """{"url":"https://example.com"}"""), config("none", null))

            (customizer.customize(configs, run) === configs) shouldBe true
            verify(exactly = 0) { userService.findById(any()) }
        }

        "two carriers cause one lookup and a plain config keeps its identity" {
            every { userService.findById(userId) } returns User(externalId = "alice@example.com")
            val plain = config("plain", null)
            val configs =
                listOf(
                    config("a", """{"id":"{{USER_EXTERNAL_ID}}"}"""),
                    plain,
                    config("b", """{"id":"{{USER_EXTERNAL_ID}}"}"""),
                )

            val result = customizer.customize(configs, run)

            (result[1] === plain) shouldBe true
            result[2].parameters?.get("id")?.asText() shouldBe "alice@example.com"
            verify(exactly = 1) { userService.findById(userId) }
        }

        "a preview folds user and deployment tokens and keeps the externalId as written" {
            every { userService.findById(userId) } returns User(externalId = " alice@example.com ")
            val configs = listOf(config("factory", """{"url":"{{FACTORY_URL}}", "id":"{{USER_EXTERNAL_ID}}"}"""))
            val chain =
                listOf(
                    customizer,
                    EnvironmentTokenRunIntegration(IntegrationsProperties(environmentTokens = mapOf("FACTORY_URL" to "http://factory"))),
                )

            val result = chain.customize(configs, preview).single()

            result.parameters?.get("url")?.asText() shouldBe "http://factory"
            result.parameters?.get("id")?.asText() shouldBe " alice@example.com "
            chain.customize(configs, AgentExecutionContext(namespaceId = namespaceId)) shouldBe emptyList()
        }

        "no user drops only carriers without a lookup" {
            val configs = listOf(config("a", null), config("b", """{"id":"{{USER_EXTERNAL_ID}}"}"""), config("c", null))

            customizer.customize(configs, AgentExecutionContext(namespaceId = namespaceId)).map { it.name } shouldBe listOf("a", "c")
            verify(exactly = 0) { userService.findById(any()) }
        }

        "unknown, blank and failing users drop only carriers on runs and previews" {
            val configs = listOf(config("a", null), config("b", """{"id":"{{USER_EXTERNAL_ID}}"}"""), config("c", null))
            every { userService.findById(userId) } returns null
            customizer.customize(configs, run).map { it.name } shouldBe listOf("a", "c")
            every { userService.findById(userId) } returns User(externalId = "  ")
            customizer.customize(configs, run).map { it.name } shouldBe listOf("a", "c")
            every { userService.findById(userId) } throws IllegalStateException("lookup failed")
            customizer.customize(configs, run).map { it.name } shouldBe listOf("a", "c")
            customizer.customize(configs, preview).map { it.name } shouldBe listOf("a", "c")
        }
    }
}
