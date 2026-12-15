package io.whozoss.agentos.agentConfig

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import io.whozoss.agentos.namespace.NamespaceRepository
import io.whozoss.agentos.plugin.filesystem.ConfigFile
import io.whozoss.agentos.plugin.filesystem.FilesystemEntityKind
import io.whozoss.agentos.plugin.filesystem.FilesystemYamlCacheRegistry
import io.whozoss.agentos.plugin.filesystem.configPathOf
import io.whozoss.agentos.plugin.filesystem.filesystemEntityId
import io.whozoss.agentos.sdk.api.agentConfig.ExecutionMode
import io.whozoss.agentos.sdk.entity.EntityMetadata
import io.whozoss.agentos.sdk.util.StringUtils.nullOrNotBlankItems
import mu.KLogging
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper
import tools.jackson.dataformat.yaml.YAMLMapper
import tools.jackson.module.kotlin.KotlinModule
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/**
 * Decorator over a delegate [AgentConfigRepository] that augments [findByParent]
 * and [findDeployedByNamespaceIdAndUserIdAndName] with [AgentConfig] entries loaded from
 * YAML files on the filesystem.
 *
 * All write operations ([save], [delete], [deleteByParent]) are forwarded to the
 * delegate unchanged — the filesystem is never written.
 *
 * Filesystem reads are cached per directory with a configurable [ttl] (default
 * 5 minutes) to avoid repeated I/O on hot paths such as agent-name autocomplete.
 */
class FilesystemAgentConfigRepository(
    private val delegate: AgentConfigRepository,
    private val namespaceRepository: NamespaceRepository,
    private val yamlMapper: ObjectMapper = YAMLMapper.builder().addModule(KotlinModule.Builder().build()).build(),
    ttl: Duration = Duration.ofMinutes(5),
) : AgentConfigRepository by delegate {
    private val cacheRegistry =
        FilesystemYamlCacheRegistry(
            parser = ::parseYamlFile,
            ttl = ttl,
        )

    override fun findDeployedByNamespaceIdAndUserIdAndName(
        namespaceId: UUID?,
        userId: UUID?,
        agentName: String?,
        withDisabled: Boolean,
    ): List<AgentConfig> {
        val fromDelegate =
            delegate.findDeployedByNamespaceIdAndUserIdAndName(
                namespaceId = namespaceId,
                userId = userId,
                agentName = agentName,
                withDisabled = withDisabled,
            )

        val fromFilesystem = namespaceId?.let { filesystemAgents(it) } ?: emptyList()

        // Filesystem agents are implicitly deployed on the namespace — include them
        // in the available set, applying the same merge rules as findByParent:
        // persisted (delegate) results always win on name collision.
        val delegateNames = fromDelegate.mapTo(HashSet()) { it.name.lowercase() }
        val filesystemAdditions =
            fromFilesystem
                .filter { it.name.lowercase() !in delegateNames }
                .filter { agentName == null || it.name.startsWith(agentName, ignoreCase = true) }
                .sortedBy { it.name }

        return fromDelegate + filesystemAdditions
    }

    /**
     * Returns agents for [parentId], optionally filtered to published ones.
     *
     * When [parentId] is null (platform-level agents), delegates directly without
     * filesystem augmentation — platform agents have no namespace configPath.
     *
     * When [parentId] is a namespace UUID, delegates to the underlying repository
     * with [withDisabled], then merges filesystem agents (always published by definition).
     */
    override fun findByParent(
        parentId: UUID?,
        withDisabled: Boolean,
    ): List<AgentConfig> {
        val persisted = delegate.findByParent(parentId, withDisabled)
        val fromFilesystem =
            parentId?.let {
                filesystemAgents(
                    parentId,
                    excludeNames = persisted.mapTo(HashSet()) { it.name.lowercase() },
                )
            } ?: emptyList()
        val merged = persisted + fromFilesystem
        logger.debug {
            "[FilesystemAgentConfigRepository] namespace=$parentId: ${persisted.size} persisted + ${fromFilesystem.size} filesystem = ${merged.size} total"
        }
        return merged
    }

    override fun findByParent(parentId: UUID?): List<AgentConfig> = findByParent(parentId, withDisabled = true)

    /**
     * Augments the delegate lookup with filesystem agents.
     *
     * For IDs that Neo4j does not know about, scans every namespace that has a
     * [configPath] and checks whether the synthetic filesystem ID matches.  The
     * scan is cheap because [FilesystemYamlCacheRegistry] caches per directory.
     */
    override fun findByIds(
        ids: Collection<UUID>,
        withRemoved: Boolean,
    ): List<AgentConfig> {
        val fromDelegate = delegate.findByIds(ids, withRemoved)
        // The deleted database copy of an agent file keeps the file's id (withRemoved): the file is what AgentOS reads.
        val foundIds = fromDelegate.filterNot { it.metadata.removed }.mapTo(HashSet()) { it.metadata.id }
        val missing = ids.filter { it !in foundIds }
        if (missing.isEmpty()) return fromDelegate

        val missingSet = missing.toHashSet()
        val fromFilesystem =
            namespaceRepository
                .findByParent(NamespaceRepository.NAMESPACE_PARENT_KEY)
                .filter { it.configPath != null }
                .flatMap { namespace ->
                    filesystemAgents(namespace.metadata.id)
                        .filter { it.metadata.id in missingSet }
                }

        val fileIds = fromFilesystem.mapTo(HashSet()) { it.metadata.id }
        return fromDelegate.filterNot { it.metadata.id in fileIds } + fromFilesystem
    }

    /**
     * Every agent file of [namespaceId]'s `configPath`, with the persisted agent of the namespace that
     * masks it, if any: the same name rule as [findByParent], disabled agents included.
     */
    override fun configFiles(namespaceId: UUID): List<ConfigFile<AgentConfig>> {
        val configPath = namespaceRepository.configPathOf(namespaceId) ?: return emptyList()
        val entries = cacheRegistry.getEntries(Path.of(configPath, AGENTS_SUBDIR))
        if (entries.isEmpty()) return emptyList()
        val persisted = delegate.findByParent(namespaceId, withDisabled = true).associateBy { it.name.lowercase() }
        return entries
            .map {
                ConfigFile(
                    it.value.inNamespace(namespaceId),
                    Path.of(configPath),
                    it.file,
                    persisted[it.value.name.lowercase()],
                )
            }.sortedBy { it.entity.name }
    }

    override fun reloadConfigFiles(namespaceId: UUID) {
        namespaceRepository.configPathOf(namespaceId)?.let { cacheRegistry.invalidate(Path.of(it, AGENTS_SUBDIR)) }
    }

    /**
     * Loads and returns agent configs from the filesystem for [parentId].
     *
     * When [excludeNames] is provided, any filesystem agent whose lowercased name
     * is in that set is dropped (persisted configs always win over filesystem ones).
     */
    private fun filesystemAgents(
        parentId: UUID,
        excludeNames: Set<String> = emptySet(),
    ): List<AgentConfig> {
        val configPath = namespaceRepository.configPathOf(parentId) ?: return emptyList()
        val directory = Path.of(configPath, AGENTS_SUBDIR)
        return cacheRegistry
            .getAll(directory)
            .filter { it.name.lowercase() !in excludeNames }
            .map { it.inNamespace(parentId) }
            .sortedBy { it.name }
    }

    /**
     * Binds a parsed filesystem agent to [namespaceId], including its id (see [filesystemEntityId]).
     *
     * This happens at read time, not in [parseYamlFile], because the YAML cache is keyed by
     * directory and several namespaces can share the same `configPath`: the parser must not know
     * the namespace. The cached object is shared between those namespaces, so it is never mutated,
     * only [copy]-ed.
     */
    private fun AgentConfig.inNamespace(namespaceId: UUID): AgentConfig =
        copy(
            namespaceId = namespaceId,
            metadata = metadata.copy(id = filesystemEntityId(FilesystemEntityKind.AGENT, namespaceId, name)),
        )

    /**
     * [directory] (the cache's root, i.e. `<configPath>/agents`) is unused here —
     * agent `docs` entries resolve relative to the YAML file itself ([file].parent),
     * a deliberately distinct mechanism from the `{{NAMESPACE_CONFIG_PATH}}` token used
     * for [io.whozoss.agentos.integrationConfig.IntegrationConfig] parameters. `docs` has a
     * known, fixed semantics (file / directory listing) inherited from Coday, so it keeps
     * its own path-resolution rule rather than being unified with the free-form
     * `parameters` substitution.
     */
    @Suppress("UNUSED_PARAMETER")
    private fun parseYamlFile(
        directory: Path,
        file: Path,
    ): AgentConfig? {
        val model = yamlMapper.readValue(file.toFile(), AgentConfigYamlModel::class.java)
        if (model.name.isBlank()) {
            logger.warn { "[FilesystemAgentConfigRepository] Skipping $file: 'name' is blank" }
            return null
        }
        @Suppress("DEPRECATION")
        return AgentConfig(
            // Provisional id, never exposed: replaced by filesystemEntityId(...) in inNamespace() when the entity is bound to its namespace.
            metadata = EntityMetadata(id = UUID.nameUUIDFromBytes("filesystem-agent:${model.name}".toByteArray())),
            namespaceId = null,
            name = model.name,
            description = model.description,
            instructions = model.instructions,
            modelName = model.modelName,
            integrations = model.integrations,
            executionMode = model.executionMode,
            advancedExecution = model.advancedExecution,
            subAgents = model.subAgents.nullOrNotBlankItems(),
            delegationModels = model.delegationModels.nullOrNotBlankItems(),
            delegationTimeoutSeconds = model.delegationTimeoutSeconds,
            docs =
                model.docs
                    ?.filter { it.isNotBlank() }
                    ?.map { entry ->
                        // Preserve the trailing pattern marker ('/' or '/*') before normalization:
                        // Path.normalize() strips trailing slashes, which would make the
                        // directory-listing pattern (endsWith("/")) undetectable downstream.
                        val suffix =
                            when {
                                entry.endsWith("/*") -> "/*"
                                entry.endsWith("/") -> "/"
                                else -> ""
                            }
                        val rawPath = entry.removeSuffix(suffix)
                        file.parent
                            .resolve(rawPath)
                            .toAbsolutePath()
                            .normalize()
                            .toString() + suffix
                    }?.takeIf { it.isNotEmpty() },
            skillSelectors = model.skillSelectors.nullOrNotBlankItems(),
            loopConfig = model.loopConfig,
            // Filesystem agents have no lifecycle — they are always published.
            enabled = true,
        )
    }

    companion object : KLogging() {
        private const val AGENTS_SUBDIR = "agents"
    }
}

/**
 * YAML model for agent definition files read from the filesystem.
 *
 * Maps the fields of a Coday-style agent YAML to [AgentConfig].
 * Extra fields not listed here (e.g. aiProvider, mandatoryDocs) are silently
 * ignored via [JsonIgnoreProperties].
 *
 * [integrations] mirrors the Coday YAML structure:
 * ```yaml
 * integrations:
 *   FILES:           # null list → all tools from this integration
 *   JIRA:
 *     - GetIssue     # non-null list → only these tool names allowed
 * ```
 */
@JsonIgnoreProperties(ignoreUnknown = true)
private data class AgentConfigYamlModel(
    val name: String = "",
    val description: String? = null,
    val instructions: String? = null,
    val executionMode: ExecutionMode? = null,
    val advancedExecution: Boolean = false,
    val modelName: String? = null,
    val integrations: Map<String, List<String>?>? = null,
    val subAgents: List<String>? = null,
    val delegationModels: List<String>? = null,
    val delegationTimeoutSeconds: Int? = null,
    val docs: List<String>? = null,
    val skillSelectors: List<String>? = null,
    /** Default payload of a LOOP agent, as on the API (`AgentConfigDto.loopConfig`). */
    val loopConfig: JsonNode? = null,
    // mandatoryDocs kept for backward compat with existing YAML files
    val mandatoryDocs: List<String>? = null,
)
