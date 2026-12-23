package io.whozoss.agentos.tool

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.sdk.tool.ToolContext
import tools.jackson.databind.node.JsonNodeFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.UUID

class EnvironmentGrantSpec : StringSpec({
    val ns = UUID.randomUUID()
    val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val grants = EnvironmentGrant(ns, "PILOT", "example", "Operator", pair.private)
    val context = ToolContext(ns, UUID.randomUUID(), null, emptyList(), agentName = "Operator", runCaseId = UUID.randomUUID())
    val config = IntegrationConfig(namespaceId = ns, name = "PILOT", integrationType = "HTTP_API",
        parameters = JsonNodeFactory.instance.objectNode().put("baseUrl", "http://127.0.0.1:7700/services/example/"))

    val environment = IntegrationConfig(namespaceId = ns, name = "APP", integrationType = "ENVIRONMENT",
        parameters = JsonNodeFactory.instance.objectNode().put("profile", "example"))
    val consumer = config.copy(environmentName = "APP", parameters = JsonNodeFactory.instance.objectNode())
    val resolver: (tools.jackson.databind.JsonNode) -> String = { it.path("profile").asString() }
    val policy = EnvironmentGrant(setOf("PILOT", "SECOND").map {
        EnvironmentGrant.Rule(ns, it, "example", "Operator")
    }.toSet(), pair.private)

    "execution requires a separate exact policy, matching capability and no host credentials" {
        val sandbox = environment.copy(parameters = JsonNodeFactory.instance.objectNode().put("profile", "example").put("capability", "EXECUTION"))
        val bash = consumer.copy(integrationType = "BASH")
        val rules = EnvironmentGrant.parsePolicy(listOf("$ns|PILOT|example|Operator|EXECUTION"))
        val grants = EnvironmentGrant(rules, pair.private)
        grants.executor(bash, context, listOf(sandbox), resolver)
        shouldThrow<IllegalArgumentException> { policy.executor(bash, context, listOf(sandbox), resolver) }
        shouldThrow<IllegalArgumentException> { grants.bind(consumer, context, listOf(environment), resolver) }
        shouldThrow<IllegalArgumentException> { grants.bind(bash.copy(environmentName = null), context) }
        shouldThrow<IllegalArgumentException> { grants.executor(bash, context, listOf(environment), resolver) }
        shouldThrow<IllegalArgumentException> { grants.executor(bash, context.copy(agentName = "Other"), listOf(sandbox), resolver) }
        shouldThrow<IllegalArgumentException> { grants.executor(bash.copy(authSettingName = "HOST"), context, listOf(sandbox), resolver) }
        shouldThrow<IllegalArgumentException> { EnvironmentGrant.parsePolicy(listOf("$ns|PILOT|example|Operator|ALL")) }
    }

    "missing configuration is optional and a broken key disables only environment access" {
        val warnings = mutableListOf<String>()
        EnvironmentGrant.fromEnvironment(emptyMap()) { warnings.add(it) } shouldBe null
        warnings.size shouldBe 0
        EnvironmentGrant.fromEnvironment(mapOf("AGENTOS_ENV_SIGNING_FILE" to "relative")) { warnings.add(it) } shouldBe null
        warnings shouldBe listOf("missing or invalid signing key")
    }

    "invalid policy reports its physical line, discards all grants and never falls back to legacy" {
        val dir = java.nio.file.Files.createTempDirectory("agentos-test-policy")
        val key = dir.resolve("test.key")
        val file = dir.resolve("policy.conf")
        try {
            java.nio.file.Files.write(key, pair.private.encoded)
            val settings = mapOf("AGENTOS_ENV_SIGNING_FILE" to key.toString(), "AGENTOS_ENV_POLICY_FILE" to file.toString(),
                "AGENTOS_ENV_NAMESPACE" to ns.toString(), "AGENTOS_ENV_AGENT" to "Operator",
                "AGENTOS_ENV_INTEGRATION" to "PILOT", "AGENTOS_ENV_PROFILE" to "example")
            val valid = "$ns|PILOT|example|Operator"
            java.nio.file.Files.write(file, listOf("# test", valid, "", "<UUID_NAMESPACE>|SECRET|example|Operator"))
            val warnings = mutableListOf<String>()
            EnvironmentGrant.fromEnvironment(settings) { warnings.add(it) } shouldBe null
            warnings shouldBe listOf("policy line 4: invalid namespace UUID")
            java.nio.file.Files.write(file, listOf(valid, valid))
            val loaded = requireNotNull(EnvironmentGrant.fromEnvironment(settings))
            loaded.bind(config, context) shouldBe null
            (loaded.bind(consumer, context, listOf(environment), resolver) != null) shouldBe true
            shouldThrow<IllegalArgumentException> { loaded.bind(consumer, context.copy(agentName = "Other"), listOf(environment), resolver) }
        } finally {
            java.nio.file.Files.deleteIfExists(file)
            java.nio.file.Files.deleteIfExists(key)
            java.nio.file.Files.deleteIfExists(dir)
        }
    }

    "environment reference survives persistence and YAML export" {
        val mapper = tools.jackson.module.kotlin.jacksonObjectMapper()
        val node = io.whozoss.agentos.integrationConfig.IntegrationConfigNode.fromDomain(consumer, mapper)
        node.toDomain(mapper).environmentName shouldBe "APP"
        io.whozoss.agentos.configFile.integrationFileModel(consumer)["environmentName"] shouldBe "APP"
    }

    "an explicit link cannot bypass an absent PF4J capability" {
        shouldThrow<IllegalStateException> { policy.bind(consumer, context, listOf(environment)) }
    }

    "multiple approved consumers share the profile but get fresh grants" {
        for (name in listOf("PILOT", "SECOND")) {
            val access = policy.bind(consumer.copy(name = name), context, listOf(environment), resolver)
                ?.credentialProvider as io.whozoss.agentos.sdk.auth.EnvironmentAccess
            access.gatewayBaseUrl shouldBe "http://127.0.0.1:7700/services/example/"
            (access.invoke()!!.data == access.invoke()!!.data) shouldBe false
        }
    }

    "missing, ambiguous, personal and foreign references fail closed" {
        for (entries in listOf(emptyList(), listOf(environment, environment), listOf(environment.copy(userId = UUID.randomUUID())),
            listOf(environment.copy(namespaceId = UUID.randomUUID())), listOf(environment.copy(integrationType = "BASH")))) {
            shouldThrow<IllegalArgumentException> { policy.bind(consumer, context, entries, resolver) }
        }
        for (bad in listOf(consumer.copy(name = "UNLISTED"), consumer.copy(autoGrant = true),
            consumer.copy(authSettingName = "OTHER"), consumer.copy(parameters = config.parameters),
            consumer.copy(parameters = JsonNodeFactory.instance.objectNode().put("allowMutations", true)))) {
            shouldThrow<IllegalArgumentException> { policy.bind(bad, context, listOf(environment), resolver) }
        }
    }

    "bind a signed grant to the actual run and profile" {
        val credential = requireNotNull(grants.bind(config, context)?.credentialProvider?.invoke())
        val parts = credential.data.getValue("token").split('.')
        val bytes = Base64.getUrlDecoder().decode(parts.first())
        val verifier = Signature.getInstance("Ed25519")
        verifier.initVerify(pair.public)
        verifier.update(bytes)
        verifier.verify(Base64.getUrlDecoder().decode(parts.last())) shouldBe true
        bytes.toString(Charsets.UTF_8).split(':').take(8).joinToString(":") shouldBe
            "env-v1:agentos:manager:$ns:${context.userId}:${context.runCaseId}:example:read"
    }

    "unrelated integrations unchanged and no grant to other destinations or unbound runs" {
        grants.bind(config.copy(name = "OTHER"), context) shouldBe null
        shouldThrow<IllegalArgumentException> { grants.bind(config, context.copy(userId = null)) }
        shouldThrow<IllegalArgumentException> { grants.bind(config, context.copy(runCaseId = null)) }
        shouldThrow<IllegalArgumentException> { grants.bind(config, context.copy(agentName = "Other")) }
        shouldThrow<IllegalArgumentException> { grants.bind(config.copy(parameters = JsonNodeFactory.instance.objectNode()
            .put("baseUrl", "https://example.org/")), context) }
    }
})
