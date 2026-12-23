package io.whozoss.environments

import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.test.*

class ProviderPluginTest {
    @Test fun `external fixture is loaded only by PF4J and isolates owners`() {
        ProviderPlugins(Path.of(System.getProperty("fixture.dir"))).use { plugins ->
            val factory = plugins.load("fixture")
            assertTrue(factory.javaClass.classLoader is org.pf4j.PluginClassLoader)
            val context = ProviderContext(UUID.randomUUID(), mapOf("example" to EnvironmentDefinition(8080, "/status")))
            val ns = UUID.randomUUID()
            fun key() = EnvironmentKey(context.installation, "example", Principal(ns, UUID.randomUUID()))
            val first = key()
            val second = key()
            factory.create(context, emptyMap()).use { provider ->
                verifyProviderContract(first, second, provider::ensureRunning) { provider.resolve(it).toString() }
                assertEquals(setOf(first, second), provider.runningKeys())
                provider.stopKeepingVolume(first, Duration.ofSeconds(1))
                assertEquals(setOf(second), provider.runningKeys())
            }
        }
    }

    @Test fun `only the selected jar is used and a renamed provider is rejected`(@org.junit.jupiter.api.io.TempDir dir: Path) {
        val fixture = Path.of(System.getProperty("fixture.dir"), "fixture.jar")
        java.nio.file.Files.copy(fixture, dir.resolve("fixture.jar"))
        java.nio.file.Files.writeString(dir.resolve("unrelated.jar"), "not a plugin")
        ProviderPlugins(dir).use { plugins ->
            assertTrue(plugins.load("fixture").javaClass.classLoader is org.pf4j.PluginClassLoader)
        }
        java.nio.file.Files.copy(fixture, dir.resolve("other.jar"))
        ProviderPlugins(dir).use { plugins ->
            assertFailsWith<IllegalStateException> { plugins.load("other") }
        }
    }

    @Test fun `unavailable providers and paths never fall back`() {
        ProviderPlugins(Path.of("build", "empty-plugin-test")).use { plugins ->
            assertFailsWith<IllegalArgumentException> { plugins.load("../fixture") }
            assertFailsWith<IllegalArgumentException> { plugins.load("uninstalled") }
        }
    }
}
