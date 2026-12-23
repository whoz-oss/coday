package io.whozoss.agentos.version

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.info.BuildProperties
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@Schema(name = "AgentosVersion")
data class AgentosVersion(
    @field:Schema(
        description = "Deployed AgentOS release version or null if none",
        types = ["string", "null"],
    )
    val version: String?,
)

/**
 * Tells any signed-in client which AgentOS release it talks to, for display and support requests. Read-only.
 *
 * The value is the `build.version` of the Spring Boot build info, i.e. the project version that the release
 * pipeline stamps. The build info is absent when the service runs without the Gradle build (from an IDE for
 * example): the version is then null, never an empty string. The answer is sent with `no-cache` so that a client
 * reloaded after a deployment reads the new release rather than a stale HTTP cache entry.
 */
@RestController
@RequestMapping("/api/version", produces = [MediaType.APPLICATION_JSON_VALUE])
class VersionController(
    buildProperties: ObjectProvider<BuildProperties>,
) {
    private val version: String? = buildProperties.getIfAvailable()?.version?.takeIf { it.isNotBlank() }

    @GetMapping
    @PreAuthorize("isAuthenticated()")
    @Operation(operationId = "getVersion")
    fun getVersion(): ResponseEntity<AgentosVersion> =
        ResponseEntity.ok().cacheControl(CacheControl.noCache()).body(AgentosVersion(version))
}
