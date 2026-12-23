package io.whozoss.environments

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.context.annotation.Bean
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration
import java.util.UUID
import kotlin.test.*

/** Shared black-box checks; only the test harness knows the provider resource IDs. */
internal fun verifyProviderContract(
    first: EnvironmentKey,
    second: EnvironmentKey,
    acquire: (EnvironmentKey) -> Unit,
    identity: (EnvironmentKey) -> String,
) {
    acquire(first)
    val id = identity(first)
    assertTrue(id.isNotBlank())
    acquire(first)
    assertEquals(id, identity(first))
    acquire(second)
    assertTrue(identity(second).isNotBlank())
    assertNotEquals(id, identity(second))
    assertEquals(id, identity(first))
}

internal class FakeProvider : EnvironmentRuntime, ProbeTransport {
    val instances = mutableMapOf<EnvironmentKey, UUID>()
    var response: String? = "{}"
    override fun runningKeys() = instances.keys.toSet()
    override fun ensureRunning(key: EnvironmentKey) { instances.getOrPut(key) { UUID.randomUUID() } }
    override fun stopKeepingVolume(key: EnvironmentKey, grace: Duration) { instances.remove(key) }
    override fun read(key: EnvironmentKey, definition: EnvironmentDefinition) = response
}

class ProviderContractTest {
    private val installation = UUID.randomUUID()
    private val alice = Principal(UUID.randomUUID(), UUID.randomUUID())
    private val first = EnvironmentKey(installation, "example", alice)
    private val second = first.copy(principal = alice.copy(userId = UUID.randomUUID()))

    @Test fun `only an explicit null in a complete activity response permits idle stop`() {
        val probe = ActivityProbe(ObjectMapper())
        for (body in listOf(null, "", "{", "{}", "{\"task\":false}", "{\"task\":null} garbage")) {
            assertEquals(ActivityState.UNKNOWN, probe.evaluate(body, "task"))
        }
        assertEquals(ActivityState.UNKNOWN, probe.evaluate("{\"task\":null}", null))
        assertEquals(ActivityState.BUSY, probe.evaluate("{\"task\":{}}", "task"))
        assertEquals(ActivityState.IDLE, probe.evaluate("{\"task\":null}", "task"))
    }

    @Test fun `a test provider supports the same manager`() {
        val provider = FakeProvider()
        val catalogue = EnvironmentCatalogue(installation, "fake", mapOf(
            "example" to EnvironmentDefinition(8080, "/status", idleWhenNull = "task"),
        ))
        val backend = ProbedBackend(provider, provider, ActivityProbe(ObjectMapper()), catalogue)
        val manager = EnvironmentManager(installation, backend)
        verifyProviderContract(first, second,
            { key -> manager.use(key.profile, key.principal) { assertEquals(key, it) } },
            { key -> provider.instances.getValue(key).toString() },
        )
        assertFailsWith<NoSuchElementException> { backend.ensureReady(first.copy(profile = "missing")) }
        assertFailsWith<IllegalArgumentException> { backend.ensureReady(first.copy(installation = UUID.randomUUID())) }
        assertEquals(2, provider.instances.size)
        fun stop() = manager.stopIfIdle(first, Duration.ZERO, Duration.ofSeconds(30))
        for (body in listOf(null, "{}", "{\"task\":{}}")) {
            provider.response = body
            assertFalse(stop())
        }
        provider.response = """{"task":null}"""
        assertTrue(stop())
        assertEquals(setOf(second), provider.instances.keys)
    }

    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    internal class TestBeans {
        @Bean fun mapper() = ObjectMapper()
    }

    @org.springframework.boot.test.context.TestConfiguration(proxyBeanMethods = false)
    internal class FakeBeans {
        @Bean fun fakeRuntime() = FakeProvider()
    }

    @Test fun `Spring selects only the requested provider with no fallback`() {
        val runner = ApplicationContextRunner()
            .withUserConfiguration(ManagerConfiguration::class.java, TestBeans::class.java)
            .withPropertyValues("manager.installation=$installation", "manager.catalogue.example.port=8080",
                "manager.catalogue.example.readiness-path=/status")
        runner.withPropertyValues("manager.backend=fake").withUserConfiguration(FakeBeans::class.java).run { ctx ->
            assertNull(ctx.startupFailure)
            assertSame<Any>(ctx.getBean(EnvironmentRuntime::class.java), ctx.getBean(ProbeTransport::class.java))
            assertEquals(first, ctx.getBean(EnvironmentManager::class.java).use("example", alice) { it })
        }
        runner.withUserConfiguration(ProviderConfiguration::class.java)
            .withPropertyValues("manager.backend=fixture", "manager.plugins-directory=${System.getProperty("fixture.dir")}",
                "manager.catalogue.workspace.capability=EXECUTION", "manager.catalogue.workspace.options.user=1000:1000")
            .run { ctx ->
                assertNull(ctx.startupFailure)
                assertEquals(Capability.EXECUTION, ctx.getBean(EnvironmentCatalogue::class.java).catalogue.getValue("workspace").capability)
                assertEquals(first, ctx.getBean(EnvironmentManager::class.java).use("example", alice) { it })
            }
        runner.withUserConfiguration(ProviderConfiguration::class.java)
            .withPropertyValues("manager.backend=unsupported", "manager.plugins-directory=build/no-providers")
            .run { ctx -> assertNotNull(ctx.startupFailure) }
    }
}
