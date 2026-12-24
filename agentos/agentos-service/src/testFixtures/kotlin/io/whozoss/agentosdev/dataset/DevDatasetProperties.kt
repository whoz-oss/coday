package io.whozoss.agentosdev.dataset

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Settings of the dev dataset (#2292), bound from `agentos.dev-dataset`.
 *
 * [enabled] is read by the `@ConditionalOnProperty` of [DevDatasetAutoConfiguration]; it is bound here too so that the
 * whole prefix has one owner.
 *
 * [repoPath] is the absolute root of the repository clone, the `configPath` of the `Coday` namespace. A blank or invalid
 * path fails the namespace piece; the other pieces are still attempted.
 *
 * [requestyApiKey] is the Requesty key of the platform provider. Blank skips the provider and its models. It is a secret:
 * it comes from the environment (the dev stack maps `CODAY_DEV_REQUESTY_API_KEY` onto it), never from a file of the
 * repository, and [toString] never prints it.
 */
@ConfigurationProperties("agentos.dev-dataset")
data class DevDatasetProperties(
    val enabled: Boolean = false,
    val repoPath: String = "",
    val requestyApiKey: String = "",
) {
    override fun toString(): String =
        "DevDatasetProperties(enabled=$enabled, repoPath=$repoPath, requestyApiKey=${if (requestyApiKey.isBlank()) "" else "***"})"
}
