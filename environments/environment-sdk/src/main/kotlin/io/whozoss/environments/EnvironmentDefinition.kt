package io.whozoss.environments

import java.util.UUID
import java.time.Duration
import java.net.URI
import org.pf4j.ExtensionPoint

private val path = Regex("/[a-zA-Z0-9_./-]*")

data class Principal(val namespaceId: UUID, val userId: UUID)
data class EnvironmentKey(val installation: UUID, val profile: String, val principal: Principal) {
    fun resource(): String {
        val tuple = "$installation:$profile:${principal.namespaceId}:${principal.userId}"
        return "env-${UUID.nameUUIDFromBytes(tuple.toByteArray())}"
    }
}

data class ProviderContext(val installation: UUID, val catalogue: Map<String, EnvironmentDefinition>)

interface EnvironmentRuntime {
    /** Inventory errors must propagate, never mean empty. */
    fun runningKeys(): Set<EnvironmentKey>
    fun ensureRunning(key: EnvironmentKey)
    fun stopKeepingVolume(key: EnvironmentKey, grace: Duration)
}

fun interface ProbeTransport {
    /** Only complete HTTP 200 responses are successful. Null means not ready. */
    fun read(key: EnvironmentKey, definition: EnvironmentDefinition): String?
}

fun interface PrivateOrigin { fun resolve(key: EnvironmentKey): URI }

interface EnvironmentProvider : EnvironmentRuntime, ProbeTransport, PrivateOrigin, AutoCloseable {
    override fun close() = Unit
}

/** PF4J boundary. Options contain only the selected provider's configuration. */
interface EnvironmentProviderFactory : ExtensionPoint {
    fun create(context: ProviderContext, options: Map<String, String>): EnvironmentProvider
}

/** MVP: personal HTTP services, optional persistent storage, manual or JSON activity check. */
data class EnvironmentDefinition(
    val port: Int,
    val readinessPath: String,
    val idleWhenNull: String? = null,
    val options: Map<String, String> = emptyMap(),
    val timeoutSeconds: Int = 60,
    val idleMinutes: Long? = null,
    val stopGraceSeconds: Long = 30,
    val httpBasePath: String? = null,
    val allowWrites: Boolean = false,
) {
    init {
        require(port in 1..65535)
        require(httpBasePath == null || httpBasePath.matches(Regex("/(?:[A-Za-z0-9_-]+/)*"))) {
            "HTTP base path must be absolute and end with /"
        }
        require(!allowWrites || httpBasePath != null)
        require(idleMinutes == null || (idleMinutes in 1L..525600L && idleWhenNull != null)) {
            "Automatic stop requires a positive idle interval and an activity probe"
        }
        require(stopGraceSeconds in 1L..35L)
        require(path.matches(readinessPath) && ".." !in readinessPath)
        require(idleWhenNull == null || idleWhenNull.isNotBlank())
        require(timeoutSeconds in 1..300)
    }
}
