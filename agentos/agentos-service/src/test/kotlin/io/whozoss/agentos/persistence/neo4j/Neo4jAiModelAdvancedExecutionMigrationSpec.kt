package io.whozoss.agentos.persistence.neo4j

import io.kotest.core.annotation.EnabledIf
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource

/**
 * Runs the [AbstractAiModelAdvancedExecutionMigrationSpec] contract against a real Neo4j server
 * started in Docker via Testcontainers. Skipped when Docker is unavailable; the same contract runs without
 * Docker in [EmbeddedNeo4jAiModelAdvancedExecutionMigrationSpec].
 */
@EnabledIf(DockerAvailable::class)
@SpringBootTest
@ActiveProfiles("test", "neo4j")
class Neo4jAiModelAdvancedExecutionMigrationSpec : AbstractAiModelAdvancedExecutionMigrationSpec() {
    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun registerNeo4jProperties(registry: DynamicPropertyRegistry) = Neo4jContainerSpec.registerProperties(registry)
    }
}
