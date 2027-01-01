package io.whozoss.agentos.config

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.io.ClassPathResource
import java.nio.file.Files
import java.nio.file.Path

/**
 * Keeps the container image and the service configuration aligned, without needing a Docker daemon: the port the
 * image exposes and probes, the health path, the JDK it runs on, the fixed non-root user and the defaults that
 * stop a container from starting in `local` security mode. `scripts/verify-container.sh` checks the same things
 * on a built image.
 */
class DockerfileAlignmentUnitSpec :
    StringSpec({
        fun locate(relativeToAgentos: String): Path {
            // Gradle runs the tests in the module directory (agentos/agentos-service); an IDE may run them at the root.
            val candidates =
                listOf(
                    Path.of("..", relativeToAgentos),
                    Path.of("agentos", relativeToAgentos),
                    Path.of(relativeToAgentos),
                )
            return candidates.firstOrNull { Files.isRegularFile(it) }
                ?: error("$relativeToAgentos not found from ${Path.of("").toAbsolutePath()}")
        }

        val dockerfile = Files.readString(locate("agentos-service/Dockerfile"))
        val instructions =
            dockerfile
                .replace("\\\n", " ")
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
        val catalog = Files.readString(locate("gradle/libs.versions.toml"))
        val shared = YamlPropertySourceLoader().load("application", ClassPathResource("application.yml")).first()

        val jdkMajor =
            Regex("""(?m)^java\s*=\s*"(\d+)"""").find(catalog)?.groupValues?.get(1)
                ?: error("no `java` version in gradle/libs.versions.toml")
        val servicePort = shared.getProperty("server.port").toString()
        val actuatorBasePath = shared.getProperty("management.endpoints.web.base-path").toString()
        val froms = instructions.filter { it.startsWith("FROM ") }

        "both stages are pinned by digest on the JDK the build uses" {
            froms.size shouldBe 2
            val pinned = Regex("""^FROM eclipse-temurin:$jdkMajor-(jdk|jre)-noble@sha256:[0-9a-f]{64}( AS \w+)?$""")
            froms.forEach { from -> pinned.matches(from) shouldBe true }
            froms[0] shouldContain "-jdk-noble"
            froms[1] shouldContain "-jre-noble"
        }

        "the image exposes the port of the service" {
            instructions.filter { it.startsWith("EXPOSE ") } shouldBe listOf("EXPOSE $servicePort")
        }

        "the health check probes the health endpoint on the service port and base path" {
            val healthcheck = instructions.single { it.startsWith("HEALTHCHECK ") }
            healthcheck shouldContain "CMD curl"
            healthcheck shouldContain "http://localhost:$servicePort$actuatorBasePath/health"
        }

        "the tool of the health check is installed in the runtime stage" {
            val install = instructions.single { it.contains("apt-get install") }
            install shouldContain " curl"
            install shouldContain "--no-install-recommends"
        }

        "the service runs as the fixed non-root user 10001" {
            instructions.filter { it.startsWith("USER ") } shouldBe listOf("USER 10001:10001")
            val user = instructions.single { it.contains("useradd") }
            user shouldContain "--uid 10001"
            user shouldContain "--gid 10001"
            instructions.single { it.contains("groupadd") } shouldContain "--gid 10001"
        }

        "a container cannot start in local security mode by accident" {
            val env = instructions.single { it.startsWith("ENV ") }
            env shouldContain "AGENTOS_SECURITY_MODE=auth"
            env shouldContain "AGENTOS_SERVER_ADDRESS=0.0.0.0"
        }

        "the writable locations are the ones the environment points to, owned by the service user" {
            val env = instructions.single { it.startsWith("ENV ") }
            env shouldContain "AGENTOS_PLUGINS_DIR=/app/plugins/"
            env shouldContain "AGENTOS_PERSISTENCE_DATA_DIR=/app/data/database"
            env shouldContain "AGENTOS_EXCHANGE_MOUNT_ROOT=/app/data/exchange"
            env shouldContain "HOME=/app/data/home"
            val prepare = instructions.single { it.startsWith("RUN mkdir") }
            prepare shouldContain "/app/plugins"
            prepare shouldContain "/app/data/database"
            prepare shouldContain "/app/data/exchange"
            prepare shouldContain "/app/data/home"
            prepare shouldContain "chown -R 10001:10001"
        }

        "the default plugins are built and copied into the image" {
            instructions.any { it.startsWith("RUN") && it.contains("deployPlugins") } shouldBe true
            instructions.any { it.startsWith("COPY --from=builder") && it.contains("/workspace/plugins/") } shouldBe true
        }

        "the compose file publishes and probes the same port as the image" {
            val compose = Files.readString(locate("docker-compose.yml"))
            compose shouldContain ":$servicePort\""
            ("actuator/health" in compose) shouldBe false
            ("8080" in compose) shouldBe false
        }
    })
