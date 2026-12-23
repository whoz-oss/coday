package io.whozoss.environments

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController

fun main(args: Array<String>) { runApplication<Application>(*args) }

internal fun interface AccessVerifier {
    fun verify(authorization: String, profile: String): Principal?
    fun verifyExecution(authorization: String, profile: String, body: ByteArray): Principal? = null
}

@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
internal class Application

@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(EnvironmentCatalogue::class)
internal class ManagerConfiguration {
    @Bean
    @org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["control.agentos"], havingValue = "false", matchIfMissing = true)
    @ConditionalOnMissingBean(AccessVerifier::class)
    fun denyByDefault() = AccessVerifier { _, _ -> null }

    @Bean
    fun backend(runtime: EnvironmentRuntime, transport: ProbeTransport, mapper: ObjectMapper, config: EnvironmentCatalogue): EnvironmentBackend =
        ProbedBackend(runtime, transport, ActivityProbe(mapper), config)

    @Bean
    fun manager(backend: EnvironmentBackend, config: EnvironmentCatalogue) =
        EnvironmentManager(config.installation, backend, maxRunning = config.maxRunning, maxPerUser = config.maxPerUser)
}

@org.springframework.stereotype.Component
internal class IdleScanner(private val manager: EnvironmentManager, private val config: EnvironmentCatalogue) {
    private val log = org.slf4j.LoggerFactory.getLogger(javaClass)

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60_000)
    fun scan() {
        if (config.catalogue.values.none { it.idleMinutes != null }) return
        try {
            manager.sweep(config.catalogue)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (e: Exception) {
            log.warn("Environment inventory unavailable ({}); skipping sweep", e.javaClass.simpleName)
        }
    }
}

@RestController
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = ["control.enabled"], havingValue = "false", matchIfMissing = true)
internal class EnvironmentGateway(
    private val verifier: AccessVerifier,
    private val manager: EnvironmentManager,
    private val backend: EnvironmentBackend,
    private val config: EnvironmentCatalogue,
) {
    @GetMapping("/health")
    fun health() = mapOf("status" to "up")

    @GetMapping("/environments/{profile}/state")
    fun state(@PathVariable("profile") profile: String,
              @RequestHeader("Authorization", required = false) authorization: String?): ResponseEntity<*> {
        val principal = authorization?.let { verifier.verify(it, profile) } ?: return ResponseEntity.status(401).build<Void>()
        if (profile !in config.catalogue) return ResponseEntity.notFound().build<Void>()
        return try {
            ResponseEntity.ok(manager.use(profile, principal) { key -> mapOf("activity" to backend.activity(key)) })
        } catch (_: CapacityExceeded) {
            ResponseEntity.status(429).body(mapOf("error" to "capacity_exceeded"))
        } catch (_: ReadinessTimeout) {
            ResponseEntity.status(503).body(mapOf("error" to "readiness_timeout"))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ResponseEntity.status(503).build<Void>()
        } catch (_: Exception) {
            ResponseEntity.status(503).build<Void>()
        }
    }
}
