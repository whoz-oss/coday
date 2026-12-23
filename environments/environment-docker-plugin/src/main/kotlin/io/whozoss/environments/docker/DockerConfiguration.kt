package io.whozoss.environments.docker

import com.fasterxml.jackson.databind.ObjectMapper
import io.whozoss.environments.EnvironmentProvider
import io.whozoss.environments.EnvironmentProviderFactory
import io.whozoss.environments.ProviderContext
import org.pf4j.Extension
import org.pf4j.Plugin

class DockerPlugin : Plugin()

internal data class DockerSettings(val helperImage: String, val images: Map<String, String>, val gateway: String? = null) {
    init {
        require(gateway == null || gateway.matches(Regex("[a-z][a-z0-9-]{0,60}")))
        val localId = Regex("sha256:[a-f0-9]{64}")
        require(localId.matches(helperImage) && images.values.all(localId::matches)) { "Expected immutable local image IDs" }
    }
}

@Extension
class DockerProviderFactory : EnvironmentProviderFactory {
    override fun create(context: ProviderContext, options: Map<String, String>): EnvironmentProvider {
        context.catalogue.values.forEach { DockerProfile(it.options) }
        val images = context.catalogue.keys.associateWith { options.getValue("images.$it") }
        val allowed = images.keys.map { "images.$it" }.toSet() + setOf("gateway", "helper-image")
        require(allowed.containsAll(options.keys)) { "Unexpected Docker provider settings" }
        val settings = DockerSettings(options.getValue("helper-image"), images, options["gateway"])
        return DockerEnvironmentBackend(DockerCli(), ObjectMapper(), context, settings)
    }
}
