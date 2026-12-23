package io.whozoss.environments

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import java.security.MessageDigest

@RestController
@ConditionalOnProperty(name = ["control.enabled"], havingValue = "true")
internal class ExecutionController(
    private val manager: EnvironmentManager,
    private val config: EnvironmentCatalogue,
    private val verifier: AccessVerifier,
    private val provider: EnvironmentProvider,
    mapper: ObjectMapper,
) {
    private val serviceKey = requireNotNull(System.getenv("ENV_CONTROL_SECRET")).also { require(it.length >= 32) }
    private val reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    @PostMapping(ControlApi.EXECUTIONS + "/{profile}", consumes = ["application/json"])
    fun execute(@PathVariable("profile") profile: String, request: HttpServletRequest): WorkspaceOutput {
        val key = request.getHeaders(ControlApi.SERVICE_HEADER).toList().singleOrNull()
        if (key == null || !MessageDigest.isEqual(key.toByteArray(), serviceKey.toByteArray())) reject(HttpStatus.UNAUTHORIZED)
        val auth = request.getHeaders("Authorization").toList().singleOrNull() ?: reject(HttpStatus.UNAUTHORIZED)
        val bytes = request.inputStream.readNBytes(ControlApi.MAX_COMMAND_BYTES + 1)
        if (bytes.size > ControlApi.MAX_COMMAND_BYTES) reject(HttpStatus.PAYLOAD_TOO_LARGE)
        val owner = verifier.verifyExecution(auth, profile, bytes) ?: reject(HttpStatus.FORBIDDEN)
        val definition = config.catalogue[profile] ?: reject(HttpStatus.FORBIDDEN)
        if (definition.capability != Capability.EXECUTION || provider !is ExecutionProvider) reject(HttpStatus.FORBIDDEN)
        val command = try {
            val node = requireNotNull(reader.readTree(bytes))
            require(node.isObject && node.size() == 3 && node.path("command").isTextual && node.path("directory").isTextual)
            val timeout = node.path("timeoutSeconds")
            require(timeout.isIntegralNumber && timeout.canConvertToLong() && timeout.asLong() <= definition.timeoutSeconds)
            WorkspaceCommand(node.path("command").asText(), node.path("directory").asText(), timeout.asLong())
        } catch (_: Exception) { reject(HttpStatus.BAD_REQUEST) }
        return try {
            manager.execute(profile, owner, command, provider)
        } catch (_: CapacityExceeded) { reject(HttpStatus.TOO_MANY_REQUESTS) }
        catch (_: Exception) { reject(HttpStatus.SERVICE_UNAVAILABLE) }
    }

    private fun reject(status: HttpStatus): Nothing = throw ResponseStatusException(status)
}
