package io.whozoss.agentos.tool

import io.whozoss.agentos.integrationConfig.EnvironmentIntegration
import io.whozoss.agentos.integrationConfig.IntegrationConfig
import io.whozoss.agentos.sdk.auth.EnvironmentAccess
import io.whozoss.agentos.sdk.credential.Credential
import io.whozoss.agentos.sdk.credential.CredentialType
import io.whozoss.agentos.sdk.tool.ToolContext
import io.whozoss.agentos.sdk.tool.EnvironmentOperation
import io.whozoss.agentos.sdk.tool.WorkspaceExecutor
import java.security.MessageDigest
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.time.Clock
import java.util.Base64
import java.util.UUID

/** Operator policy is independent from the namespace-owned environment references. */
internal class EnvironmentGrant(
    private val rules: Set<Rule>,
    private val key: PrivateKey,
    private val clock: Clock = Clock.systemUTC(),
    gateway: String = "http://127.0.0.1:7700",
    private val legacy: Rule? = null,
) {
    data class Rule(val namespace: UUID, val integration: String, val profile: String, val agent: String,
                    val operation: EnvironmentOperation = EnvironmentOperation.HTTP) {
        init {
            require(profile.matches(Regex("[a-z][a-z0-9-]{0,40}")) && integration.isNotBlank() && agent.isNotBlank())
        }
    }

    constructor(namespace: UUID, integration: String, profile: String, agent: String, key: PrivateKey) :
        this(emptySet(), key, legacy = Rule(namespace, integration, profile, agent))

    private val origin = gateway.trimEnd('/').also {
        val uri = URI(it)
        require(uri.host != null && uri.rawUserInfo == null && uri.rawPath.isEmpty() && uri.rawQuery == null && uri.rawFragment == null)
        require(uri.scheme == "https" || it == "http://127.0.0.1:7700")
    }

    private fun sign(payload: String): String {
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(key)
        val bytes = payload.toByteArray()
        signer.update(bytes)
        val encoder = Base64.getUrlEncoder().withoutPadding()
        return encoder.encodeToString(bytes) + "." + encoder.encodeToString(signer.sign())
    }

    private fun authorize(config: IntegrationConfig, context: ToolContext, configs: List<IntegrationConfig>,
                          operation: EnvironmentOperation, resolve: (tools.jackson.databind.JsonNode) -> String): Rule {
        require(config.namespaceId == context.namespaceId)
        val target = requireNotNull(configs.singleOrNull { it.name == config.environmentName }) { "Missing or ambiguous environment" }
        EnvironmentIntegration.checkBinding(config, target, operation)
        val profile = resolve(requireNotNull(target.parameters))
        val requested = Rule(context.namespaceId, config.name, profile, requireNotNull(context.agentName), operation)
        require(requested in rules || requested == legacy) { "Environment access not granted by platform" }
        return requested
    }

    fun executor(config: IntegrationConfig, context: ToolContext, configs: List<IntegrationConfig>,
                 resolve: (tools.jackson.databind.JsonNode) -> String): WorkspaceExecutor {
        val rule = authorize(config, context, configs, EnvironmentOperation.EXECUTION, resolve)
        val user = requireNotNull(context.userId)
        val case = requireNotNull(context.runCaseId)
        return GatewayWorkspaceExecutor(URI("$origin/executions/${rule.profile}")) { body ->
            val digest = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(body))
            sign("env-v1:agentos:manager:${rule.namespace}:$user:$case:${rule.profile}:execute:$digest:${clock.instant().epochSecond}:${UUID.randomUUID()}")
        }
    }

    fun bind(
        config: IntegrationConfig,
        context: ToolContext,
        configs: List<IntegrationConfig> = emptyList(),
        resolveProfile: (tools.jackson.databind.JsonNode) -> String = { error("Environment plugin not installed") },
    ): ToolContext? {
        val reference = config.environmentName
        val namespace = context.namespaceId
        val rule = if (reference == null) {
            require(rules.none { it.operation == EnvironmentOperation.EXECUTION && it.namespace == namespace && it.integration == config.name }) {
                "An execution-authorized integration requires an explicit environment"
            }
            legacy?.takeIf { it.namespace == namespace && it.integration == config.name } ?: return null
        } else {
            authorize(config, context, configs, EnvironmentOperation.HTTP, resolveProfile)
        }
        require(config.namespaceId == namespace && config.userId == null)
        if (reference == null) require(config.integrationType == "HTTP_API")
        require(config.authSettingName == null && !config.autoGrant && context.agentName == rule.agent)
        val user = requireNotNull(context.userId)
        val case = requireNotNull(context.runCaseId)
        val params = requireNotNull(config.parameters)
        val url = "$origin/services/${rule.profile}/"
        if (reference == null) require(params.path("baseUrl").asString() == url)
        require(!params.has("allowMutations") || params.path("allowMutations").isBoolean && !params.path("allowMutations").asBoolean())
        val access = object : EnvironmentAccess {
            override val gatewayBaseUrl = url
            override fun invoke(): Credential {
                val payload = "env-v1:agentos:manager:$namespace:$user:$case:${rule.profile}:read:${clock.instant().epochSecond}:${UUID.randomUUID()}"
                val token = sign(payload)
                return Credential(userId = user, authSettingId = config.metadata.id, credentialType = CredentialType.BEARER_TOKEN,
                    data = mapOf("token" to token))
            }
        }
        return context.copy(authSettingName = null, credentialProvider = access)
    }

    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(EnvironmentGrant::class.java)

        /** Parse atomically. Never log the offending text, key material or raw parser exception. */
        internal fun parsePolicy(lines: List<String>): Set<Rule> = buildSet {
            lines.forEachIndexed { index, raw ->
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith('#')) return@forEachIndexed
                val fields = line.split('|').map(String::trim)
                val location = "policy line ${index + 1}"
                require(fields.size in 4..5 && fields.none { it.isBlank() }) { "$location: expected namespace|integration|profile|agent[|EXECUTION]" }
                val operation = when (fields.getOrNull(4)) {
                    null, "HTTP" -> EnvironmentOperation.HTTP
                    "EXECUTION" -> EnvironmentOperation.EXECUTION
                    else -> throw IllegalArgumentException("$location: unknown operation")
                }
                val namespace = runCatching { UUID.fromString(fields[0]) }.getOrNull()
                require(namespace != null && namespace.toString().equals(fields[0], ignoreCase = true)) {
                    "$location: invalid namespace UUID"
                }
                require(fields[2].matches(Regex("[a-z][a-z0-9-]{0,40}"))) { "$location: invalid profile" }
                add(Rule(namespace, fields[1], fields[2], fields[3], operation))
            }
        }

        fun fromEnvironment(
            env: Map<String, String> = System.getenv(),
            warn: (String) -> Unit = { log.warn("Environment access disabled: {}", it) },
        ): EnvironmentGrant? {
            val policy = env["AGENTOS_ENV_POLICY_FILE"]
            val file = env["AGENTOS_ENV_SIGNING_FILE"]
            if (file == null && policy == null) return null
            var stage = "missing or invalid signing key"
            return try {
                val path = Path.of(requireNotNull(file))
                require(path.isAbsolute)
                val key = KeyFactory.getInstance("Ed25519").generatePrivate(PKCS8EncodedKeySpec(Files.readAllBytes(path)))
                val gateway = env["AGENTOS_ENV_GATEWAY"] ?: "http://127.0.0.1:7700"
                if (policy != null) {
                    stage = "policy file must be absolute and readable"
                    val source = Path.of(policy)
                    require(source.isAbsolute)
                    val lines = Files.readAllLines(source)
                    val rules = try { parsePolicy(lines) } catch (e: IllegalArgumentException) {
                        warn(e.message ?: "invalid policy")
                        return null
                    }
                    stage = "invalid gateway origin"
                    EnvironmentGrant(rules, key, gateway = gateway)
                } else {
                    stage = "missing or invalid legacy binding or gateway; configure a policy instead"
                    fun setting(name: String) = env.getValue("AGENTOS_ENV_$name")
                    val legacy = Rule(UUID.fromString(setting("NAMESPACE")), setting("INTEGRATION"), setting("PROFILE"), setting("AGENT"))
                    EnvironmentGrant(emptySet(), key, gateway = gateway, legacy = legacy)
                }
            } catch (_: Exception) {
                warn(stage)
                null
            }
        }
    }
}
