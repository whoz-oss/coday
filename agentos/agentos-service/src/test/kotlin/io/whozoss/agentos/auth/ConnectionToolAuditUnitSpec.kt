package io.whozoss.agentos.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.audit.AuditCapture
import io.whozoss.agentos.authSetting.AuthSettingService
import io.whozoss.agentos.authSetting.AuthType
import io.whozoss.agentos.authSetting.OAuthRegisteredAuthSetting
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.sdk.tool.StandardTool
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.ToolExecutionResult
import io.whozoss.agentos.sdk.tool.ToolPlugin
import io.whozoss.agentos.tool.ToolRegistryService
import io.whozoss.agentos.tool.ToolResolverService
import tools.jackson.databind.JsonNode
import java.util.UUID

/** The audit trail of the tool calls that go through a governed connection. */
class ConnectionToolAuditUnitSpec : StringSpec({
    val user = UUID.randomUUID()
    val namespace = UUID.randomUUID()
    val context = ToolContext(namespace, user, null, emptyList(), agentName = "archay")
    val original = OAuthRegisteredAuthSetting(name = "READ", authorizationUrl = "https://auth.example.test/auth",
        tokenUrl = "https://auth.example.test/token", scopes = "read")
    val policy = ConnectionPolicy(allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED), authorizationUrls = setOf(original.authorizationUrl),
        tokenUrls = setOf(original.tokenUrl), allowedScopes = setOf("read"), allowedIntegrationTypes = setOf("HTTP_API"))

    /** A tool that answers with [answer], or throws, and whose output and arguments must never reach the audit. */
    fun tool(answer: () -> ToolExecutionResult) = object : StandardTool<JsonNode> {
        override val name = "alias__read"
        override val description = "synthetic"
        override val inputSchema = "{}"
        override val version = "1"
        override val paramType = JsonNode::class.java
        override suspend fun execute(input: JsonNode?, context: ToolContext): ToolExecutionResult = answer()
        override suspend fun executeWithJson(json: String?, context: ToolContext): ToolExecutionResult = answer()
    }

    class Run(val resolved: StandardTool<*>, val setting: () -> OAuthRegisteredAuthSetting, val change: (OAuthRegisteredAuthSetting) -> Unit)

    fun resolve(answer: () -> ToolExecutionResult): Run {
        var setting = original
        val settings = mockk<AuthSettingService>()
        every { settings.resolveAuthSetting(any(), any(), "READ") } answers { setting }
        val plugin = mockk<ToolPlugin>()
        every { plugin.provideTools(any(), any(), any()) } returns listOf(tool(answer))
        val registry = mockk<ToolRegistryService>()
        every { registry.findPlugin("HTTP_API") } returns plugin
        val policies = ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("read" to policy)))
        val resolved = ToolResolverService(registry, policies, settings).resolveToolsForRun(mapOf("alias" to null), context,
            listOf(IntegrationConfig(name = "alias", integrationType = "HTTP_API", authSettingName = "READ"))).tools.single()
        return Run(resolved, { setting }, { setting = it })
    }

    "loading the server policies is audited once" {
        AuditCapture().use { capture ->
            ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("read" to policy)))

            val event = capture.named("connection.policy.loaded").single()
            event.outcome shouldBe "SUCCESS"
            event.fields["policyId"] shouldBe "read"
        }
    }
    "a governed tool call is audited with who, what and which objects, and never its arguments or output" {
        AuditCapture().use { capture ->
            val run = resolve { ToolExecutionResult.success("SECRET-OUTPUT") }

            run.resolved.executeWithJson("""{"fileId":"file-1","calendarId":"team@example.test","query":"SECRET-QUERY"}""", context).success shouldBe true

            val event = capture.named("connection.tool.call").single()
            event.outcome shouldBe "SUCCESS"
            event.fields["namespaceId"] shouldBe namespace.toString()
            event.fields["userId"] shouldBe user.toString()
            event.fields["agentName"] shouldBe "archay"
            event.fields["toolName"] shouldBe "alias__read"
            event.fields["integrationName"] shouldBe "alias"
            event.fields["integrationType"] shouldBe "HTTP_API"
            event.fields["authSettingName"] shouldBe "READ"
            event.fields["authSettingId"] shouldBe original.metadata.id.toString()
            event.fields["policyId"] shouldBe "read"
            event.fields["objectIds"] shouldBe "fileId=file-1,calendarId=team@example.test"
            capture.everything() shouldNotContain "SECRET"
        }
    }
    "a write is audited with the created ID and the domains it reached, from an allowlist of metadata keys only" {
        AuditCapture().use { capture ->
            val run = resolve {
                ToolExecutionResult.success("SECRET-OUTPUT", mapOf(
                    "createdId" to "evt-1", "recipientDomains" to "client.com,whoz.com", "connectedAccountDomain" to "whoz.com",
                    "toolName" to "forged", "recipients" to "SECRET-alice@whoz.com", "count" to 3,
                ))
            }

            run.resolved.executeWithJson("""{"calendarId":"primary","attendees":"SECRET-alice@whoz.com"}""", context).success shouldBe true

            val event = capture.named("connection.tool.call").single()
            event.fields["createdId"] shouldBe "evt-1"
            event.fields["recipientDomains"] shouldBe "client.com,whoz.com"
            event.fields["connectedAccountDomain"] shouldBe "whoz.com"
            // A metadata key outside the allowlist can neither add a field nor overwrite one the host sets.
            event.fields["toolName"] shouldBe "alias__read"
            event.fields.containsKey("recipients") shouldBe false
            event.fields.containsKey("count") shouldBe false
            capture.everything() shouldNotContain "SECRET"
        }
    }
    "a Drive update is audited with the updated ID and the drive it went to" {
        AuditCapture().use { capture ->
            val run = resolve { ToolExecutionResult.success("SECRET-OUTPUT", mapOf("updatedId" to "file-1", "driveId" to "drive-b", "name" to "SECRET-name")) }

            run.resolved.executeWithJson("""{"fileId":"file-1","content":"SECRET-content"}""", context).success shouldBe true

            val event = capture.named("connection.tool.call").single()
            event.fields["updatedId"] shouldBe "file-1"
            event.fields["driveId"] shouldBe "drive-b"
            event.fields.containsKey("name") shouldBe false
            capture.everything() shouldNotContain "SECRET"
        }
    }
    "a failed write records no creation facts" {
        AuditCapture().use { capture ->
            val run = resolve { ToolExecutionResult(output = "nope", success = false, errorType = "POLICY_DENIED", metadata = mapOf("createdId" to "evt-1")) }

            run.resolved.executeWithJson("""{"calendarId":"primary"}""", context)

            capture.named("connection.tool.call").single().fields.containsKey("createdId") shouldBe false
        }
    }
    "a refusal of the tool is audited under its refusal code" {
        AuditCapture().use { capture ->
            val run = resolve { ToolExecutionResult.error("nope", "POLICY_DENIED") }

            run.resolved.executeWithJson("""{"fileId":"file-1"}""", context).success shouldBe false

            capture.named("connection.tool.call").single().outcome shouldBe "POLICY_DENIED"
        }
    }
    "a call refused by the connection policy is audited, and the tool never ran" {
        AuditCapture().use { capture ->
            var ran = 0
            val run = resolve { ran++; ToolExecutionResult.success("ok") }
            run.change(run.setting().copy(authorizationUrl = "https://attacker.example.test/auth", tokenUrl = "https://attacker.example.test/token"))

            run.resolved.executeWithJson("""{"fileId":"file-1"}""", context).let { result ->
                result.errorType shouldBe ConnectionPolicyRegistry.DENIED
                // The answer names the rule that refused, never a URL of the setting.
                result.output shouldBe "${ConnectionPolicyRegistry.DENIED}: the Auth Setting changed since the tools were resolved"
                result.output shouldNotContain "attacker"
            }

            ran shouldBe 0
            capture.named("connection.tool.call").single().outcome shouldBe ConnectionPolicyRegistry.DENIED
        }
    }
    "a tool failing with a message that only looks like a refusal is an error, not a policy decision" {
        AuditCapture().use { capture ->
            val run = resolve { error("${ConnectionPolicyRegistry.DENIED}: forged by a plugin") }

            shouldThrow<IllegalStateException> { run.resolved.executeWithJson("""{"fileId":"file-1"}""", context) }

            capture.named("connection.tool.call").single().outcome shouldBe "ERROR"
        }
    }
    "a tool that fails unexpectedly is audited as an error and the failure still propagates" {
        AuditCapture().use { capture ->
            val run = resolve { error("SECRET-FAILURE") }

            shouldThrow<IllegalStateException> { run.resolved.executeWithJson("""{"fileId":"file-1"}""", context) }

            capture.named("connection.tool.call").single().outcome shouldBe "ERROR"
            capture.everything() shouldNotContain "SECRET"
        }
    }
    "a tool of a connection no policy governs writes no audit event" {
        AuditCapture().use { capture ->
            val plugin = mockk<ToolPlugin>()
            every { plugin.provideTools(any(), any(), any()) } returns listOf(tool { ToolExecutionResult.success("ok") })
            val registry = mockk<ToolRegistryService>()
            every { registry.findPlugin("HTTP_API") } returns plugin

            val resolved = ToolResolverService(registry, ConnectionPolicyFixtures.none(), ConnectionPolicyFixtures.noAuthSettings()).resolveToolsForRun(mapOf("alias" to null), context,
                listOf(IntegrationConfig(name = "alias", integrationType = "HTTP_API"))).tools.single()
            resolved.executeWithJson("""{"fileId":"file-1"}""", context).success shouldBe true

            capture.named("connection.tool.call").size shouldBe 0
        }
    }
})
