package io.whozoss.environments

import org.springframework.boot.context.properties.ConfigurationProperties
import java.util.UUID

@ConfigurationProperties("manager", ignoreUnknownFields = false)
internal data class EnvironmentCatalogue(
    val installation: UUID,
    val backend: String,
    val catalogue: Map<String, EnvironmentDefinition>,
    val maxRunning: Int = 16,
    val maxPerUser: Int = 4,
    val pluginsDirectory: String = "plugins",
) {
    init {
        require(maxRunning > 0 && maxPerUser > 0)
        val valid = Regex("[a-z][a-z0-9-]{0,40}")
        require(valid.matches(backend) && pluginsDirectory.isNotBlank())
        require(catalogue.isNotEmpty() && catalogue.keys.all(valid::matches))
    }
}
