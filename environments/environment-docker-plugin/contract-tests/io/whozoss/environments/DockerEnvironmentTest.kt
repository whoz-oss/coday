package io.whozoss.environments

import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Path
import org.junit.jupiter.api.Tag
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.io.FileSystemResource
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.time.Duration
import java.util.UUID
import kotlin.test.*

class DockerEnvironmentTest {
    private val mapper = ObjectMapper()

    @Tag("provider")
    @Test fun `two owners through MVC and real local containers`() {
        val docker = FixtureDocker()
        val plugins = ProviderPlugins(Path.of(System.getProperty("plugin.dir")))
        val factory = plugins.load("docker")
        val helper = docker.run("image", "inspect", "-f", "{{.Id}}", "alpine:latest")
        val file = requireNotNull(System.getenv("ENV_TEST_CATALOGUE"))
        val env = StandardEnvironment()
        YamlPropertySourceLoader().load("test", FileSystemResource(file)).forEach { env.propertySources.addLast(it) }
        ConfigurationPropertySources.attach(env)
        val definition = Binder.get(env).bind("manager.catalogue.$profile", EnvironmentDefinition::class.java).get()
        val image = env.getRequiredProperty("providers.docker.images.$profile")
        require(definition.options["volume-path"] != null)
        val installation = UUID.randomUUID()
        val config = EnvironmentCatalogue(installation, "docker", mapOf(profile to definition))
        val namespace = UUID.randomUUID()
        val users = listOf("alice", "bob").associateWith { Principal(namespace, UUID.randomUUID()) }
        val keys = users.values.map { EnvironmentKey(installation, profile, it) }
        val properties = org.springframework.mock.env.MockEnvironment()
            .withProperty("providers.docker.helper-image", helper)
            .withProperty("providers.docker.images.$profile", image)
        val options = Binder.get(properties).bind("providers.docker",
            org.springframework.boot.context.properties.bind.Bindable.mapOf(String::class.java, String::class.java)).get()
        fun newProvider() = factory.create(ProviderContext(installation, config.catalogue), options)
        if (definition.capability == Capability.EXECUTION) {
            plugins.use {
                newProvider().use { runtime ->
                    val executor = runtime as ExecutionProvider
                    fun execute(key: EnvironmentKey, text: String, seconds: Long = 10) =
                        executor.execute(key, WorkspaceCommand(text, "/workspace", seconds))
                    try {
                        val check = execute(keys.first(), "pwd; id -u; test ! -S /var/run/docker.sock && echo isolated")
                        assertEquals(0, check.exitCode)
                        assertEquals(listOf("/workspace", definition.options.getValue("user").substringBefore(':'), "isolated"), check.stdout.trim().lines())
                        assertEquals(0, execute(keys.first(), "echo persisted > marker").exitCode)
                        assertEquals("persisted", execute(keys.first(), "cat marker").stdout.trim())
                        assertEquals(0, execute(keys.last(), "test ! -e marker").exitCode)
                        assertEquals(7, execute(keys.first(), "exit 7").exitCode)
                        assertTrue(execute(keys.first(), "sleep 10", 1).timedOut)
                        assertTrue(runtime.runningKeys().isEmpty())
                    } finally {
                        for (key in keys) {
                            val volume = "work-${key.resource()}"
                            if (docker.run("volume", "ls", "-q", "--filter", "label=io.whozoss.environment=$volume") == volume) {
                                docker.run("volume", "rm", volume)
                            }
                        }
                    }
                }
            }
            return
        }
        require(definition.idleWhenNull != null)
        val runtime = newProvider()
        val backend = ProbedBackend(runtime, runtime, ActivityProbe(mapper), config)
        val manager = EnvironmentManager(installation, backend)
        val gateway = EnvironmentGateway(AccessVerifier { token, requested -> users[token]?.takeIf { requested == profile } }, manager, backend, config)
        val mvc = MockMvcBuilders.standaloneSetup(gateway).build()
        val path = "/environments/$profile/state"
        fun id(key: EnvironmentKey) = docker.run("ps", "-aq", "--no-trunc", "--filter", "label=io.whozoss.environment=${key.resource()}")
        fun call(user: String) { mvc.perform(get(path).header("Authorization", user)).andExpect(status().isOk) }
        fun remove(key: EnvironmentKey) {
            val cid = id(key)
            if (cid.isNotBlank()) {
                docker.run("stop", "-t", "30", cid)
                docker.run("rm", cid)
            }
        }
        fun marker(key: EnvironmentKey, value: String? = null): String {
            val storage = "type=volume,src=${key.resource()},dst=/test"
            val args = listOf("run", "--rm", "--pull=never", "--network=none", "--cap-drop=ALL", "--user=${definition.options.getValue("user")}", "--mount", storage, helper)
            if (value != null) return docker.run(*(args + listOf("touch", "/test/marker-$value")).toTypedArray())
            return docker.run(*(args + listOf("ls", "-1", "/test")).toTypedArray()).lines()
                .single { it.startsWith("marker-") }.removePrefix("marker-")
        }
        try {
            mvc.perform(get(path).header("X-User-Id", "alice")).andExpect(status().isUnauthorized)
            assertTrue(keys.all { id(it).isEmpty() })
            verifyProviderContract(keys.first(), keys.last(), { key ->
                call(users.entries.single { it.value == key.principal }.key)
            }, ::id)
            val first = id(keys.first())
            val recovered = newProvider()
            assertEquals(keys.toSet(), recovered.runningKeys())
            assertEquals(ActivityState.IDLE, ProbedBackend(recovered, recovered, ActivityProbe(mapper), config).activity(keys.first()))
            recovered.close()
            assertEquals(first, id(keys.first()))
            for ((index, key) in keys.withIndex()) {
                assertTrue(manager.stopIfIdle(key, Duration.ZERO, Duration.ofSeconds(30)))
                marker(key, index.toString())
            }
            remove(keys.first())
            call("alice")
            assertNotEquals(first, id(keys.first()))
            assertTrue(manager.stopIfIdle(keys.first(), Duration.ZERO, Duration.ofSeconds(30)))
            keys.forEachIndexed { index, key -> assertEquals(index.toString(), marker(key)) }
        } finally {
            runtime.close()
            plugins.close()
            for (key in keys) {
                remove(key)
                val volume = docker.run("volume", "ls", "-q", "--filter", "label=io.whozoss.environment=${key.resource()}")
                if (volume == key.resource()) docker.run("volume", "rm", volume)
            }
        }
    }

    private val profile = requireNotNull(System.getenv("ENV_TEST_PROFILE"))
}
