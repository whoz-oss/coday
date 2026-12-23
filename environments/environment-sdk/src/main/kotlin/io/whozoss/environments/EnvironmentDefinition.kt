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

enum class Capability { HTTP, EXECUTION }

/** Optional, synchronous execution capability. Terminate all descendants before returning. */
interface ExecutionProvider {
    fun execute(key: EnvironmentKey, command: WorkspaceCommand): WorkspaceOutput
}

data class WorkspaceCommand(val command: String, val directory: String, val timeoutSeconds: Long) {
    init {
        require(command.isNotBlank() && command.length <= 16384 && '\u0000' !in command)
        require(directory.length <= 512 && directory.matches(Regex("/workspace(?:/[A-Za-z0-9_-]+)*")))
        require(timeoutSeconds in 1L..60L)
    }
}

data class WorkspaceOutput(val exitCode: Int, val stdout: String, val stderr: String, val timedOut: Boolean)

/** One capability per profile. Existing profiles remain HTTP only. */
data class EnvironmentDefinition(
    val port: Int?,
    val readinessPath: String = "/",
    val idleWhenNull: String? = null,
    val options: Map<String, String> = emptyMap(),
    val timeoutSeconds: Int = 60,
    val idleMinutes: Long? = null,
    val stopGraceSeconds: Long = 30,
    val httpBasePath: String? = null,
    val allowWrites: Boolean = false,
    val capability: Capability = Capability.HTTP,
) {
    init {
        if (capability == Capability.EXECUTION) {
            require(httpBasePath == null && !allowWrites && idleMinutes == null && idleWhenNull == null && port == null)
        } else require(port != null && port in 1..65535)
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
