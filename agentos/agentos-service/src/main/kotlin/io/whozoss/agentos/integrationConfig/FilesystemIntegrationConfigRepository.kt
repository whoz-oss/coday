package io.whozoss.agentos.integrationConfig

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.dataformat.yaml.YAMLMapper
import tools.jackson.module.kotlin.KotlinModule
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.plugin.filesystem.ConfigFile
import io.whozoss.agentos.plugin.filesystem.configPathOf
import io.whozoss.agentos.plugin.filesystem.FilesystemEntityKind
import io.whozoss.agentos.plugin.filesystem.FilesystemYamlCacheRegistry
import io.whozoss.agentos.plugin.filesystem.filesystemEntityId
import io.whozoss.agentos.sdk.api.integrationConfig.IntegrationConfigSource
import io.whozoss.agentos.sdk.entity.EntityMetadata
import mu.KLogging
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/**
 * Decorator over a delegate [IntegrationConfigRepository] that augments read operations with
 * [IntegrationConfig] entries loaded from YAML files under `<namespace.configPath>/integrations/`.
 *
 * Filesystem configs are treated as namespace-shared (`userId = null`) and participate in the
 * 4-tier merge via [findAllForNamespaceIdAndUserId] — user overlays can still be applied on top.
 *
 * All write operations ([save], [delete], [deleteByParent]) are forwarded to the delegate
 * unchanged — the filesystem is never written.
 *
 * Collision rule: when a persisted config carries the same name as a filesystem config within
 * the same namespace, the persisted config wins and the filesystem entry is silently dropped.
 * This mirrors the behaviour of [io.whozoss.agentos.agentConfig.FilesystemAgentConfigRepository].
 *
 * Filesystem reads are cached per directory with a configurable [ttl] (default 5 minutes).
 */
class FilesystemIntegrationConfigRepository(
    private val delegate: IntegrationConfigRepository,
    private val namespaceRepository: NamespaceRepository,
    private val yamlMapper: ObjectMapper = YAMLMapper.builder().addModule(KotlinModule.Builder().build()).build(),
    ttl: Duration = Duration.ofMinutes(5),
) : IntegrationConfigRepository by delegate {

    private val cacheRegistry =
        FilesystemYamlCacheRegistry(
            parser = ::parseYamlFile,
            ttl = ttl,
        )

    // -------------------------------------------------------------------------
    // Augmented read operations
    // -------------------------------------------------------------------------

    /**
     * Delegates to [findByNamespaceId] by convention (mirrors [Neo4jIntegrationConfigRepository]).
     */
    override fun findByParent(parentId: UUID): List<IntegrationConfig> = findByNamespaceId(parentId)

    /**
     * Returns namespace-shared configs (persisted + filesystem), with persisted winning on
     * name collision.
     */
    override fun findByNamespaceId(namespaceId: UUID): List<IntegrationConfig> {
        val persisted = delegate.findByNamespaceId(namespaceId)
        val filesystem = filesystemConfigs(namespaceId, excludeNames = persisted.mapTo(HashSet()) { it.name.lowercase() })
        logger.debug {
            "[FilesystemIntegrationConfigRepository] namespace=$namespaceId: " +
                "${persisted.size} persisted + ${filesystem.size} filesystem = ${persisted.size + filesystem.size} total"
        }
        return persisted + filesystem
    }

    /**
     * Used by [IntegrationConfigServiceImpl.findEffective] to collect all layers for a given
     * execution context. The filesystem namespace-shared layer must appear here so it participates
     * in the parameter-level merge.
     *
     * Collision with a persisted namespace-shared config of the same name: the persisted one is
     * already in the delegate result, so the filesystem entry is excluded by [excludeNames].
     */
    override fun findAllForNamespaceIdAndUserId(
        namespaceId: UUID?,
        userId: UUID?,
    ): List<IntegrationConfig> {
        val fromDelegate = delegate.findAllForNamespaceIdAndUserId(namespaceId, userId)
        if (namespaceId == null) {
            // No namespace context means no configPath to read from.
            return fromDelegate
        }
        val persistedNsSharedNames =
            fromDelegate
                .filter { it.namespaceId == namespaceId && it.userId == null }
                .mapTo(HashSet()) { it.name.lowercase() }
        val filesystem = filesystemConfigs(namespaceId, excludeNames = persistedNsSharedNames)
        return fromDelegate + filesystem
    }

    /** Resolves synthetic filesystem IDs surfaced by listings, while preferring persisted rows. */
    override fun findByIds(
        ids: Collection<UUID>,
        withRemoved: Boolean,
    ): List<IntegrationConfig> {
        val fromDelegate = delegate.findByIds(ids, withRemoved)
        // The deleted database copy of an integration file keeps the file's id (withRemoved): the file is what AgentOS reads.
        val foundIds = fromDelegate.filterNot { it.metadata.removed }.mapTo(HashSet()) { it.metadata.id }
        val missing = ids.filter { it !in foundIds }
        if (missing.isEmpty()) return fromDelegate

        val missingSet = missing.toHashSet()
        val fromFilesystem =
            namespaceRepository
                .findByParent(NamespaceRepository.NAMESPACE_PARENT_KEY)
                .filter { it.configPath != null }
                .flatMap { namespace ->
                    filesystemConfigs(namespace.metadata.id).filter { it.metadata.id in missingSet }
                }
        val fileIds = fromFilesystem.mapTo(HashSet()) { it.metadata.id }
        return fromDelegate.filterNot { it.metadata.id in fileIds } + fromFilesystem
    }

    /**
     * Point lookup by the (namespaceId, userId, name) triple.
     *
     * When the triple targets the namespace-shared scope (`userId == null`) and the delegate
     * finds nothing, falls back to the filesystem — so that [IntegrationConfigServiceImpl]
     * uniqueness checks detect filesystem configs and reject a persisted config with the same
     * name+namespace rather than silently creating a duplicate.
     */
    override fun findByTriple(
        namespaceId: UUID?,
        userId: UUID?,
        name: String,
    ): IntegrationConfig? {
        val fromDelegate = delegate.findByTriple(namespaceId, userId, name)
        if (fromDelegate != null) return fromDelegate
        // Only the namespace-shared scope can be backed by the filesystem.
        if (namespaceId == null || userId != null) return null
        return filesystemConfigs(namespaceId).firstOrNull { it.name.equals(name, ignoreCase = true) }
    }

    // -------------------------------------------------------------------------
    // Internal helpers
    // -------------------------------------------------------------------------

    /**
     * Every integration file of [namespaceId]'s `configPath`, with the persisted namespace-shared
     * config that masks it, if any (the rule of [findByNamespaceId]). User overlays are merged on top
     * of the file by design and never mask it.
     */
    override fun configFiles(namespaceId: UUID): List<ConfigFile<IntegrationConfig>> {
        val configPath = namespaceRepository.configPathOf(namespaceId) ?: return emptyList()
        val entries = cacheRegistry.getEntries(Path.of(configPath, INTEGRATIONS_SUBDIR))
        if (entries.isEmpty()) return emptyList()
        val persisted = delegate.findByNamespaceId(namespaceId).associateBy { it.name.lowercase() }
        return entries
            .map { ConfigFile(it.value.inNamespace(namespaceId), Path.of(configPath), it.file, persisted[it.value.name.lowercase()]) }
            .sortedBy { it.entity.name }
    }

    override fun reloadConfigFiles(namespaceId: UUID) {
        namespaceRepository.configPathOf(namespaceId)?.let { cacheRegistry.invalidate(Path.of(it, INTEGRATIONS_SUBDIR)) }
    }

    private fun filesystemConfigs(
        namespaceId: UUID,
        excludeNames: Set<String> = emptySet(),
    ): List<IntegrationConfig> {
        val configPath = namespaceRepository.configPathOf(namespaceId) ?: return emptyList()
        val directory = Path.of(configPath, INTEGRATIONS_SUBDIR)
        return cacheRegistry
            .getAll(directory)
            .filter { it.name.lowercase() !in excludeNames }
            .map { it.inNamespace(namespaceId) }
            .sortedBy { it.name }
    }

    /**
     * Binds a parsed filesystem integration config to [namespaceId], including its id (see
     * [filesystemEntityId]). Done at read time, never in [parseYamlFile], and without mutating the
     * cached object: same rule as `AgentConfig.inNamespace` in the agent repository.
     */
    private fun IntegrationConfig.inNamespace(namespaceId: UUID): IntegrationConfig =
        copy(
            namespaceId = namespaceId,
            metadata = metadata.copy(id = filesystemEntityId(FilesystemEntityKind.INTEGRATION, namespaceId, name)),
        )

    /**
     * [directory] (the cache's root, i.e. `<configPath>/integrations`) is unused here: the parsed
     * config is kept exactly as written, and the cache is shared by every case of the namespace.
     *
     * The `{{NAMESPACE_CONFIG_PATH}}` token is deliberately **not** substituted here. It is resolved
     * per agent run by [NamespaceConfigPathRunIntegration], for configs of every origin, because what
     * it stands for can depend on the run (the case's worktree) and a value frozen into this cache
     * would be shared by all of them. The cached [IntegrationConfig.parameters] therefore keep the
     * raw token.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun parseYamlFile(
        directory: Path,
        file: Path,
    ): IntegrationConfig? {
        val integrationConfigYaml = yamlMapper.readValue(file.toFile(), IntegrationConfigYamlModel::class.java)
        if (integrationConfigYaml.name.isBlank()) {
            logger.warn { "[FilesystemIntegrationConfigRepository] Skipping $file: 'name' is blank" }
            return null
        }
        if (integrationConfigYaml.integrationType.isBlank()) {
            logger.warn { "[FilesystemIntegrationConfigRepository] Skipping $file: 'integrationType' is blank" }
            return null
        }
        return IntegrationConfig(
            // Provisional id, never exposed: replaced by filesystemEntityId(...) in inNamespace() when the entity is bound to its namespace.
            metadata =
                EntityMetadata(
                    id = UUID.nameUUIDFromBytes("filesystem-integration:${integrationConfigYaml.name}".toByteArray(Charsets.UTF_8)),
                ),
            namespaceId = null,
            userId = null,
            name = integrationConfigYaml.name,
            integrationType = integrationConfigYaml.integrationType,
            description = integrationConfigYaml.description,
            parameters = integrationConfigYaml.parameters,
            authSettingName = integrationConfigYaml.authSettingName,
            environmentName = integrationConfigYaml.environmentName,
            source = IntegrationConfigSource.FILESYSTEM,
            autoGrant = integrationConfigYaml.autoGrant,
        )
    }

    companion object : KLogging() {
        private const val INTEGRATIONS_SUBDIR = "integrations"
    }
}

/**
 * YAML model for integration config files read from the filesystem.
 *
 * Both [name] and [integrationType] are required — a file missing either is skipped with a warning.
 * [parameters] is an arbitrary YAML object serialised verbatim as a [JsonNode], with no exception:
 * the `{{NAMESPACE_CONFIG_PATH}}` token (see
 * [io.whozoss.agentos.plugin.filesystem.NAMESPACE_CONFIG_PATH_TOKEN]) stays in it as written, and is
 * resolved per agent run by [NamespaceConfigPathRunIntegration], to make committed absolute paths
 * portable across checkouts.
 * For credentials that vary per user, create a user-level overlay via the API on top of this
 * namespace-shared base.
 *
 * Example:
 * ```yaml
 * name: JIRA
 * integrationType: JIRA
 * description: "Jira instance for the team"
 * parameters:
 *   baseUrl: "https://company.atlassian.net"
 *   project: "MYPROJ"
 * ```
 */
@JsonIgnoreProperties(ignoreUnknown = true)
private data class IntegrationConfigYamlModel(
    val name: String = "",
    val integrationType: String = "",
    val description: String? = null,
    val parameters: JsonNode? = null,
    val authSettingName: String? = null,
    val environmentName: String? = null,
    /**
     * Grants this config to every agent of the namespace without any agent naming it. Omitted
     * means `false`.
     *
     * Note that a filesystem config bypasses [IntegrationConfigServiceImpl]'s save-time checks,
     * including the restriction of `autoGrant` to
     * [IntegrationTypeConstraints.AUTO_GRANTABLE_TYPES]: files under `configPath` are part of the
     * deployment, trusted like the rest of it, and are never written through the API.
     */
    val autoGrant: Boolean = false,
)
