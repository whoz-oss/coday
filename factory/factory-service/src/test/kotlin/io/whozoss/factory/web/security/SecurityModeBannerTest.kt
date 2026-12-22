package io.whozoss.factory.web.security

import io.whozoss.factory.config.FactoryProperties
import io.whozoss.factory.config.SecurityMode
import io.whozoss.factory.web.FakeIdp
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.StandardEnvironment
import org.springframework.core.env.SystemEnvironmentPropertySource
import org.springframework.mock.env.MockEnvironment

class SecurityModeBannerTest {

    private fun banner(
        environment: org.springframework.core.env.Environment = MockEnvironment().withProperty("server.address", "127.0.0.1"),
        mode: SecurityMode = SecurityMode.LOCAL,
        host: String = "127.0.0.1",
        fakeIdpSecret: String = "a-random-test-secret-that-is-not-public",
        gatewayToken: String = "",
    ) = SecurityModeBanner(
        environment,
        FactoryProperties(
            bind = FactoryProperties.Bind(host = host),
            security = FactoryProperties.Security(fakeIdpSecret = fakeIdpSecret, mode = mode, gatewayToken = gatewayToken),
        ),
    )

    @Test
    fun `startup passes without the legacy settings in either mode`() {
        SecurityMode.entries.forEach { mode ->
            assertThatCode { banner(mode = mode).afterPropertiesSet() }.doesNotThrowAnyException()
        }
    }

    @Test
    fun `the legacy property fails startup whatever its value`() {
        listOf("true", "false", "").forEach { value ->
            val env = MockEnvironment().withProperty("factory.security.insecure-mode", value)

            assertThatThrownBy { banner(env).afterPropertiesSet() }
                .describedAs("value '$value'")
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessage(
                    "FACTORY_INSECURE_MODE / factory.security.insecure-mode was removed. " +
                        "Use FACTORY_SECURITY_MODE=local|auth (default local).",
                )
        }
    }

    @Test
    fun `the legacy environment variable fails startup, an explicit false included`() {
        listOf("false", "true").forEach { value ->
            val env = MockEnvironment().withProperty("FACTORY_INSECURE_MODE", value)

            assertThatThrownBy { banner(env).afterPropertiesSet() }
                .describedAs("value '$value'")
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("FACTORY_SECURITY_MODE")
        }
    }

    @Test
    fun `the legacy variable is detected through the real system environment property source`() {
        val env = StandardEnvironment()
        env.propertySources.replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                mapOf("FACTORY_INSECURE_MODE" to "false"),
            ),
        )
        assertThatThrownBy { banner(env).afterPropertiesSet() }.isInstanceOf(IllegalStateException::class.java)

        val relaxed = StandardEnvironment()
        relaxed.propertySources.replace(
            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
            SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                mapOf("FACTORY_SECURITY_INSECURE_MODE" to "true"),
            ),
        )
        assertThatThrownBy { banner(relaxed).afterPropertiesSet() }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `an unrelated property source does not trip the check`() {
        val env = StandardEnvironment()
        env.propertySources.addFirst(MapPropertySource("other", mapOf("factory.security.mode" to "auth", "server.address" to "127.0.0.1")))

        assertThatCode { banner(env).afterPropertiesSet() }.doesNotThrowAnyException()
    }

    @Test
    fun `local mode refuses to start on a non-loopback address`() {
        listOf("0.0.0.0", "192.168.1.10", "").forEach { address ->
            assertThatThrownBy { banner(MockEnvironment().withProperty("server.address", address)).afterPropertiesSet() }
                .describedAs(address)
                .isInstanceOf(IllegalStateException::class.java)
                .hasMessageContaining("loopback")
        }
        assertThatThrownBy { banner(MockEnvironment()).afterPropertiesSet() }.isInstanceOf(IllegalStateException::class.java)
    }

    @Test
    fun `auth mode refuses a public or empty token secret`() {
        listOf("", FakeIdp.DEFAULT_SECRET, "dev-fake-idp-secret-key-change-in-prod-32bytes").forEach { secret ->
            assertThatThrownBy { banner(mode = SecurityMode.AUTH, fakeIdpSecret = secret).afterPropertiesSet() }
                .describedAs(secret)
                .isInstanceOf(IllegalStateException::class.java)
        }
    }

    @Test
    fun `auth mode refuses a short gateway token, accepts none or a long one, on any address`() {
        val anyAddress = MockEnvironment().withProperty("server.address", "0.0.0.0")
        assertThatThrownBy { banner(anyAddress, SecurityMode.AUTH, gatewayToken = "short").afterPropertiesSet() }
            .isInstanceOf(IllegalStateException::class.java)
        assertThatCode { banner(anyAddress, SecurityMode.AUTH).afterPropertiesSet() }.doesNotThrowAnyException()
        assertThatCode { banner(anyAddress, SecurityMode.AUTH, gatewayToken = "g".repeat(32)).afterPropertiesSet() }
            .doesNotThrowAnyException()
    }

    @Test
    fun `loopback detection`() {
        listOf("127.0.0.1", "::1", "[::1]", "localhost", "LOCALHOST", " 127.0.0.1 ").forEach {
            assertThat(SecurityModeBanner.isLoopback(it)).describedAs(it).isTrue()
        }
        listOf("0.0.0.0", "192.168.1.10", "example.com", "::").forEach {
            assertThat(SecurityModeBanner.isLoopback(it)).describedAs(it).isFalse()
        }
    }
}
