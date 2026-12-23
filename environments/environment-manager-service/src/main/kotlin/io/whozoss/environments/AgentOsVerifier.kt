package io.whozoss.environments

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Clock
import java.util.Base64
import java.util.UUID

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = ["control.agentos"], havingValue = "true")
internal class AgentOsConfiguration {
    @Bean fun agentOsVerifier(config: EnvironmentCatalogue): AccessVerifier {
        require(config.catalogue.values.all { !it.allowWrites }) { "Pilot grants are read-only" }
        val encoded = Base64.getDecoder().decode(requireNotNull(System.getenv("ENV_VERIFY_KEY")))
        return AgentOsVerifier(KeyFactory.getInstance("Ed25519").generatePublic(X509EncodedKeySpec(encoded)))
    }
}

/** Local pilot only. Each verification checks the profile and 120-second lifetime, including renewals. */
internal class AgentOsVerifier(private val key: PublicKey, private val clock: Clock = Clock.systemUTC()) : AccessVerifier {
    override fun verify(authorization: String, profile: String): Principal? {
        if (!authorization.startsWith("Bearer ") || authorization.length > 1024) return null
        return try {
            val parts = authorization.removePrefix("Bearer ").split('.')
            if (parts.size != 2) return null
            val payload = Base64.getUrlDecoder().decode(parts[0])
            val verifier = Signature.getInstance("Ed25519")
            verifier.initVerify(key)
            verifier.update(payload)
            if (!verifier.verify(Base64.getUrlDecoder().decode(parts[1]))) return null
            val fields = payload.toString(Charsets.UTF_8).split(':')
            if (fields.size != 10 || fields.take(3) != listOf("env-v1", "agentos", "manager") ||
                fields[6] != profile || fields[7] != "read") return null
            val now = clock.instant().epochSecond
            if (fields[8].toLong() !in (now - 119)..now) return null
            UUID.fromString(fields[5])
            UUID.fromString(fields[9])
            Principal(UUID.fromString(fields[3]), UUID.fromString(fields[4]))
        } catch (_: Exception) { null }
    }
}
