package io.whozoss.agentos.agentConfig

import java.util.Locale

/**
 * The [AgentConfig] a name resolves to among [candidates], the configs already filtered on that name.
 *
 * A namespace-level config (non-null `namespaceId`) shadows a platform-level one of the same name. Uniqueness is
 * enforced per level: two configs at the same level are a real ambiguity. Returns null when there is no candidate,
 * or when one level holds several.
 *
 * Same rule as `AgentServiceImpl.resolveWithShadowing`, which throws with a detailed message instead of returning
 * null: keep the two aligned.
 */
internal fun shadowedAgentConfig(candidates: List<AgentConfig>): AgentConfig? {
    val (namespaceLevel, platformLevel) = candidates.partition { it.namespaceId != null }
    return when {
        namespaceLevel.size > 1 || platformLevel.size > 1 -> null
        else -> namespaceLevel.firstOrNull() ?: platformLevel.firstOrNull()
    }
}

/**
 * One config per name among [configs]: the one [shadowedAgentConfig] picks, so the one a run of that name gets. Names
 * are compared ignoring case, as `AgentServiceImpl.resolveWithShadowing` does. A name held twice at one level is
 * ambiguous and left out.
 */
internal fun shadowedAgentConfigs(configs: List<AgentConfig>): List<AgentConfig> =
    configs.groupBy { it.name.lowercase(Locale.ROOT) }.values.mapNotNull(::shadowedAgentConfig)
