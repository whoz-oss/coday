package io.whozoss.agentosdev.dataset

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Settings of the dev dataset (#2292), bound from `agentos.dev-dataset`.
 *
 * [enabled] is read by the `@ConditionalOnProperty` of [DevDatasetAutoConfiguration]; it is bound here too so that the
 * whole prefix has one owner.
 *
 * [repoPath] is the absolute root of the repository clone, the `configPath` of the `Coday` namespace. Blank skips the
 * namespace.
 */
@ConfigurationProperties("agentos.dev-dataset")
data class DevDatasetProperties(
    val enabled: Boolean = false,
    val repoPath: String = "",
)
