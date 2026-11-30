package io.whozoss.agentos.auth

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.assertions.throwables.shouldThrow
import io.mockk.every
import io.mockk.mockk
import io.whozoss.agentos.authSetting.AuthType
import io.whozoss.agentos.sdk.tool.ToolPlugin
import io.whozoss.agentos.tool.ToolRegistryService

/** The startup comparison of the server connection policies with what the plugins declare. */
class ConnectionPolicyPluginCheckUnitSpec : StringSpec({
    val drive = "https://www.googleapis.com/auth/drive.readonly"
    val compose = "https://www.googleapis.com/auth/gmail.compose"
    val mail = "https://mail.google.com/"
    fun policy(services: Map<String, Set<String>>, types: Set<String> = setOf("GOOGLE_WORKSPACE")) = ConnectionPolicy(
        allowedAuthTypes = setOf(AuthType.OAUTH_REGISTERED), allowedIntegrationTypes = types, serviceScopes = services)
    val plugin = mapOf("DRIVE" to setOf(drive), "GMAIL_DRAFTS" to setOf(compose))
    fun declared(type: String) = if (type == "GOOGLE_WORKSPACE") plugin else null

    "a policy that matches the declaration passes without warning" {
        val report = ConnectionPolicyPluginCheck.compare(mapOf("g" to policy(plugin)), ::declared)
        report.errors.shouldBeEmpty()
        report.warnings.shouldBeEmpty()
        report.checked shouldBe listOf("g")
    }
    "a service the policy names but no plugin declares fails: a typo is caught at startup" {
        val report = ConnectionPolicyPluginCheck.compare(mapOf("g" to policy(plugin + ("GMAIL_DRAFT" to setOf(compose)))), ::declared)
        report.errors.single() shouldContain "'GMAIL_DRAFT'"
    }
    "a policy that does not allow a scope the plugin needs fails: the service could never work" {
        val report = ConnectionPolicyPluginCheck.compare(mapOf("g" to policy(mapOf("DRIVE" to setOf(drive), "GMAIL_DRAFTS" to setOf(mail)))), ::declared)
        report.errors.single() shouldContain "'GMAIL_DRAFTS'"
        report.errors.single() shouldContain compose
    }
    "a declared service the policy does not offer is only a warning: the platform chose not to offer it" {
        val report = ConnectionPolicyPluginCheck.compare(mapOf("g" to policy(mapOf("DRIVE" to setOf(drive)))), ::declared)
        report.errors.shouldBeEmpty()
        report.warnings.single() shouldContain "'GMAIL_DRAFTS'"
    }
    "a policy allowing more than the plugin needs is a least-privilege warning, never widened by the plugin" {
        val report = ConnectionPolicyPluginCheck.compare(mapOf("g" to policy(mapOf("DRIVE" to setOf(drive), "GMAIL_DRAFTS" to setOf(compose, mail)))), ::declared)
        report.errors.shouldBeEmpty()
        report.warnings.single() shouldContain mail
    }
    "a policy whose plugins are not loaded, or declare nothing, is not checked" {
        val report = ConnectionPolicyPluginCheck.compare(mapOf(
            "absent" to policy(mapOf("ANYTHING" to setOf("x")), types = setOf("NOT_LOADED")),
            "silent" to policy(mapOf("ANYTHING" to setOf("x")), types = setOf("OLD_PLUGIN")),
        )) { type -> if (type == "OLD_PLUGIN") emptyMap() else null }
        report.errors.shouldBeEmpty()
        report.checked.shouldBeEmpty()
    }
    "the startup check fails the service on an error and passes on a match" {
        val toolPlugin = mockk<ToolPlugin>()
        every { toolPlugin.requiredServiceScopes() } returns plugin
        val registry = mockk<ToolRegistryService>()
        every { registry.findPlugin("GOOGLE_WORKSPACE") } returns toolPlugin
        fun check(services: Map<String, Set<String>>) = ConnectionPolicyPluginCheck(
            ConnectionPolicyRegistry(ConnectionPolicyProperties(policies = mapOf("g" to policy(services)))), registry).verify()
        check(plugin)
        shouldThrow<IllegalStateException> { check(plugin + ("UNKNOWN" to setOf("x"))) }.message!! shouldContain "'UNKNOWN'"
    }
})
