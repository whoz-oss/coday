package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.annotation.EnabledCondition
import io.kotest.core.spec.Spec
import org.testcontainers.DockerClientFactory
import kotlin.reflect.KClass

/**
 * Enables a spec only when a Docker environment is reachable, for the specs that start a Neo4j server
 * through Testcontainers ([Neo4jContainerSpec]). Use it as `@EnabledIf(DockerAvailable::class)` on the
 * concrete spec class: Kotest evaluates it before the spec is instantiated, so neither the
 * `SpringExtension` nor the Spring context (and its `@DynamicPropertySource`, which starts the container)
 * is reached on a machine without Docker, and the spec is reported as skipped instead of failing.
 *
 * It only answers "is there a Docker daemon": a reachable Docker whose container or image fails to start
 * still fails the spec, since [Neo4jContainerSpec] neither catches nor falls back. The same contracts also
 * run without Docker, against the in-process harness, in the `EmbeddedNeo4j*` specs.
 */
class DockerAvailable : EnabledCondition {
    override fun enabled(kclass: KClass<out Spec>): Boolean = available

    private companion object {
        /** One probe per JVM: [DockerClientFactory.isDockerAvailable] returns false when no strategy finds a daemon. */
        val available: Boolean by lazy { DockerClientFactory.instance().isDockerAvailable }
    }
}
