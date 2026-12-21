package io.whozoss.factory.workflow.service

import io.whozoss.factory.persistence.OrganizationScope
import io.whozoss.factory.persistence.TenantScope
import io.whozoss.factory.proxy.AgentOsProxyClient
import io.whozoss.factory.web.factoryError
import io.whozoss.factory.workflow.domain.WorkflowDefinitionRecord
import io.whozoss.factory.workflow.domain.WorkflowDefinitionStatuses
import io.whozoss.factory.workflow.domain.WorkflowErrorCodes
import io.whozoss.factory.workflow.domain.workflowException
import io.whozoss.factory.workflow.persistence.WorkflowDefinitionCreator
import io.whozoss.factory.workflow.persistence.WorkflowRepository
import io.whozoss.factory.workstream.WorkstreamService
import mu.KotlinLogging
import org.springframework.stereotype.Service

/**
 * The single resolution of workflow definitions from the two places they live: the organization registry (the only
 * place Factory ever writes) and the JSON files of a destination repository ([RepositoryWorkflowDefinitionSource]).
 * It backs the list, the detail and the launch of definitions.
 *
 * Workflow versions are immutable, so no source silently wins over the other:
 * - the same `type@version` with the same canonical hash in both is ONE entry carrying both provenances;
 * - the same `type@version` with different hashes is a conflict: shown, never overwritten, never launched;
 * - an archived registry version is never reactivated by a file. When the registry copy of a conflicting version is
 *   archived, the identity stays blocked: the differing file is listed on its own row, not launchable, with the
 *   blocked reason `WORKFLOW_DEFINITION_VERSION_ARCHIVED` (publish it under a new version).
 *
 * Listing and reading never write. A file definition is copied into the registry only when a run is launched from it
 * ([prepareLaunch]); that copy is the durable pin, so every later reader of the run only depends on the registry.
 */
@Service
class WorkflowDefinitionCatalog(
    private val repository: WorkflowRepository,
    private val definitionCreator: WorkflowDefinitionCreator,
    private val repositorySource: RepositoryWorkflowDefinitionSource,
    private val agentOsProxyClient: AgentOsProxyClient,
    private val workstreamService: WorkstreamService,
) {
    private val logger = KotlinLogging.logger {}

    /**
     * The catalog `data` payload (`items` + `diagnostics`). With a [namespaceId] it is the destination view (registry +
     * the files of that namespace); without, the global view (registry + the files of every namespace [actorId] sees).
     */
    fun list(organizationId: String, namespaceId: String?, actorId: String?, includeDeprecated: Boolean): Map<String, Any?> {
        val snapshot = collect(organizationId, namespaceId, actorId, null)
        val allowed = allowedTypes(organizationId, namespaceId)
        val items = rowsOf(snapshot, namespaceId != null)
            .filter { includeDeprecated || it.record.status == WorkflowDefinitionStatuses.ACTIVE }
            .map { render(it, allowed) }
        val diagnostics = snapshot.diagnostics.map {
            mapOf("namespaceId" to it.namespaceId, "path" to it.diagnostic.path, "code" to it.diagnostic.code, "message" to it.diagnostic.message)
        }
        return mapOf("items" to items, "diagnostics" to diagnostics)
    }

    /** One definition: the registry entry when present, else the file of [namespaceId] (or of any visible namespace). */
    fun get(organizationId: String, workflowType: String, version: String, namespaceId: String?, actorId: String?): Map<String, Any?>? {
        val snapshot = collect(organizationId, namespaceId, actorId, workflowType to version)
        val rows = rowsOf(snapshot, namespaceId != null)
        val row = rows.firstOrNull { REGISTRY in it.sources } ?: rows.firstOrNull() ?: return null
        return render(row, allowedTypes(organizationId, namespaceId))
    }

    /** Server-side `allowedWorkflowTypes` rule: an empty list means no restriction. */
    fun assertWorkflowTypeAllowed(scope: TenantScope, workflowType: String) {
        val workstream = workstreamService.findDomain(scope, scope.workstreamId)
            ?: factoryError(403, "WORKSTREAM_NAMESPACE_MAPPING_INVALID", "The workstream namespace mapping is unavailable.")
        if (workstream.allowedWorkflowTypes.isNotEmpty() && workflowType !in workstream.allowedWorkflowTypes) {
            factoryError(403, "WORKSTREAM_BOUNDARY_VIOLATION", "The workflow type is not allowed in this workstream.")
        }
    }

    /**
     * Called before `WorkflowService.start` of every create path. Enforces the workstream boundary, refuses a
     * conflicting identity and, when the definition to run only exists as a repository file of [namespaceId], copies it
     * into the registry (create-only). Returns the `(version, hash)` the start must be pinned to, or `null` when the
     * start can resolve the registry on its own (it then raises its own not-found / mismatch / deprecated errors).
     */
    fun prepareLaunch(
        scope: TenantScope,
        namespaceId: String,
        actorId: String,
        workflowId: String,
        workflowType: String,
        definitionVersion: String?,
        definitionHash: String?,
    ): Pair<String, String>? {
        // A partial pin (exactly one of version/hash) is neither pinned nor unpinned: leave it to the start
        // validation, which refuses it with INVALID_START_REQUEST. Nothing is read or written here.
        if ((definitionVersion == null) != (definitionHash == null)) return null
        assertWorkflowTypeAllowed(scope, workflowType)
        // An idempotent replay keeps its pinned identity through the start logic; files are not read.
        if (repository.findInstance(scope, namespaceId, workflowId) != null) return null
        val organization = OrganizationScope(scope.organizationId)
        return if (definitionVersion != null && definitionHash != null) {
            prepareLaunchPinned(organization, namespaceId, actorId, workflowType, definitionVersion, definitionHash)
        } else {
            prepareLaunchUnpinned(organization, namespaceId, actorId, workflowType)
        }
    }

    private fun prepareLaunchPinned(
        organization: OrganizationScope,
        namespaceId: String,
        actorId: String,
        workflowType: String,
        version: String,
        hash: String,
    ): Pair<String, String>? {
        val registered = repository.findDefinition(organization, workflowType, version)
        if (registered != null && registered.definitionHash == hash) return null
        val file = destinationFiles(namespaceId, actorId).files
            .firstOrNull { it.record.workflowType == workflowType && it.record.version == version }
            ?.record
        if (registered != null) {
            if (file != null && file.definitionHash == hash) {
                throw conflict(workflowType, version, registered.status == WorkflowDefinitionStatuses.DEPRECATED)
            }
            return null
        }
        if (file == null) return null
        if (file.definitionHash != hash) {
            throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_MISMATCH, "The selected definition changed. Reload and select it again.")
        }
        return materialize(organization, file)
    }

    private fun prepareLaunchUnpinned(
        organization: OrganizationScope,
        namespaceId: String,
        actorId: String,
        workflowType: String,
    ): Pair<String, String>? {
        val snapshot = Snapshot(
            registry = repository.listDefinitions(organization).filter { it.workflowType == workflowType },
            files = destinationFiles(namespaceId, actorId).files
                .filter { it.record.workflowType == workflowType }
                .map { NamespaceFile(namespaceId, it) },
            diagnostics = emptyList(),
        )
        val rows = rowsOf(snapshot, destination = true)
        if (rows.any { it.conflict && it.record.status == WorkflowDefinitionStatuses.ACTIVE }) {
            val conflicting = rows.first { it.conflict && it.record.status == WorkflowDefinitionStatuses.ACTIVE }
            throw conflict(workflowType, conflicting.record.version, conflicting.registryArchived)
        }
        val candidates = rows.filter { it.record.status == WorkflowDefinitionStatuses.ACTIVE }
        if (candidates.isEmpty()) return null
        if (candidates.size > 1) throw workflowException(WorkflowErrorCodes.WORKFLOW_DEFINITION_AMBIGUOUS)
        val only = candidates.single()
        if (REGISTRY in only.sources) return only.record.version to only.record.definitionHash
        return materialize(organization, only.record)
    }

    /** Copies a file definition into the registry (create-only) and returns its pin; refuses a different stored content. */
    private fun materialize(organization: OrganizationScope, record: WorkflowDefinitionRecord): Pair<String, String> {
        if (!definitionCreator.createIfAbsent(organization, record)) {
            val stored = repository.findDefinition(organization, record.workflowType, record.version)
            if (stored?.definitionHash != record.definitionHash) throw conflict(record.workflowType, record.version)
        }
        return record.version to record.definitionHash
    }

    private fun conflict(workflowType: String, version: String, registryArchived: Boolean = false) = workflowException(
        WorkflowErrorCodes.WORKFLOW_DEFINITION_CONFLICT,
        if (registryArchived) {
            "The registry copy of '$workflowType@$version' is archived and the repository file has different content. " +
                "Publish the file under a new version."
        } else {
            "The workflow definition '$workflowType@$version' exists in the registry and in the repository with different content. " +
                "Publish the change as a new version."
        },
    )

    // ------------------------------------------------------------------
    // Reading the two sources
    // ------------------------------------------------------------------

    private class NamespaceFile(val namespaceId: String, val file: RepositoryWorkflowFile) {
        val record: WorkflowDefinitionRecord get() = file.record
    }

    private class NamespaceDiagnostic(val namespaceId: String?, val diagnostic: RepositoryWorkflowDiagnostic)

    private class Snapshot(
        val registry: List<WorkflowDefinitionRecord>,
        val files: List<NamespaceFile>,
        val diagnostics: List<NamespaceDiagnostic>,
    )

    private fun collect(organizationId: String, namespaceId: String?, actorId: String?, identity: Pair<String, String>?): Snapshot {
        fun wanted(record: WorkflowDefinitionRecord) =
            identity == null || (record.workflowType == identity.first && record.version == identity.second)

        val registry = repository.listDefinitions(OrganizationScope(organizationId)).filter(::wanted)
        val files = mutableListOf<NamespaceFile>()
        val diagnostics = mutableListOf<NamespaceDiagnostic>()
        for ((namespace, configPath) in configPaths(namespaceId, actorId, diagnostics)) {
            val loaded = repositorySource.load(configPath)
            loaded.files.filter { wanted(it.record) }.forEach { files += NamespaceFile(namespace, it) }
            loaded.diagnostics.forEach { diagnostics += NamespaceDiagnostic(namespace, it) }
        }
        return Snapshot(registry, files, diagnostics)
    }

    private fun destinationFiles(namespaceId: String, actorId: String?): RepositoryWorkflowFiles {
        val diagnostics = mutableListOf<NamespaceDiagnostic>()
        val (_, configPath) = configPaths(namespaceId, actorId, diagnostics).singleOrNull()
            ?: return RepositoryWorkflowFiles(emptyList(), diagnostics.map { it.diagnostic })
        return repositorySource.load(configPath)
    }

    /**
     * The `(namespaceId, configPath)` pairs whose repository must be read. AgentOS decides which namespaces the caller
     * can see; any AgentOS failure becomes a diagnostic and leaves the registry usable.
     */
    private fun configPaths(
        namespaceId: String?,
        actorId: String?,
        diagnostics: MutableList<NamespaceDiagnostic>,
    ): List<Pair<String, String>> {
        fun unavailable(namespace: String?) {
            diagnostics += NamespaceDiagnostic(
                namespace,
                RepositoryWorkflowDiagnostic(
                    null,
                    RepositoryWorkflowDiagnosticCodes.REPOSITORY_UNAVAILABLE,
                    "The repository of the namespace is unavailable (AgentOS unreachable, namespace inaccessible or no configuration path).",
                ),
            )
        }
        if (namespaceId != null) {
            val path = try {
                agentOsProxyClient.resolveConfigPath(namespaceId, actorId)
            } catch (error: Exception) {
                logger.warn { "Namespace configuration path unavailable: ${error.javaClass.simpleName}" }
                null
            }
            if (path.isNullOrBlank()) {
                unavailable(namespaceId)
                return emptyList()
            }
            return listOf(namespaceId to path)
        }
        val raw = try {
            agentOsProxyClient.fetchNamespaces(actorId)
        } catch (error: Exception) {
            logger.warn { "Namespace list unavailable: ${error.javaClass.simpleName}" }
            unavailable(null)
            return emptyList()
        }
        val items = (raw as? List<*>) ?: ((raw as? Map<*, *>)?.get("items") as? List<*>) ?: emptyList<Any?>()
        return items.filterIsInstance<Map<*, *>>().mapNotNull { item ->
            val id = (item["id"] as? String)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val path = (item["configPath"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            id to path
        }.distinct()
    }

    private fun allowedTypes(organizationId: String, namespaceId: String?): List<String> {
        if (namespaceId == null) return emptyList()
        // A missing or ambiguous workstream mapping simply means no restriction can be shown here; launch still enforces it.
        return runCatching { workstreamService.findByNamespace(organizationId, namespaceId) }.getOrNull()
            ?.allowedWorkflowTypes.orEmpty()
    }

    // ------------------------------------------------------------------
    // Merging
    // ------------------------------------------------------------------

    private class Row(
        val record: WorkflowDefinitionRecord,
        val sources: List<String>,
        val repoPath: String?,
        val namespaceIds: List<String>,
        val conflict: Boolean,
        val repoDefinitionHash: String?,
        /** On a file row: the hash of the registry copy of the same identity when it differs. */
        val registryDefinitionHash: String? = null,
        /** On a file row: the registry copy of the same identity is archived. */
        val registryArchived: Boolean = false,
    )

    /**
     * Merge key: `(type, version)` in the destination view (one namespace, so the file is unique per identity);
     * `(type, version, hash)` in the global view. Registry rows come first in registry order, then file-only rows
     * sorted by type and semantic version.
     */
    private fun rowsOf(snapshot: Snapshot, destination: Boolean): List<Row> {
        val filesByIdentity = snapshot.files.groupBy { it.record.workflowType to it.record.version }
        val registryByIdentity = snapshot.registry.associateBy { it.workflowType to it.version }
        val registryRows = mutableListOf<Row>()
        val fileOnlyRows = mutableListOf<Row>()

        for (registered in snapshot.registry) {
            val sameIdentity = filesByIdentity[registered.workflowType to registered.version].orEmpty()
            val matching = sameIdentity.filter { it.record.definitionHash == registered.definitionHash }
            val differing = sameIdentity.filter { it.record.definitionHash != registered.definitionHash }
                .sortedBy { it.record.definitionHash }
            // In the destination view the single file of an identity is folded into the registry row, even when it
            // differs (conflict), but only while that row is ACTIVE: an archived row never carries a file, which is
            // then listed on its own. In the global view a differing file is always its own row.
            val foldDiffering = destination && registered.status == WorkflowDefinitionStatuses.ACTIVE && differing.isNotEmpty()
            val bothSources = matching.isNotEmpty() || foldDiffering
            registryRows += Row(
                registered,
                if (bothSources) listOf(REGISTRY, REPO) else listOf(REGISTRY),
                (matching.firstOrNull() ?: differing.firstOrNull().takeIf { foldDiffering })?.file?.relativePath,
                matching.map { it.namespaceId }.distinct(),
                differing.isNotEmpty(),
                differing.firstOrNull()?.record?.definitionHash,
            )
        }

        for ((identity, entries) in filesByIdentity) {
            val registered = registryByIdentity[identity]
            val byHash = entries.groupBy { it.record.definitionHash }.toSortedMap()
            // In the destination view a differing file is already folded into the registry row of an ACTIVE entry.
            if (destination && registered?.status == WorkflowDefinitionStatuses.ACTIVE) continue
            val allHashes = byHash.keys + listOfNotNull(registered?.definitionHash)
            for ((hash, group) in byHash) {
                if (hash == registered?.definitionHash) continue
                fileOnlyRows += Row(
                    group.first().record,
                    listOf(REPO),
                    group.first().file.relativePath,
                    group.map { it.namespaceId }.distinct(),
                    allHashes.size > 1,
                    null,
                    registered?.definitionHash?.takeIf { it != hash },
                    registered?.status == WorkflowDefinitionStatuses.DEPRECATED,
                )
            }
        }
        fileOnlyRows.sortWith(
            compareBy<Row> { it.record.workflowType }
                .thenBy { versionPart(it.record.version, 0) }
                .thenBy { versionPart(it.record.version, 1) }
                .thenBy { versionPart(it.record.version, 2) }
                .thenBy { it.record.definitionHash },
        )
        return registryRows + fileOnlyRows
    }

    private fun versionPart(version: String, index: Int): Long = version.split('.').getOrNull(index)?.toLongOrNull() ?: 0L

    private fun render(row: Row, allowedTypes: List<String>): Map<String, Any?> {
        val blockedReason = when {
            row.record.status == WorkflowDefinitionStatuses.DEPRECATED -> WorkflowErrorCodes.WORKFLOW_DEFINITION_DEPRECATED
            row.conflict && row.registryArchived -> WorkflowErrorCodes.WORKFLOW_DEFINITION_VERSION_ARCHIVED
            row.conflict -> WorkflowErrorCodes.WORKFLOW_DEFINITION_CONFLICT
            allowedTypes.isNotEmpty() && row.record.workflowType !in allowedTypes -> "WORKSTREAM_BOUNDARY_VIOLATION"
            else -> null
        }
        return LinkedHashMap(row.record.toDefinitionJson()).apply {
            put("sources", row.sources)
            put("repoPath", row.repoPath)
            put("namespaceIds", row.namespaceIds)
            put("conflict", row.conflict)
            put("repoDefinitionHash", row.repoDefinitionHash)
            put("registryDefinitionHash", row.registryDefinitionHash)
            put("launchable", blockedReason == null)
            put("blockedReason", blockedReason)
        }
    }

    private companion object {
        const val REGISTRY = "REGISTRY"
        const val REPO = "REPO"
    }
}
