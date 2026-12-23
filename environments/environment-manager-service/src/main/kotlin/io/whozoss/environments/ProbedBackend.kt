package io.whozoss.environments

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import java.time.Duration

internal class ProbedBackend(
    private val runtime: EnvironmentRuntime,
    private val transport: ProbeTransport,
    private val activityProbe: ActivityProbe,
    private val config: EnvironmentCatalogue,
) : EnvironmentBackend {
    private fun definition(key: EnvironmentKey): EnvironmentDefinition {
        require(key.installation == config.installation)
        return config.catalogue.getValue(key.profile)
    }

    override fun runningKeys(): Set<EnvironmentKey> = runtime.runningKeys()

    override fun ensureReady(key: EnvironmentKey) {
        val definition = definition(key)
        require(definition.capability == Capability.HTTP)
        runtime.ensureRunning(key)
        val start = System.nanoTime()
        val timeout = Duration.ofSeconds(definition.timeoutSeconds.toLong()).toNanos()
        do {
            if (transport.read(key, definition) != null) return
            Thread.sleep(500)
        } while (System.nanoTime() - start < timeout)
        throw ReadinessTimeout()
    }

    override fun activity(key: EnvironmentKey): ActivityState {
        val definition = definition(key)
        val field = definition.idleWhenNull ?: return ActivityState.UNKNOWN
        return try {
            activityProbe.evaluate(transport.read(key, definition), field)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ActivityState.UNKNOWN
        } catch (_: Exception) {
            ActivityState.UNKNOWN
        }
    }

    override fun stopKeepingVolume(key: EnvironmentKey, grace: Duration) {
        definition(key)
        runtime.stopKeepingVolume(key, grace)
    }
}

internal class ActivityProbe(mapper: ObjectMapper) {
    private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
    fun evaluate(body: String?, field: String?): ActivityState {
        if (field == null || body.isNullOrBlank()) return ActivityState.UNKNOWN
        val value = try {
            reader.readTree(body)?.get(field) ?: return ActivityState.UNKNOWN
        } catch (_: com.fasterxml.jackson.core.JsonProcessingException) {
            return ActivityState.UNKNOWN
        }
        return when {
            value.isNull -> ActivityState.IDLE
            value.isObject -> ActivityState.BUSY
            else -> ActivityState.UNKNOWN
        }
    }
}
