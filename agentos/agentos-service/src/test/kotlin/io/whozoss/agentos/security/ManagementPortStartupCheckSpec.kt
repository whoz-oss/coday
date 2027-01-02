package io.whozoss.agentos.security

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.springframework.boot.test.context.runner.ApplicationContextRunner

/** The startup check of a management server on its own port: loopback only, unless the mode is `auth`. */
class ManagementPortStartupCheckSpec :
    StringSpec({
        val local = SecurityConfigProperties(mode = SecurityMode.LOCAL)
        val auth = SecurityConfigProperties(mode = SecurityMode.AUTH, gatewayToken = "x".repeat(SecurityConfigProperties.MIN_GATEWAY_TOKEN_LENGTH))

        "the management endpoints on the main port need no check of their own" {
            listOf(null, "", " ", "-1").forEach { port ->
                SecurityConfiguration.checkManagementSafe(local, port, null)
                SecurityConfiguration.checkManagementSafe(local, port, "0.0.0.0")
            }
        }

        "a separate port on a loopback address is accepted in local mode" {
            listOf("127.0.0.1", "::1", "localhost").forEach { address ->
                SecurityConfiguration.checkManagementSafe(local, "9090", address)
            }
        }

        "a separate port on a non-loopback or unset address is refused in local mode" {
            listOf(null, "", "0.0.0.0", "192.168.1.10", "::").forEach { address ->
                val failure = shouldThrow<IllegalStateException> { SecurityConfiguration.checkManagementSafe(local, "9090", address) }
                failure.message shouldContain "management.server.address"
            }
        }

        "a separate port on any address is accepted in auth mode" {
            listOf(null, "0.0.0.0", "127.0.0.1").forEach { address ->
                SecurityConfiguration.checkManagementSafe(auth, "9090", address)
            }
        }

        "the application fails to start with a separate port on a non-loopback address in local mode" {
            ApplicationContextRunner()
                .withUserConfiguration(SecurityConfiguration::class.java)
                .withPropertyValues(
                    "agentos.security.mode=local",
                    "server.address=127.0.0.1",
                    "management.server.port=9090",
                    "management.server.address=0.0.0.0",
                ).run { context -> context.startupFailure.shouldNotBeNull() }
        }

        "the application starts with a separate port on a loopback address in local mode" {
            ApplicationContextRunner()
                .withUserConfiguration(SecurityConfiguration::class.java)
                .withPropertyValues(
                    "agentos.security.mode=local",
                    "server.address=127.0.0.1",
                    "management.server.port=9090",
                    "management.server.address=127.0.0.1",
                ).run { context -> (context.startupFailure == null) shouldBe true }
        }
    })
