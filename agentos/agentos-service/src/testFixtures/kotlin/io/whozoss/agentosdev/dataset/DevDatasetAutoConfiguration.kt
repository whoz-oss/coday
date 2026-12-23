package io.whozoss.agentosdev.dataset

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.annotation.Bean
import org.springframework.context.event.EventListener

/**
 * Dev dataset, loaded next to the unchanged AgentOS boot JAR (#2292).
 *
 * Lives in the `testFixtures` source set and in a package outside `io.whozoss.agentos`, so that neither the boot JAR
 * nor the component scan of the application can ever see it. It is registered only as an auto-configuration
 * (`META-INF/spring/...AutoConfiguration.imports`) and only active with `agentos.dev-dataset.enabled=true`.
 *
 * Spike: no dataset content yet, only a log line proving the class was loaded and the event delivered.
 */
@AutoConfiguration
@ConditionalOnProperty("agentos.dev-dataset.enabled", havingValue = "true")
class DevDatasetAutoConfiguration {
    @Bean
    fun devDatasetLoader(): DevDatasetLoader = DevDatasetLoader()
}

class DevDatasetLoader {
    @EventListener(ApplicationReadyEvent::class)
    fun onReady() {
        log.info("[DevDataset] loaded")
    }

    private companion object {
        val log = LoggerFactory.getLogger(DevDatasetLoader::class.java)
    }
}
