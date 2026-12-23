package io.whozoss.agentosdev.dataset

import io.whozoss.agentos.aiModel.AiModelService
import io.whozoss.agentos.aiProvider.AiProviderService
import io.whozoss.agentos.memory.MemoryFileProvisioner
import io.whozoss.agentos.namespace.NamespaceService
import io.whozoss.agentos.permissions.PermissionService
import io.whozoss.agentos.user.UserService
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean

/**
 * Dev dataset, loaded next to the unchanged AgentOS boot JAR (#2292).
 *
 * Lives in the `testFixtures` source set and in a package outside `io.whozoss.agentos`, so that neither the boot JAR
 * nor the component scan of the application can ever see it. It is registered only as an auto-configuration
 * (`META-INF/spring/...AutoConfiguration.imports`) and only active with `agentos.dev-dataset.enabled=true`.
 */
@AutoConfiguration
@ConditionalOnProperty("agentos.dev-dataset.enabled", havingValue = "true")
@EnableConfigurationProperties(DevDatasetProperties::class)
class DevDatasetAutoConfiguration {
    @Bean
    fun devDataset(
        properties: DevDatasetProperties,
        namespaceService: NamespaceService,
        permissionService: PermissionService,
        userService: UserService,
        memoryFileProvisioner: MemoryFileProvisioner,
        aiProviderService: AiProviderService,
        aiModelService: AiModelService,
        @Value("\${agentos.bootstrap.admin-external-id:}") configuredAdminExternalId: String,
        @Value("\${user.name:admin}") jvmUserName: String,
    ): DevDataset =
        DevDataset(
            properties,
            namespaceService,
            permissionService,
            userService,
            memoryFileProvisioner,
            aiProviderService,
            aiModelService,
            DevDataset.adminExternalId(configuredAdminExternalId, jvmUserName),
        )

    @Bean
    fun devDatasetLoader(dataset: DevDataset): DevDatasetLoader = DevDatasetLoader(dataset)
}
