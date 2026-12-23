package io.whozoss.environments

import org.pf4j.ClassLoadingStrategy
import org.pf4j.JarPluginLoader
import org.pf4j.JarPluginManager
import org.pf4j.PluginClassLoader
import org.pf4j.PluginDescriptor
import org.pf4j.PluginLoader
import org.pf4j.PluginState
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

/** One operator-installed, trusted JAR. Never scan or start unrelated plugins. */
internal class ProviderPlugins(private val directory: Path) : AutoCloseable {
    // Share SDK class identity with the host, as in AgentOS's APD loader.
    private val plugins = object : JarPluginManager(directory) {
        override fun createPluginLoader(): PluginLoader {
            val host = this
            return object : JarPluginLoader(host) {
                override fun loadPlugin(pluginPath: Path, pluginDescriptor: PluginDescriptor): ClassLoader =
                    PluginClassLoader(host, pluginDescriptor, ProviderPlugins::class.java.classLoader, ClassLoadingStrategy.APD)
                        .apply { addFile(pluginPath.toFile()) }
            }
        }
    }

    fun load(id: String): EnvironmentProviderFactory {
        require(id.matches(Regex("[a-z][a-z0-9-]{0,40}")))
        val file = directory.resolve("$id.jar")
        require(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) { "Missing environment provider: $file" }
        check(plugins.loadPlugin(file) == id) { "Provider ID mismatch: $id" }
        check(plugins.startPlugin(id) == PluginState.STARTED) { "Cannot start provider: $id" }
        return plugins.getExtensions(EnvironmentProviderFactory::class.java, id).singleOrNull()
            ?: error("Expected exactly one EnvironmentProviderFactory for $id")
    }

    override fun close() {
        try { plugins.stopPlugins() } finally { plugins.unloadPlugins() }
    }
}

@Configuration(proxyBeanMethods = false)
internal class ProviderConfiguration {
    @Bean(destroyMethod = "close")
    fun providerPlugins(config: EnvironmentCatalogue) = ProviderPlugins(Path.of(config.pluginsDirectory).toAbsolutePath())

    @Bean(destroyMethod = "close")
    fun environmentProvider(plugins: ProviderPlugins, config: EnvironmentCatalogue, environment: Environment): EnvironmentProvider {
        val options = Binder.get(environment)
            .bind("providers.${config.backend}", Bindable.mapOf(String::class.java, String::class.java))
            .orElse(emptyMap())
        val factory = plugins.load(config.backend)
        val provider = factory.create(ProviderContext(config.installation, config.catalogue), options)
        org.slf4j.LoggerFactory.getLogger(javaClass).info("Started PF4J environment provider {}", config.backend)
        return provider
    }
}
