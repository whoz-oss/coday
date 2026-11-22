package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.annotation.EnabledIf
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/**
 * Runs the [AbstractCaseEventPersistenceSpec] contract against a real Neo4j server
 * managed by Testcontainers (`neo4j` persistence mode). Skipped when Docker is unavailable; the same
 * contract runs without Docker in [EmbeddedNeo4jCaseEventPersistenceSpec].
 */
@EnabledIf(DockerAvailable::class)
@SpringBootTest
@ActiveProfiles("test", "neo4j")
class Neo4jCaseEventPersistenceSpec : AbstractCaseEventPersistenceSpec() {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun registerNeo4jProperties(registry: DynamicPropertyRegistry) =
            Neo4jContainerSpec.registerProperties(registry)
    }
}
