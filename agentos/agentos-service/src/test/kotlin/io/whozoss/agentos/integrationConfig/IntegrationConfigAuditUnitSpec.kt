package io.whozoss.agentos.integrationConfig

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.audit.AuditCapture
import io.whozoss.agentos.auth.ConnectionPolicy
import io.whozoss.agentos.auth.ConnectionPolicyProperties
import io.whozoss.agentos.auth.ConnectionPolicyRegistry
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.Action
import io.whozoss.agentos.permissions.Caller
import io.whozoss.agentos.permissions.EntityType
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.permissions.ScopedAccessPolicy
import io.whozoss.agentos.sdk.entity.EntityMetadata
import org.springframework.security.access.AccessDeniedException
import java.util.UUID

/** The audit trail of changes to the integration configurations of a governed type. */
class IntegrationConfigAuditUnitSpec : StringSpec({
    val callerId = UUID.randomUUID()
    val admin = Caller.Human(callerId, true)
    val member = Caller.Human(callerId, false)

    class Fixture {
        val permissionService = mockk<PermissionService>()
        val service = IntegrationConfigServiceImpl(
            InMemoryIntegrationConfigRepository(),
            IntegrationConfigMergeStrategy(),
            namespaceService = mockk<NamespaceService>(relaxed = true),
            scopePolicy = IntegrationConfigScopePolicy(IntegrationsProperties()),
            scopedAccessPolicy = ScopedAccessPolicy(permissionService),
            connectionPolicies = ConnectionPolicyRegistry(ConnectionPolicyProperties(
                policies = mapOf("google" to ConnectionPolicy(allowedIntegrationTypes = setOf("GOOGLE_WORKSPACE"))))),
        )

        init {
            every { permissionService.hasPermission(any(), any(), any(), any()) } returns false
        }

        fun grant(id: UUID, action: Action) {
            every { permissionService.hasPermission(callerId.toString(), EntityType.INTEGRATION_CONFIG, id.toString(), action) } returns true
        }
    }

    fun config(type: String = "GOOGLE_WORKSPACE", name: String = "GW") = IntegrationConfig(
        metadata = EntityMetadata(id = UUID.randomUUID()), namespaceId = null, userId = null, name = name, integrationType = type,
        authSettingName = "GOOGLE",
    )
    val changes = IntegrationConfigUpdate(name = "GW", description = "SECRET-DESCRIPTION", parameters = null, authSettingName = "GOOGLE", autoGrant = false)

    /** Building the service loads the policies, which is itself audited: only the configuration events matter here. */
    fun AuditCapture.configEvents() = events.filter { it.event?.startsWith("connection.config.") == true }

    "creating, updating and deleting a governed integration are each audited with who and which configuration" {
        AuditCapture().use { capture ->
            val f = Fixture()
            val saved = f.service.createForCaller(admin, config())
            f.grant(saved.id, Action.WRITE)
            f.grant(saved.id, Action.DELETE)
            f.service.updateForCaller(admin, saved.id, changes)
            f.service.deleteForCaller(admin, saved.id)

            capture.configEvents().map { it.event to it.outcome } shouldBe listOf(
                "connection.config.create" to "SUCCESS", "connection.config.update" to "SUCCESS", "connection.config.delete" to "SUCCESS",
            )
            capture.configEvents().forEach {
                it.fields["userId"] shouldBe callerId.toString()
                it.fields["integrationName"] shouldBe "GW"
                it.fields["integrationType"] shouldBe "GOOGLE_WORKSPACE"
                it.fields["authSettingName"] shouldBe "GOOGLE"
                it.fields["objectIds"] shouldBe "integrationConfigId=${saved.id}"
            }
            capture.everything() shouldNotContain "SECRET"
        }
    }
    "a refused change is audited as denied, and nothing is saved" {
        AuditCapture().use { capture ->
            val f = Fixture()

            shouldThrow<AccessDeniedException> { f.service.createForCaller(member, config()) }

            capture.named("connection.config.create").single().outcome shouldBe "DENIED"
            f.service.findPlatform().size shouldBe 0
        }
    }
    "a change to an integration type no policy governs is not audited" {
        AuditCapture().use { capture ->
            val f = Fixture()
            val saved = f.service.createForCaller(admin, config(type = "JIRA", name = "JIRA_PROD"))
            f.grant(saved.id, Action.DELETE)
            f.service.deleteForCaller(admin, saved.id)

            capture.configEvents().size shouldBe 0
        }
    }
})
