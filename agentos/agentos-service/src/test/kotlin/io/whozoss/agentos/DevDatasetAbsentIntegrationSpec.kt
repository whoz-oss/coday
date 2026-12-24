package io.whozoss.agentos

import io.kotest.core.spec.style.StringSpec
import io.kotest.extensions.spring.SpringExtension
import io.kotest.matchers.shouldBe
import io.whozoss.agentos.persistence.neo4j.EmbeddedNeo4jTestConfiguration
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.ApplicationContext
import org.springframework.context.annotation.Import
import org.springframework.test.context.ActiveProfiles

/**
 * The dev dataset (#2292) lives in the `testFixtures` source set, which the test classpath includes only when asked.
 * Whatever the classpath holds, a regular context must never see it: it sits outside the component scan and is
 * registered as an auto-configuration guarded by `agentos.dev-dataset.enabled`, which no test profile sets.
 *
 * Same context setup as [AgentOSApplicationIntegrationSpec], so it reuses the cached context.
 */
@SpringBootTest
@ActiveProfiles("test", "embedded-neo4j")
@Import(EmbeddedNeo4jTestConfiguration::class)
class DevDatasetAbsentIntegrationSpec : StringSpec() {
    override fun extensions() = listOf(SpringExtension)

    @Autowired
    lateinit var context: ApplicationContext

    init {
        "the dev dataset is not part of a regular context" {
            context.beanDefinitionNames.filter { it.contains("devDataset", ignoreCase = true) } shouldBe emptyList()
            context
                .beanDefinitionNames
                .mapNotNull { context.getType(it)?.name }
                .filter { it.startsWith("io.whozoss.agentosdev") } shouldBe emptyList()
        }
    }
}
