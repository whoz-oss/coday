package io.whozoss.agentos.integrationConfig

import tools.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.whozoss.agentos.agent.AgentExecutionContext
import io.whozoss.agentos.sdk.api.integrationConfig.IntegrationConfigSource
import io.whozoss.agentos.sdk.entity.EntityMetadata
import tools.jackson.databind.JsonNode
import java.time.Instant
import java.util.UUID

/**
 * Unit tests for [NamespaceConfigPathRunIntegration]: what the token becomes, for which configs, what a run
 * pays when none carries it, and what an unavailable value does to the integrations that do.
 */
class NamespaceConfigPathRunIntegrationUnitSpec : StringSpec() {
    private val namespaceId = UUID.randomUUID()
    private val configPath = "/home/alice/repos/myproject/.agentos"
    private val run =
        AgentExecutionContext(namespaceId = namespaceId, caseId = UUID.randomUUID(), caseCreatedAt = Instant.now())
    private val preview = AgentExecutionContext(namespaceId = namespaceId)

    private fun resolverAnswering(resolution: NamespaceConfigPathResolution): NamespaceConfigPathResolver =
        mockk<NamespaceConfigPathResolver>().also { every { it.resolve(any()) } returns resolution }

    private fun customizer(resolver: NamespaceConfigPathResolver) = NamespaceConfigPathRunIntegration(resolver)

    private fun resolved() = resolverAnswering(NamespaceConfigPathResolution.Resolved(configPath))

    private fun config(
        name: String,
        parameters: String?,
        description: String? = null,
        source: IntegrationConfigSource = IntegrationConfigSource.FILESYSTEM,
    ) = IntegrationConfig(
        metadata = EntityMetadata(id = UUID.randomUUID()),
        namespaceId = namespaceId,
        name = name,
        integrationType = "BASH",
        description = description,
        parameters = parameters?.let { jacksonObjectMapper().readTree(it) },
        source = source,
    )

    private fun JsonNode?.text(field: String): String? = this?.get(field)?.asText()

    init {
        "the token is substituted at the start of a value, with no path normalization" {
            val configs = listOf(config("bash", """{"workingDirectory": "{{NAMESPACE_CONFIG_PATH}}/../.."}"""))

            val result = customizer(resolved()).customize(configs, run).single()

            result.parameters.text("workingDirectory") shouldBe "$configPath/../.."
        }

        "the token is substituted mid-value and every occurrence is replaced" {
            val configs =
                listOf(
                    config(
                        "mcp",
                        """{"a": "--config={{NAMESPACE_CONFIG_PATH}}/settings.json", "b": "{{NAMESPACE_CONFIG_PATH}}/a:{{NAMESPACE_CONFIG_PATH}}/b"}""",
                    ),
                )

            val parameters = customizer(resolved()).customize(configs, run).single().parameters

            parameters.text("a") shouldBe "--config=$configPath/settings.json"
            parameters.text("b") shouldBe "$configPath/a:$configPath/b"
        }

        "the token is substituted in nested objects and arrays, and other node types are preserved" {
            val configs =
                listOf(
                    config(
                        "nested",
                        """
                        {
                          "count": 42,
                          "enabled": true,
                          "nothing": null,
                          "args": ["--flag", "{{NAMESPACE_CONFIG_PATH}}/config.json"],
                          "tools": [
                            { "name": "build", "command": "{{NAMESPACE_CONFIG_PATH}}/../scripts/build.sh" }
                          ]
                        }
                        """.trimIndent(),
                    ),
                )

            val parameters = customizer(resolved()).customize(configs, run).single().parameters

            parameters?.get("args")?.get(0)?.asText() shouldBe "--flag"
            parameters?.get("args")?.get(1)?.asText() shouldBe "$configPath/config.json"
            parameters
                ?.get("tools")
                ?.get(0)
                ?.get("command")
                ?.asText() shouldBe "$configPath/../scripts/build.sh"
            parameters
                ?.get("tools")
                ?.get(0)
                ?.get("name")
                ?.asText() shouldBe "build"
            parameters?.get("count")?.intValue() shouldBe 42
            parameters?.get("enabled")?.booleanValue() shouldBe true
            parameters?.get("nothing")?.isNull shouldBe true
        }

        "name, type and description are never substituted" {
            val configs =
                listOf(
                    config(
                        name = "{{NAMESPACE_CONFIG_PATH}}",
                        parameters = """{"script": "{{NAMESPACE_CONFIG_PATH}}/x"}""",
                        description = "{{NAMESPACE_CONFIG_PATH}}",
                    ),
                )

            val result = customizer(resolved()).customize(configs, run).single()

            result.name shouldBe "{{NAMESPACE_CONFIG_PATH}}"
            result.description shouldBe "{{NAMESPACE_CONFIG_PATH}}"
            result.integrationType shouldBe "BASH"
            result.parameters.text("script") shouldBe "$configPath/x"
        }

        "configs of every origin are substituted, not only the filesystem ones" {
            val persisted =
                config(
                    "persisted",
                    """{"rootPath": "{{NAMESPACE_CONFIG_PATH}}/p"}""",
                    source = IntegrationConfigSource.NEO4J,
                )
            val filesystem =
                config(
                    "file",
                    """{"rootPath": "{{NAMESPACE_CONFIG_PATH}}/f"}""",
                    source = IntegrationConfigSource.FILESYSTEM,
                )

            val result = customizer(resolved()).customize(listOf(persisted, filesystem), run)

            result.map { it.parameters.text("rootPath") } shouldBe listOf("$configPath/p", "$configPath/f")
        }

        "the saved configuration is never rewritten" {
            val original = config("bash", """{"workingDirectory": "{{NAMESPACE_CONFIG_PATH}}/x"}""")

            customizer(resolved()).customize(listOf(original), run)

            original.parameters.text("workingDirectory") shouldBe "{{NAMESPACE_CONFIG_PATH}}/x"
        }

        "a run whose integrations carry no token returns the very same list and never calls the resolver" {
            // The guard that matters: a later resolver reads a database binding, and most runs mention no token.
            val resolver = resolved()
            val configs =
                listOf(
                    config("plain", """{"baseUrl": "https://api.example.com"}"""),
                    config("none", null),
                )

            val result = customizer(resolver).customize(configs, run)

            (result === configs) shouldBe true
            verify(exactly = 0) { resolver.resolve(any()) }
        }

        "a config without the token is returned as the same instance, next to one that carries it" {
            val plain = config("plain", """{"baseUrl": "https://api.example.com"}""")
            val none = config("none", null)
            val carrying = config("bash", """{"workingDirectory": "{{NAMESPACE_CONFIG_PATH}}"}""")

            val result = customizer(resolved()).customize(listOf(plain, carrying, none), run)

            result shouldHaveSize 3
            (result[0] === plain) shouldBe true
            (result[2] === none) shouldBe true
            result[1].parameters.text("workingDirectory") shouldBe configPath
        }

        "the resolver is asked once per resolution, however many configs carry the token" {
            val resolver = resolved()
            val configs =
                listOf(
                    config("a", """{"p": "{{NAMESPACE_CONFIG_PATH}}/a"}"""),
                    config("b", """{"p": "{{NAMESPACE_CONFIG_PATH}}/b"}"""),
                )

            customizer(resolver).customize(configs, run)

            verify(exactly = 1) { resolver.resolve(run) }
        }

        "an unavailable value removes the integrations that carry the token and keeps the others" {
            val configs =
                listOf(
                    config("bash", """{"workingDirectory": "{{NAMESPACE_CONFIG_PATH}}/.."}"""),
                    config("plain", """{"baseUrl": "https://api.example.com"}"""),
                    config("datetime", null),
                )

            val result =
                customizer(resolverAnswering(NamespaceConfigPathResolution.Unavailable("no configPath")))
                    .customize(configs, run)

            result.map { it.name } shouldBe listOf("plain", "datetime")
        }

        "an unavailable value also removes the integration outside a run, where there is no case" {
            val configs =
                listOf(
                    config("bash", """{"workingDirectory": "{{NAMESPACE_CONFIG_PATH}}"}"""),
                    config("datetime", null),
                )

            val result =
                customizer(resolverAnswering(NamespaceConfigPathResolution.Unavailable("no configPath")))
                    .customize(configs, preview)

            result.map { it.name } shouldBe listOf("datetime")
        }
    }
}
